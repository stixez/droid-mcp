package io.droidmcp.core.support

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class CurlCommandsTest {

    @Test
    fun `a file name can't smuggle a command into the curl line`() {
        assertThat(CurlCommands.shellSafe("a'; rm -rf ~; '\$(x)`y`.pdf")).doesNotContainMatch("['\$`;()]")
        assertThat(CurlCommands.shellSafe("Račun 2026-12.pdf")).isEqualTo("Račun 2026-12.pdf")
    }

    @Test
    fun `commands read the token from the environment and trust the phone's certificate over HTTPS`() {
        val plain = CurlCommands.download("http://localhost:8080/files/x", "a b.pdf")
        assertThat(plain).contains("\${DROID_MCP_TOKEN:?")
        assertThat(plain).endsWith(" -o './a b.pdf' 'http://localhost:8080/files/x'")
        assertThat(plain).startsWith("[ ! -e './a b.pdf' ] || {")
        assertThat(plain).doesNotContain("--cacert")
        assertThat(CurlCommands.download("http://x", ".envrc")).endsWith(" -o './envrc' 'http://x'")
        assertThat(CurlCommands.download("http://x", "..")).endsWith(" -o './file' 'http://x'")
        assertThat(CurlCommands.upload("https://phone.local:8443/files/x"))
            .endsWith(" --cacert \"\$HOME/droid-mcp.pem\" -T 'LOCAL_FILE' 'https://phone.local:8443/files/x'")
    }
}
