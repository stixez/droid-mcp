@file:Suppress("DEPRECATION") // AccessibilityNodeInfo.recycle(), through NodeQuery

package io.droidmcp.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool
import kotlinx.coroutines.delay

/**
 * `return_changes` for the tools that act on the screen: they wait for the screen to settle and
 * return what the action changed, so a model needn't call `query_screen` after every tap.
 */
internal val RETURN_CHANGES_PARAM = ToolParameter(
    "return_changes",
    "Also wait for the screen to settle and return what changed on it, in `screen`. Saves calling query_screen next. Default false.",
    ParameterType.BOOLEAN,
)

/** Output-schema field for [RETURN_CHANGES_PARAM]; matches [ScreenDiff.toMap]. */
internal fun OutputSchema.ObjectBuilder.screenChangesField() {
    obj("screen", "What changed on screen; only with return_changes", optional = true) {
        boolean("changed")
        boolean("settled", "False if the screen was still changing after 3 s")
        string("package_name", "The app in front now", nullable = true)
        boolean("new_window", "Another window is in front: `elements` is the whole screen, not only what changed")
        array("elements", "New, changed or moved elements, top to bottom") {
            string("text", "Text, or null for password fields", nullable = true)
            string("description", nullable = true, optional = true)
            string("view_id", nullable = true, optional = true)
            string("class", "Class name without its package", nullable = true)
            arrayOf("center", OutputSchema.integer(), "[x, y] to tap")
            arrayOf("can", OutputSchema.string(), "click, long_click, scroll, edit", optional = true)
            arrayOf("state", OutputSchema.string(), "checked, selected, focused, disabled, password", optional = true)
        }
        boolean("truncated", "More than ${ScreenDiff.MAX_ELEMENTS} elements changed")
        arrayOf("gone", OutputSchema.string(), "Texts no longer on screen")
    }
}

/** One element worth telling a model about. Equality is what makes it "the same" before and after. */
internal data class ScreenElement(
    val text: String?,
    val description: String?,
    val viewId: String?,
    val className: String?,
    val centerX: Int,
    val centerY: Int,
    val can: List<String>,
    val state: List<String>,
    /** Stands for a password field's text, so that typing in it counts as a change. Never returned. */
    val hidden: Int = 0,
) {
    val label: String? get() = text?.takeIf { it.isNotBlank() } ?: description?.takeIf { it.isNotBlank() }

    fun toMap(): Map<String, Any?> = buildMap {
        put("text", text)
        if (description != null) put("description", description)
        if (viewId != null) put("view_id", viewId)
        put("class", className)
        put("center", listOf(centerX, centerY))
        if (can.isNotEmpty()) put("can", can)
        if (state.isNotEmpty()) put("state", state)
    }
}

/** The active window at one moment. */
internal data class ScreenSnapshot(val packageName: String?, val windowId: Int, val elements: List<ScreenElement>) {

    /** Whether [other] differs at most in what has the focus or is selected: often only a tap's first effect. */
    fun sameButForFocus(other: ScreenSnapshot?): Boolean = other != null && plain() == other.plain()

    private fun plain() = copy(elements = elements.map { it.copy(state = it.state - FOCUS) })

    private companion object {
        val FOCUS = setOf("focused", "selected")
    }
}

/** Pure: what differs between two snapshots. [before] is null when nothing could be read before the action. */
internal class ScreenDiff(private val before: ScreenSnapshot?, private val after: ScreenSnapshot?, private val settled: Boolean) {

    fun toMap(): Map<String, Any?> {
        val newWindow = after != null && (before == null || before.windowId != after.windowId || before.packageName != after.packageName)
        val now = after?.elements.orEmpty()
        val shown = if (newWindow) now else added(before?.elements.orEmpty(), now)
        val labels = now.mapNotNullTo(HashSet()) { it.label }
        val gone = before?.elements.orEmpty().mapNotNull { it.label }.distinct().filter { it !in labels }
        return mapOf(
            "changed" to (before != after),
            "settled" to settled,
            "package_name" to after?.packageName,
            "new_window" to newWindow,
            "elements" to shown.sortedWith(compareBy({ it.centerY }, { it.centerX })).take(MAX_ELEMENTS).map { it.toMap() },
            "truncated" to (shown.size > MAX_ELEMENTS),
            // On another window everything old is gone; listing it would say nothing.
            "gone" to if (newWindow) emptyList() else gone.take(MAX_GONE),
        )
    }

    /** Elements of [now] that weren't in [old], counting repeats. */
    private fun added(old: List<ScreenElement>, now: List<ScreenElement>): List<ScreenElement> {
        val left = HashMap<ScreenElement, Int>()
        old.forEach { left[it] = (left[it] ?: 0) + 1 }
        return now.filter { element ->
            val count = left[element] ?: 0
            if (count > 0) left[element] = count - 1
            count == 0
        }
    }

    companion object {
        const val MAX_ELEMENTS = 200
        private const val MAX_GONE = 50
    }
}

internal object ScreenChanges {

    /** How often the screen is read while it settles. */
    private const val POLL_MS = 120L

    /** An app may take this long to react at all; until then an unchanged screen isn't "settled". */
    private const val REACT_MS = 800L

    /** How many reads in a row must agree: a new screen often comes in steps. */
    private const val STEADY_READS = 3

    /** A screen that never stops moving (a video, a progress bar) is returned as it is after this. */
    private const val SETTLE_TIMEOUT_MS = 3_000L

    /**
     * Runs [act]; when [params] ask for it and it succeeds, adds `screen` to its result. Screen
     * contents are what `query_screen` guards, so a client that may not call it is refused before
     * anything is tapped.
     */
    suspend fun around(params: Map<String, Any>, act: suspend () -> ToolResult): ToolResult {
        if (params[RETURN_CHANGES_PARAM.name] as? Boolean != true) return act()
        if (!canCallTool("query_screen")) {
            return ToolResult.error("tool_not_allowed", "return_changes needs query_screen, which is off for this client. Nothing was done; call again without return_changes.")
        }
        val before = snapshot()
        val result = act()
        val data = result.data
        if (!result.isSuccess || data == null) return result
        val (after, settled) = settle(before, ::snapshot)
        return result.copy(data = data + ("screen" to ScreenDiff(before, after, settled).toMap()))
    }

    /** Reads until [STEADY_READS] in a row agree, giving the app [REACT_MS] to do more than move the focus. */
    internal suspend fun settle(
        before: ScreenSnapshot?,
        read: () -> ScreenSnapshot?,
    ): Pair<ScreenSnapshot?, Boolean> {
        var waited = 0L
        var last: ScreenSnapshot? = null
        var steady = 0
        while (waited < SETTLE_TIMEOUT_MS) {
            delay(POLL_MS)
            waited += POLL_MS
            val now = read()
            // No active window: one is on its way.
            steady = if (now != null && now == last) steady + 1 else 1
            if (now != null && steady >= STEADY_READS && (waited >= REACT_MS || !now.sameButForFocus(before))) return now to true
            last = now ?: last
        }
        return last to false
    }

    private fun snapshot(): ScreenSnapshot? = NodeQuery.withRoot { root ->
        val elements = mutableListOf<ScreenElement>()
        NodeQuery.walk(root) { node, _ ->
            // As in scroll_to_find: without this a list keeps its children from before the scroll.
            if (node.isScrollable) node.refresh()
            elementOf(node)?.let(elements::add)
            true
        }
        ScreenSnapshot(root.packageName?.toString(), root.windowId, elements)
    }

    /** [node] if it says or does something and is on screen; password contents stay out, as in [NodeQuery.toMap]. */
    private fun elementOf(node: AccessibilityNodeInfo): ScreenElement? {
        if (!node.isVisibleToUser) return null
        val password = node.isPassword
        val text = if (password) null else node.text?.toString()
        val description = if (password) null else node.contentDescription?.toString()
        val can = buildList {
            if (node.isClickable) add("click")
            if (node.isLongClickable) add("long_click")
            if (node.isScrollable) add("scroll")
            if (node.isEditable) add("edit")
        }
        if (text.isNullOrBlank() && description.isNullOrBlank() && can.isEmpty()) return null
        val bounds = Rect().also(node::getBoundsInScreen)
        return ScreenElement(
            text = text,
            description = description,
            viewId = node.viewIdResourceName,
            className = node.className?.toString()?.substringAfterLast('.'),
            centerX = bounds.centerX(),
            centerY = bounds.centerY(),
            can = can,
            state = buildList {
                if (node.isChecked) add("checked")
                if (node.isSelected) add("selected")
                if (node.isFocused) add("focused")
                if (!node.isEnabled) add("disabled")
                if (password) add("password")
            },
            hidden = if (password) node.text?.toString().hashCode() else 0,
        )
    }
}
