package io.droidmcp.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe collection of registered [McpTool]s, keyed by [McpTool.name]. Backed by a
 * [ConcurrentHashMap] so tools can be registered and invoked concurrently. Also tracks a
 * host-controlled runtime gate (see [setDisabledTools]) that hides/blocks tools without
 * unregistering them.
 *
 * This is the single source of truth the transports and [McpProtocol][io.droidmcp.core.protocol.McpProtocol]
 * read from for `tools/list` and `tools/call`. Every change to the client-visible set (register,
 * unregister, gate edits) is reported to [addChangeListener] subscribers; the HTTP transport turns
 * that into `notifications/tools/list_changed`.
 *
 * @property toolTimeoutMs Upper bound on a single [executeTool] call; a tool still running
 *   after this is cancelled and reported as a `tool_timeout` error. Must be positive. The same
 *   bound applies to waiting for [confirmer].
 * @property confirmer Optional host approval step run before tools matching
 *   [requiresConfirmation]; a decline, timeout or exception returns `tool_call_declined`.
 * @property requiresConfirmation Which tools go through [confirmer]; defaults to
 *   [CONFIRM_BY_DEFAULT].
 */
class ToolRegistry(
    val toolTimeoutMs: Long = DEFAULT_TOOL_TIMEOUT_MS,
    private val confirmer: ToolCallConfirmer? = null,
    private val requiresConfirmation: (McpTool) -> Boolean = CONFIRM_BY_DEFAULT,
) {

    init {
        require(toolTimeoutMs > 0) { "toolTimeoutMs must be positive" }
    }

    private val tools = ConcurrentHashMap<String, McpTool>()

    /**
     * Set by [DroidMcp.Builder.confirmClientToolCalls]: decides per client instead of
     * [requiresConfirmation]. Set once, before the registry serves anything.
     */
    internal var clientRule: ((McpTool, String?) -> Boolean)? = null

    private fun asks(tool: McpTool, clientLabel: String?): Boolean =
        clientRule?.invoke(tool, clientLabel) ?: requiresConfirmation(tool)

    /**
     * Names the host has gated off at runtime. A disabled tool is hidden from
     * [listEnabledTools] (and therefore `tools/list`) and rejected by
     * [executeTool] (and therefore `tools/call`) without being unregistered, so
     * it can be toggled back on without rebuilding the registry.
     *
     * Held as an immutable set behind a `@Volatile` reference: reads on the
     * request path are lock-free and always see a consistent snapshot, and
     * writes swap the whole reference atomically (so a gate edit can never
     * expose a half-applied set to an in-flight call).
     */
    @Volatile
    private var disabled: Set<String> = emptySet()

    private val listeners = ChangeListeners()

    /** Register [tool], replacing any existing tool with the same [McpTool.name]. */
    fun register(tool: McpTool) {
        tools[tool.name] = tool
        notifyChanged()
    }

    /**
     * Register every tool in [toolList] (e.g. the output of a module provider's `all(context)`),
     * notifying listeners once.
     */
    fun registerAll(toolList: List<McpTool>) {
        if (toolList.isEmpty()) return
        toolList.forEach { tools[it.name] = it }
        notifyChanged()
    }

    /**
     * Remove the named tool (e.g. after the user revokes the permission it needs).
     * @return true if a tool with that name was registered.
     */
    fun unregister(name: String): Boolean {
        val removed = tools.remove(name) != null
        if (removed) notifyChanged()
        return removed
    }

    /** Call [listener] whenever the client-visible tool set may have changed. */
    fun addChangeListener(listener: () -> Unit) = listeners.add(listener)

    fun removeChangeListener(listener: () -> Unit) = listeners.remove(listener)

    private fun notifyChanged() = listeners.notifyChanged()

    /**
     * Tell listeners the client-visible set may have changed without a registry edit, e.g. a
     * [ClientToolPolicy] now answers differently.
     */
    internal fun notifyVisibilityChanged() = notifyChanged()

    /** The registered tool with this [name], or null if none is registered. */
    fun getTool(name: String): McpTool? = tools[name]

    /** All registered tools, regardless of gate state. See [listEnabledTools] for the client-visible set. */
    fun listTools(): List<McpTool> = tools.values.toList()

    /** Tools currently visible to clients — registered and not gated off. */
    fun listEnabledTools(): List<McpTool> = tools.values.filter { it.name !in disabled }

    /** Whether the named tool is currently enabled (registered tools are enabled by default). */
    fun isEnabled(name: String): Boolean = name !in disabled

    /** Names currently gated off. */
    fun disabledTools(): Set<String> = disabled

    /**
     * Enable or disable a single tool by name. `@Synchronized` so concurrent
     * single-tool toggles don't lose updates in the copy-on-write swap.
     */
    @Synchronized
    fun setToolEnabled(name: String, enabled: Boolean) {
        val updated = if (enabled) disabled - name else disabled + name
        if (updated == disabled) return
        disabled = updated
        if (tools.containsKey(name)) notifyChanged()
    }

    /**
     * Replace the entire disabled set in one atomic swap (e.g. from a checkbox
     * grid). `@Synchronized` on the same monitor as [setToolEnabled] so a full
     * replace can't interleave with a single-tool toggle and lose its update.
     */
    @Synchronized
    fun setDisabledTools(names: Set<String>) {
        val updated = names.toSet()
        if (updated == disabled) return
        disabled = updated
        notifyChanged()
    }

    /**
     * Execute the named tool with [params] on [Dispatchers.IO], bounded by [toolTimeoutMs].
     * Returns a `tool_disabled` error if the tool is gated off, an `Unknown tool` error if it
     * isn't registered, a `tool_timeout` error if it overran, and converts any exception thrown
     * by [McpTool.execute] into a failed [ToolResult]. Coroutine cancellation of the *caller* is
     * rethrown rather than swallowed, so a cancelled request stops its tool.
     *
     * When a [confirmer] is set and [requiresConfirmation] matches, the host is asked first; the
     * tool runs only on approval, otherwise the result is a `tool_call_declined` error. A tool
     * switched off or unregistered while the host was being asked doesn't run.
     *
     * @param clientLabel The HTTP client making the call (passed to the [confirmer]); null in-process.
     */
    suspend fun executeTool(name: String, params: Map<String, Any>, clientLabel: String? = null): ToolResult =
        executeTool(name, params, clientLabel) { true }

    /**
     * [executeTool] for a transport with its own access rules: [stillAllowed] is asked again after an
     * approval, which can take a minute, so a client that lost the tool or its token meanwhile
     * doesn't get the call it was waiting for.
     */
    internal suspend fun executeTool(
        name: String,
        params: Map<String, Any>,
        clientLabel: String?,
        stillAllowed: (McpTool) -> Boolean,
    ): ToolResult {
        if (name in disabled) return toolDisabled(name)
        var tool = tools[name] ?: return unknownTool(name)
        if (confirmer != null && asks(tool, clientLabel)) {
            confirm(confirmer, ToolCallRequest(name, params, tool.annotations, clientLabel))?.let { return it }
            if (name in disabled) return toolDisabled(name)
            tool = tools[name] ?: return unknownTool(name)
            if (!stillAllowed(tool)) {
                return ToolResult.error("tool_not_allowed", "Tool '$name' is no longer available to this client. It did not run.")
            }
        }
        return try {
            // withTimeout inside withContext(IO) so the deadline runs on a real-time clock even
            // when the caller sits on a virtual-time test dispatcher.
            withContext(Dispatchers.IO + ToolAccess { other -> other !in disabled && tools[other]?.let(stillAllowed) == true } + CallingClient(clientLabel)) {
                withTimeoutOrNull(toolTimeoutMs) { tool.execute(params) }
            } ?: ToolResult.error("tool_timeout", "Tool '$name' timed out after ${toolTimeoutMs}ms")
        } catch (e: CancellationException) {
            // Rethrow when the caller itself was cancelled; otherwise the tool leaked its own
            // internal cancellation (e.g. an escaped TimeoutCancellationException) — report it.
            currentCoroutineContext().ensureActive()
            ToolResult.error("Tool '$name' failed: ${e.message}")
        } catch (e: Exception) {
            ToolResult.error("Tool '$name' failed: ${e.message}")
        }
    }

    private fun toolDisabled(name: String) = ToolResult.error("tool_disabled", "Tool '$name' is disabled by the host")

    private fun unknownTool(name: String) = ToolResult.error("Unknown tool: $name")

    /** True when [clientLabel] calling [tool] would ask the host's confirmer first. */
    internal fun needsConfirmation(tool: McpTool, clientLabel: String?): Boolean = confirmer != null && asks(tool, clientLabel)

    /**
     * Ask the [confirmer] before serving data that [toolNames] also expose — e.g. a resource read
     * backed by `read_contact` — when any of them [requiresConfirmation]. Returns null when no
     * confirmation is needed or the host approved, else the `tool_call_declined` result.
     */
    internal suspend fun confirmAccess(toolNames: Set<String>, arguments: Map<String, Any>, clientLabel: String?): ToolResult? {
        val confirmer = confirmer ?: return null
        for (name in toolNames) {
            val tool = tools[name] ?: continue
            if (!asks(tool, clientLabel)) continue
            confirm(confirmer, ToolCallRequest(name, arguments, tool.annotations, clientLabel))?.let { return it }
        }
        return null
    }

    /** Returns null when approved, or the `tool_call_declined` result to send back. */
    private suspend fun confirm(confirmer: ToolCallConfirmer, request: ToolCallRequest): ToolResult? {
        val approved = try {
            withTimeoutOrNull(toolTimeoutMs) { confirmer.confirm(request) }
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (e: ToolCallNotAnswered) {
            return ToolResult.error("tool_call_declined", e.message)
        } catch (e: Exception) {
            // A broken confirmer isn't the user saying no; keep the two apart.
            return ToolResult.error(
                "tool_call_declined",
                "Couldn't ask for approval of '${request.toolName}' (${e.message ?: e::class.java.simpleName}). It did not run.",
            )
        }
        return when (approved) {
            true -> null
            // Confirmers report "no answer in time" as false too, so don't claim the user said no.
            false -> ToolResult.error(
                "tool_call_declined",
                "The user didn't approve '${request.toolName}' (they declined or didn't answer in time). It did not run.",
            )
            null -> ToolResult.error(
                "tool_call_declined",
                "No answer about '${request.toolName}' within ${toolTimeoutMs / 1000} s. It did not run.",
            )
        }
    }

    companion object {
        /**
         * Tools that change something ([ToolAnnotations.destructiveHint]) or reach the outside
         * world ([ToolAnnotations.openWorldHint]). The second matters even for read-only tools: a
         * prompt-injected model can read messages and then put them in a fetched URL.
         */
        val CONFIRM_BY_DEFAULT: (McpTool) -> Boolean = { it.annotations.destructiveHint || it.annotations.openWorldHint }

        /** Default per-call ceiling: generous enough for TTS playback and camera capture. */
        const val DEFAULT_TOOL_TIMEOUT_MS: Long = 5 * 60 * 1000L
    }
}
