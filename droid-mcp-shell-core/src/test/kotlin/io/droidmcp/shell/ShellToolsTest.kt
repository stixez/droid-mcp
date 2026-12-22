package io.droidmcp.shell

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.ToolAnnotations
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ShellToolsTest {

    private val context: android.content.Context = mockk(relaxed = true)

    @Test
    fun `provider exposes all 17 shell tools`() {
        val shell = FakeShellBackend()
        val names = ShellTools.all(context, shell).map { it.name }.toSet()
        assertThat(names).containsExactlyElementsIn(ShellTools.allNames())
        assertThat(names).hasSize(17)
    }

    @Test
    fun `shell tools error with shell_unavailable when backend is not available`() = runTest {
        val shell = FakeShellBackend(available = false)
        val result = ForceStopAppTool(shell).execute(mapOf("package_name" to "com.x"))
        assertThat(result.isSuccess).isFalse()
        assertThat(result.errorMessage).contains("shell_unavailable")
    }

    @Test
    fun `shell tools error with shell_permission_denied when access was refused`() = runTest {
        val shell = object : ShellBackend by FakeShellBackend() {
            override fun isAvailable() = false
            override fun availabilityProblem() = ShellException.PermissionDenied("not granted")
        }
        val result = ForceStopAppTool(shell).execute(mapOf("package_name" to "com.x"))
        assertThat(result.isSuccess).isFalse()
        assertThat(result.errorMessage).contains("shell_permission_denied")
    }

    @Test
    fun `capture_screen_quiet rejects a negative display id without spawning`() = runTest {
        val shell = FakeShellBackend()
        val result = CaptureScreenQuietTool(shell).execute(mapOf("display" to -1))
        assertThat(result.isSuccess).isFalse()
        assertThat(result.errorMessage).contains("invalid_args")
        assertThat(shell.invocations).isEmpty()
    }

    @Test
    fun `force_stop_app validates package name`() = runTest {
        val shell = FakeShellBackend()
        val result = ForceStopAppTool(shell).execute(mapOf("package_name" to "not a valid pkg!"))
        assertThat(result.isSuccess).isFalse()
        assertThat(result.errorMessage).contains("invalid_package_name")
    }

    @Test
    fun `force_stop_app sends correct argv`() = runTest {
        val shell = FakeShellBackend()
        val result = ForceStopAppTool(shell).execute(mapOf("package_name" to "com.example.app"))
        assertThat(result.isSuccess).isTrue()
        assertThat(shell.invocations).containsExactly("am" to listOf("force-stop", "com.example.app"))
    }

    @Test
    fun `uninstall_app default is replace=false equivalent (no -r)`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("Success") }
        UninstallAppTool(shell).execute(mapOf("package_name" to "com.x"))
        assertThat(shell.invocations.single()).isEqualTo("pm" to listOf("uninstall", "com.x"))
    }

    @Test
    fun `uninstall_app with keep_data passes -k`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("Success") }
        UninstallAppTool(shell).execute(mapOf("package_name" to "com.x", "keep_data" to true))
        assertThat(shell.invocations.single()).isEqualTo("pm" to listOf("uninstall", "-k", "com.x"))
    }

    @Test
    fun `install_apk default is replace=true (adds -r)`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("Success: \n") }
        InstallApkTool(shell).execute(mapOf("path" to "/data/local/tmp/test.apk"))
        assertThat(shell.invocations.single()).isEqualTo("pm" to listOf("install", "-r", "/data/local/tmp/test.apk"))
    }

    @Test
    fun `install_apk installs a copy the package installer can read, then deletes it`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("Success") }
        val result = InstallApkTool(shell).execute(mapOf("path" to "/sdcard/Download/test.apk"))
        assertThat(result.data).containsEntry("path", "/sdcard/Download/test.apk")
        val (copy, install, delete) = shell.invocations
        val staged = copy.second.last()
        assertThat(staged).startsWith("/data/local/tmp/droid-mcp-")
        assertThat(copy).isEqualTo("cp" to listOf("/sdcard/Download/test.apk", staged))
        assertThat(install).isEqualTo("pm" to listOf("install", "-r", staged))
        assertThat(delete).isEqualTo("rm" to listOf("-f", staged))
    }

    @Test
    fun `install_apk reports an unreadable file and still cleans up`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysFail("cp: No such file or directory") }
        val result = InstallApkTool(shell).execute(mapOf("path" to "/sdcard/none.apk"))
        assertThat(result.errorMessage).contains("Can't read /sdcard/none.apk: cp: No such file")
        assertThat(shell.invocations.map { it.first }).containsExactly("cp", "rm").inOrder()
    }

    @Test
    fun `capture_screen_quiet passes the physical id of another display`() = runTest {
        val dump = "DisplayViewport{type=INTERNAL, valid=true, isActive=true, displayId=0, uniqueId='local:4619827259835644672', physicalPort=0}\n" +
            "DisplayViewport{type=EXTERNAL, valid=true, isActive=true, displayId=2, uniqueId='local:4619827551948147201', physicalPort=1}\n" +
            "DisplayViewport{type=VIRTUAL, valid=true, isActive=true, displayId=5, uniqueId='virtual:com.x,1,screen,0'}"
        val shell = FakeShellBackend().apply { stub("dumpsys", listOf("display"), ShellResult.ofText(0, dump, "")) }
        CaptureScreenQuietTool(shell, sdk = 34).execute(mapOf("display" to 2))
        assertThat(shell.invocations.last()).isEqualTo("screencap" to listOf("-p", "-d", "4619827551948147201"))
        val virtual = CaptureScreenQuietTool(shell, sdk = 34).execute(mapOf("display" to 5))
        assertThat(virtual.errorMessage).contains("No physical display with id 5")
        CaptureScreenQuietTool(shell, sdk = 28).execute(mapOf("display" to 2))
        assertThat(shell.invocations.last()).isEqualTo("screencap" to listOf("-p", "-d", "2"))
    }

    @Test
    fun `install_apk rejects option-like, relative, and non-apk paths`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("Success") }
        for (bad in listOf("-g", "--user 10", "sdcard/test.apk", "/sdcard/test.zip", "/sdcard/../data/x.apk")) {
            val result = InstallApkTool(shell).execute(mapOf("path" to bad))
            assertThat(result.isSuccess).isFalse()
            assertThat(result.errorMessage).contains("invalid_args")
        }
        assertThat(shell.invocations).isEmpty()
    }

    @Test
    fun `policy denies listed settings keys and permissions without spawning`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("") }
        val policy = ShellPolicy.RECOMMENDED
        val put = PutSecureSettingTool(shell, policy).execute(mapOf("key" to "ENABLED_ACCESSIBILITY_SERVICES", "value" to "x/y"))
        assertThat(put.errorMessage).contains("denied_by_policy")
        for (key in listOf("autofill_service", "credential_service", "assistant", "private_dns_specifier")) {
            assertThat(policy.isSettingKeyDenied(key)).isTrue()
        }
        val proxy = PutGlobalSettingTool(shell, policy).execute(mapOf("key" to "http_proxy", "value" to "10.0.0.9:8080"))
        assertThat(proxy.errorMessage).contains("denied_by_policy")
        val grant = GrantPermissionTool(shell, policy).execute(mapOf(
            "package_name" to "com.x",
            "permission" to "android.permission.WRITE_SECURE_SETTINGS",
        ))
        assertThat(grant.errorMessage).contains("denied_by_policy")
        assertThat(shell.invocations).isEmpty()
        // Non-denied key still goes through.
        assertThat(PutSecureSettingTool(shell, policy).execute(mapOf("key" to "mock_location", "value" to "1")).isSuccess).isTrue()
    }

    @Test
    fun `put_secure_setting builds correct argv`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("") }
        PutSecureSettingTool(shell).execute(mapOf("key" to "mock_location", "value" to "1"))
        assertThat(shell.invocations.single()).isEqualTo("settings" to listOf("put", "secure", "mock_location", "1"))
    }

    @Test
    fun `put_global_setting rejects shell-meta in key`() = runTest {
        val shell = FakeShellBackend()
        val result = PutGlobalSettingTool(shell).execute(mapOf("key" to "evil; rm -rf /", "value" to "1"))
        assertThat(result.isSuccess).isFalse()
        assertThat(result.errorMessage).contains("invalid_settings_key")
    }

    @Test
    fun `grant_permission validates both args`() = runTest {
        val shell = FakeShellBackend()
        val bad1 = GrantPermissionTool(shell).execute(mapOf("package_name" to "bad pkg", "permission" to "android.permission.X"))
        assertThat(bad1.errorMessage).contains("invalid_package_name")
        val bad2 = GrantPermissionTool(shell).execute(mapOf("package_name" to "com.x", "permission" to "bad perm"))
        assertThat(bad2.errorMessage).contains("invalid_permission")
    }

    @Test
    fun `set_app_standby_bucket validates bucket name`() = runTest {
        val shell = FakeShellBackend().apply { stubAlwaysSucceed("") }
        val ok = SetAppStandbyBucketTool(shell).execute(mapOf("package_name" to "com.x", "bucket" to "rare"))
        assertThat(ok.isSuccess).isTrue()
        assertThat(shell.invocations.single()).isEqualTo("am" to listOf("set-standby-bucket", "com.x", "rare"))

        val bad = SetAppStandbyBucketTool(shell).execute(mapOf("package_name" to "com.x", "bucket" to "invalid"))
        assertThat(bad.isSuccess).isFalse()
        assertThat(bad.errorMessage).contains("invalid_args")
    }

    @Test
    fun `annotations are correct across the tool set`() {
        val shell = FakeShellBackend()
        val tools = ShellTools.all(context, shell).associateBy { it.name }

        // Read tools
        assertThat(tools["list_app_permissions"]?.annotations).isEqualTo(
            ToolAnnotations(readOnlyHint = true, idempotentHint = true)
        )
        assertThat(tools["get_top_window"]?.annotations).isEqualTo(
            ToolAnnotations(readOnlyHint = true, idempotentHint = true)
        )
        assertThat(tools["capture_screen_quiet"]?.annotations).isEqualTo(
            ToolAnnotations(readOnlyHint = true)
        )

        // Idempotent destructive
        assertThat(tools["enable_app"]?.annotations).isEqualTo(
            ToolAnnotations(destructiveHint = true, idempotentHint = true)
        )
        assertThat(tools["grant_permission"]?.annotations).isEqualTo(
            ToolAnnotations(destructiveHint = true, idempotentHint = true)
        )
        assertThat(tools["put_secure_setting"]?.annotations).isEqualTo(
            ToolAnnotations(destructiveHint = true, idempotentHint = true)
        )

        // Pure destructive
        assertThat(tools["force_stop_app"]?.annotations).isEqualTo(ToolAnnotations(destructiveHint = true))
        assertThat(tools["install_apk"]?.annotations).isEqualTo(ToolAnnotations(destructiveHint = true))
        assertThat(tools["uninstall_app"]?.annotations).isEqualTo(ToolAnnotations(destructiveHint = true))
        assertThat(tools["clear_app_data"]?.annotations).isEqualTo(ToolAnnotations(destructiveHint = true))
        assertThat(tools["disable_app"]?.annotations).isEqualTo(
            ToolAnnotations(destructiveHint = true, idempotentHint = true)
        )
        assertThat(tools["run_shell"]?.annotations).isEqualTo(ToolAnnotations(destructiveHint = true))
    }
}
