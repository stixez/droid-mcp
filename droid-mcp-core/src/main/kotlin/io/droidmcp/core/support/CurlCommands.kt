package io.droidmcp.core.support

/**
 * Ready `curl` commands for the addresses [io.droidmcp.core.offerTransfer] makes, for a POSIX shell.
 * They read the token from the environment variable [TOKEN_VARIABLE] instead of containing it, and
 * stop with a message when it isn't set. Over HTTPS curl trusts `~/droid-mcp.pem`, where the
 * droid-mcp app's setup command saves the phone's certificate.
 */
object CurlCommands {

    const val TOKEN_VARIABLE = "DROID_MCP_TOKEN"

    /**
     * Saves [url] in the current folder under [fileName], made safe for a shell. It never replaces a
     * file: the name can come from any app on the phone, and the folder may be someone's project.
     */
    fun download(url: String, fileName: String): String {
        // Without leading dots: no hidden files, some of which shells and editors run.
        val target = "./" + shellSafe(fileName).trimStart('.', ' ').ifEmpty { "file" }
        return "[ ! -e '$target' ] || { echo '$target exists already: use another name' >&2; false; } && ${start(url)} -o '$target' '$url'"
    }

    /** Uploads `LOCAL_FILE`, for the reader to replace. */
    fun upload(url: String): String = "${start(url)} -T 'LOCAL_FILE' '$url'"

    private fun start(url: String): String = buildString {
        append("curl -f -H \"Authorization: Bearer \${$TOKEN_VARIABLE:?set it to the token this MCP connection uses; the droid-mcp app has a command for it}\"")
        if (url.startsWith("https:")) append(" --cacert \"\$HOME/droid-mcp.pem\"")
    }

    /** [name] with everything a shell could act on replaced: file names on the phone can come from anyone. */
    internal fun shellSafe(name: String): String = name.map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }.joinToString("")
}
