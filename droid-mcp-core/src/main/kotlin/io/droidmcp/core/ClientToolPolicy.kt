package io.droidmcp.core

/**
 * Decides which tools each HTTP client may see and call, on top of runtime gating and read-only
 * mode. Set it with [DroidMcp.Builder.restrictClientTools].
 *
 * [allows] runs on every request, so a host can change its answers at any time (for example after
 * the user edits a computer's access) and then call [DroidMcp.clientAccessChanged] to tell
 * connected clients to list their tools again. Keep it fast and side-effect free.
 *
 * A tool a client isn't allowed is missing from its `tools/list`, refused by its `tools/call`, and
 * hides the resources and prompts that need it, exactly as if it were gated off for that client.
 * In-process calls have no client and are never restricted.
 */
fun interface ClientToolPolicy {
    /**
     * @param clientLabel The client that asked: a pairing label, `"primary"` for the main token, or
     *   `"anonymous"` on a server without auth.
     * @param tool The tool in question.
     * @return true if [clientLabel] may see and call [tool].
     */
    fun allows(clientLabel: String, tool: McpTool): Boolean
}
