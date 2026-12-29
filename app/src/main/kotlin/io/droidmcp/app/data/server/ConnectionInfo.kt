package io.droidmcp.app.data.server

import io.droidmcp.core.support.CurlCommands

/**
 * How a desktop client reaches this phone. Pure functions over plain values, so the exact
 * strings users paste into their terminal are unit-tested.
 */
data class ConnectionInfo(
    val host: String,
    val port: Int,
    val tls: Boolean,
    val token: String,
) {
    val url: String get() = "${if (tls) "https" else "http"}://$host:$port/mcp"

    /** `claude mcp add` for Claude Code. */
    fun claudeCodeCommand(name: String = SERVER_NAME): String =
        "claude mcp add --transport http $name $url --header \"Authorization: Bearer $token\""

    /**
     * One line for macOS or Linux that saves the phone's certificate [pem] as `~/droid-mcp.pem`,
     * adds this server to Claude Code in place of any server already named [name] (an earlier
     * HTTP setup, say: `claude mcp add` refuses a name that exists), and starts Claude Code
     * trusting the certificate. Null if [pem] isn't a plain PEM, so nothing odd ever reaches a shell.
     */
    fun claudeCodeSetupPosix(pem: String, name: String = SERVER_NAME): String? {
        val lines = pemLines(pem) ?: return null
        return "printf '%s\\n' ${lines.joinToString(" ") { "'$it'" }} > \"${'$'}HOME/$CERTIFICATE_FILE\" && " +
            "{ claude mcp remove $name >/dev/null 2>&1; ${claudeCodeCommand(name)}; }; ${trustCommandPosix()}"
    }

    /** [claudeCodeSetupPosix] for Windows PowerShell. */
    fun claudeCodeSetupPowerShell(pem: String, name: String = SERVER_NAME): String? {
        val lines = pemLines(pem) ?: return null
        return "Set-Content -Path \"${'$'}HOME\\$CERTIFICATE_FILE\" -Encoding ascii -Value ${lines.joinToString(",") { "'$it'" }}; " +
            "claude mcp remove $name *> ${'$'}null; ${claudeCodeCommand(name)}; ${trustCommandPowerShell()}"
    }

    /** Block for Codex CLI's `~/.codex/config.toml`. */
    fun codexConfig(name: String = SERVER_NAME): String = buildString {
        appendLine("[mcp_servers.$name]")
        appendLine("url = \"$url\"")
        append("http_headers = { Authorization = \"Bearer $token\" }")
    }

    /** `mcp.json` for VS Code, which names the list `servers`. */
    fun vsCodeConfig(name: String = SERVER_NAME): String = json("servers", name)

    /** `mcpServers` JSON, which most other clients read. */
    fun jsonConfig(name: String = SERVER_NAME): String = json("mcpServers", name)

    private fun json(list: String, name: String): String = """
        {
          "$list": {
            "$name": {
              "type": "http",
              "url": "$url",
              "headers": { "Authorization": "Bearer $token" }
            }
          }
        }
    """.trimIndent()

    /**
     * Puts the token in the environment variable that the `curl` commands of file links read it from.
     * It lasts as long as that terminal; the client has to be started there afterwards.
     */
    fun tokenVariablePosix(): String = "export ${CurlCommands.TOKEN_VARIABLE}='${token.replace("'", "'\\''")}'"

    /** [tokenVariablePosix] for PowerShell. */
    fun tokenVariablePowerShell(): String = "${'$'}env:${CurlCommands.TOKEN_VARIABLE} = '${token.replace("'", "''")}'"

    companion object {
        const val SERVER_NAME = "phone"

        /** USB route: the client connects to localhost and adb forwards the port to the phone. */
        fun adbForwardCommand(port: Int): String = "adb forward tcp:$port tcp:$port"

        /** File name suggested for the phone's certificate on the computer. */
        const val CERTIFICATE_FILE = "droid-mcp.pem"

        /**
         * Starts Claude Code trusting the phone's certificate, saved in the home folder as
         * [CERTIFICATE_FILE]. Node reads `NODE_EXTRA_CA_CERTS` only at startup, so it goes on the
         * command that starts `claude`, not in Claude Code's settings.
         */
        fun trustCommandPosix(): String = "NODE_EXTRA_CA_CERTS=\"${'$'}HOME/$CERTIFICATE_FILE\" claude"

        /** The PEM's lines, or null unless every one is a PEM armor or base64 line. */
        internal fun pemLines(pem: String): List<String>? {
            val lines = pem.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val plain = lines.all { line -> line.all { it.isLetterOrDigit() && it.code < 128 || it in "+/=- " } }
            return lines.takeIf { plain && it.firstOrNull()?.startsWith("-----BEGIN ") == true }
        }

        /** [trustCommandPosix] for PowerShell. */
        fun trustCommandPowerShell(): String = "${'$'}env:NODE_EXTRA_CA_CERTS = \"${'$'}HOME\\$CERTIFICATE_FILE\"; claude"
    }
}
