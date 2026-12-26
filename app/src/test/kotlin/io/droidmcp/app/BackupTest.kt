package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.backup.BackupContents
import io.droidmcp.app.data.backup.BackupControl
import io.droidmcp.app.data.backup.BackupCrypto
import io.droidmcp.app.data.backup.BackupManager
import io.droidmcp.app.data.backup.DocumentIo
import io.droidmcp.app.data.backup.NotABackupException
import io.droidmcp.app.data.backup.SettingsBackup
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.data.settings.ThemeMode
import io.droidmcp.app.feature.settings.BackupDialog
import io.droidmcp.app.feature.settings.SettingsEffect
import io.droidmcp.app.feature.settings.SettingsIntent
import io.droidmcp.app.feature.settings.SettingsViewModel
import io.droidmcp.app.feature.settings.describeRestore
import io.droidmcp.app.feature.settings.validateBackupPassword
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Settings backups: what goes in, what comes back, the encryption, and the Settings dialogs. */
class BackupTest {

    @get:Rule val temp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private val laptop = PairedComputer("Laptop", "laptop-token-0123456789", 5, AccessLevel.Chosen, setOf("get_battery"), ApprovalLevel.Every)

    private val old = AppSettings(
        token = "old-phone-token-0123456789",
        port = 9090,
        readOnly = true,
        tlsEnabled = true,
        allowFileWrites = true,
        keepNotificationHistory = true,
        confirmRiskyCalls = false,
        disabledTools = setOf("send_sms"),
        setupCompleted = true,
        rootGranted = true,
        themeMode = ThemeMode.Dark,
        usbOnly = false,
        trustedWifiOnly = true,
        trustedNetworks = setOf("Home"),
        trustedFingerprints = mapOf("gw=192.168.1.1;net=192.168.1.0/24" to "Home"),
        alwaysAllowedTools = setOf("open_url"),
        pairedComputers = listOf(laptop),
        localName = "pixel",
        latestVersion = "9.9.9",
        vpnEnabled = true,
        tailscaleAddress = "100.101.102.103",
        activeHoursEnabled = true,
        activeFrom = 22 * 60,
        activeUntil = 6 * 60,
        activeDays = setOf(6, 7),
        idleStopMinutes = 60,
    )

    /** A new phone: own token, setup not done, defaults. */
    private val fresh = AppSettings(token = "new-phone-token-0123456789", latestVersion = "1.0.0")

    @Test fun `with secrets, everything a computer needs comes back`() {
        val keystore = byteArrayOf(1, 2, 3)
        val json = SettingsBackup.toJson(old, withSecrets = true, tlsKeystore = keystore)
        val restored = SettingsBackup.fromJson(json, fresh) { error("no new tokens needed") }

        assertThat(restored.hasSecrets).isTrue()
        assertThat(restored.tlsKeystore).isEqualTo(keystore)
        val s = restored.settings
        assertThat(s.token).isEqualTo(old.token)
        assertThat(s.pairedComputers).containsExactly(laptop)
        assertThat(s.port).isEqualTo(9090)
        assertThat(s.readOnly).isTrue()
        assertThat(s.tlsEnabled).isTrue()
        assertThat(s.disabledTools).containsExactly("send_sms")
        assertThat(s.themeMode).isEqualTo(ThemeMode.Dark)
        assertThat(s.trustedNetworks).containsExactly("Home")
        assertThat(s.trustedFingerprints).isEqualTo(old.trustedFingerprints)
        assertThat(s.alwaysAllowedTools).containsExactly("open_url")
        assertThat(s.localName).isEqualTo("pixel")
        assertThat(s.vpnEnabled).isTrue()
        // The Tailscale address belongs to the old phone; the new one learns its own.
        assertThat(s.tailscaleAddress).isNull()
        assertThat(s.activeHours()).isEqualTo(io.droidmcp.app.data.server.ActiveHours(22 * 60, 6 * 60, setOf(6, 7)))
        assertThat(s.idleStopMinutes).isEqualTo(60)
        assertThat(s.keepNotificationHistory).isTrue()
        // What belongs to the phone isn't taken from the old one.
        assertThat(s.setupCompleted).isFalse()
        assertThat(s.rootGranted).isFalse()
        assertThat(s.latestVersion).isEqualTo("1.0.0")
    }

    @Test fun `without secrets, no token or key is written, and computers get new tokens`() {
        val json = SettingsBackup.toJson(old, withSecrets = false, tlsKeystore = byteArrayOf(9))
        assertThat(json).doesNotContain(old.token!!)
        assertThat(json).doesNotContain(laptop.token)
        assertThat(json).doesNotContain("tlsKeystore")

        var n = 0
        val restored = SettingsBackup.fromJson(json, fresh) { "minted-${n++}-0123456789abcdef" }
        assertThat(restored.hasSecrets).isFalse()
        assertThat(restored.tlsKeystore).isNull()
        assertThat(restored.settings.token).isEqualTo(fresh.token)
        val computer = restored.settings.pairedComputers.single()
        assertThat(computer.name).isEqualTo("Laptop")
        assertThat(computer.token).isEqualTo("minted-0-0123456789abcdef")
        assertThat(computer.access).isEqualTo(AccessLevel.Chosen)
        assertThat(computer.allowedTools).containsExactly("get_battery")
        assertThat(computer.approvals).isEqualTo(ApprovalLevel.Every)
    }

    @Test fun `a restored file can't bring names or values the app wouldn't accept`() {
        val json = """
            {"format":"droid-mcp-settings","version":1,
             "settings":{"port":80,"localName":"Not Valid!"},
             "computers":[
               {"name":"anonymous","access":"ReadOnly"},
               {"name":"primary"},
               {"name":" "},
               {"name":"Laptop","access":"ReadOnly"},
               {"name":"laptop","access":"Everything"}
             ]}
        """.trimIndent()
        val restored = SettingsBackup.fromJson(json, fresh) { "minted-0123456789abcdef" }.settings
        assertThat(restored.pairedComputers.map { it.name }).containsExactly("Laptop")
        assertThat(restored.pairedComputers.single().access).isEqualTo(AccessLevel.ReadOnly)
        assertThat(restored.port).isEqualTo(fresh.port)
        assertThat(restored.localName).isEqualTo(fresh.localName)
    }

    @Test fun `foreign, newer or broken files are refused`() {
        assertThrows(NotABackupException::class.java) { SettingsBackup.fromJson("{}", fresh) { "x" } }
        assertThrows(NotABackupException::class.java) { SettingsBackup.fromJson("not json", fresh) { "x" } }
        val newer = """{"format":"droid-mcp-settings","version":99,"settings":{}}"""
        val e = assertThrows(NotABackupException::class.java) { SettingsBackup.fromJson(newer, fresh) { "x" } }
        assertThat(e.message).contains("newer")
        val broken = """{"format":"droid-mcp-settings","version":1}"""
        assertThrows(NotABackupException::class.java) { SettingsBackup.fromJson(broken, fresh) { "x" } }
    }

    @Test fun `encryption round-trips, and a wrong password or a changed byte gives nothing`() {
        val plain = "hello backup".toByteArray()
        val sealed = BackupCrypto.encrypt(plain, "correct horse".toCharArray(), iterations = 1_000)
        assertThat(String(sealed.copyOfRange(0, 8))).isEqualTo("DMCPBAK1")
        assertThat(BackupCrypto.decrypt(sealed, "correct horse".toCharArray())).isEqualTo(plain)
        assertThat(BackupCrypto.decrypt(sealed, "wrong horse".toCharArray())).isNull()
        val tampered = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertThat(BackupCrypto.decrypt(tampered, "correct horse".toCharArray())).isNull()
        // The header is authenticated too.
        val header = sealed.copyOf().also { it[20] = (it[20] + 1).toByte() }
        assertThat(BackupCrypto.decrypt(header, "correct horse".toCharArray())).isNull()
        assertThrows(NotABackupException::class.java) { BackupCrypto.decrypt("plain text file".toByteArray(), "x".toCharArray()) }
        // Two backups of the same thing look different (fresh salt and IV).
        assertThat(BackupCrypto.encrypt(plain, "p".toCharArray(), 1_000)).isNotEqualTo(BackupCrypto.encrypt(plain, "p".toCharArray(), 1_000))
    }

    @Test fun `the default work factor`() {
        assertThat(BackupCrypto.ITERATIONS).isAtLeast(600_000)
    }

    @Test fun `manager restores settings, the keystore, and restarts the server`() = runTest(dispatcher) {
        val keystore = temp.newFile("droid-mcp-tls.p12").apply { writeBytes(byteArrayOf(7, 7, 7)) }
        val oldPhone = FakeSettingsStore(old)
        val backup = BackupManager(oldPhone, FakeServer(), keystore).export(withSecrets = true, password = "long password".toCharArray())

        keystore.writeBytes(byteArrayOf(0))
        val newPhone = FakeSettingsStore(fresh.copy(setupCompleted = true))
        val server = FakeServer()
        val manager = BackupManager(newPhone, server, keystore)
        assertThat(manager.open(backup, "bad password".toCharArray())).isNull()
        val contents = manager.open(backup, "long password".toCharArray())!!
        manager.restore(contents)

        assertThat(keystore.readBytes()).isEqualTo(byteArrayOf(7, 7, 7))
        assertThat(newPhone.state.value.pairedComputers).containsExactly(laptop)
        assertThat(newPhone.state.value.token).isEqualTo(old.token)
        assertThat(newPhone.state.value.setupCompleted).isTrue()
        assertThat(server.calls).containsExactly("restartIfRunning")
    }

    @Test fun `passwords and the restore summary`() {
        assertThat(validateBackupPassword("short", "short")).isNotNull()
        assertThat(validateBackupPassword("long enough", "long enougH")).isEqualTo("The passwords don't match")
        assertThat(validateBackupPassword("long enough", "long enough")).isNull()

        val withSecrets = BackupContents(old, byteArrayOf(1), hasSecrets = true, computerCount = 1)
        assertThat(describeRestore(withSecrets)).contains("Its computer and its token come back")
        assertThat(describeRestore(withSecrets)).contains("certificate")
        val without = BackupContents(old, null, hasSecrets = false, computerCount = 2)
        assertThat(describeRestore(without)).contains("2 computers come back with new tokens")
    }

    private class FakeBackups : BackupControl {
        var restored: BackupContents? = null
        val contents = BackupContents(AppSettings(), null, hasSecrets = false, computerCount = 0)
        override suspend fun export(withSecrets: Boolean, password: CharArray) = "sealed:$withSecrets:${String(password)}".toByteArray()
        override suspend fun open(data: ByteArray, password: CharArray): BackupContents? = when {
            String(data) == "junk" -> throw NotABackupException("Not a droid-mcp backup")
            String(password) == "right password" -> contents
            else -> null
        }
        override suspend fun restore(contents: BackupContents) {
            restored = contents
        }
    }

    private class FakeDocuments : DocumentIo {
        val files = mutableMapOf<String, ByteArray>()
        override suspend fun read(uri: String) = files[uri] ?: error("missing")
        override suspend fun write(uri: String, bytes: ByteArray) {
            files[uri] = bytes
        }
    }

    @Test fun `export asks for a password, then a place, then writes`() = runTest(dispatcher) {
        val docs = FakeDocuments()
        val vm = SettingsViewModel(FakeSettingsStore(), FakeServer(), "1.0", backups = FakeBackups(), documents = docs)
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.StartExport)
        vm.onIntent(SettingsIntent.EditBackupPassword("right password"))
        vm.onIntent(SettingsIntent.EditBackupConfirm("wrong"))
        vm.onIntent(SettingsIntent.ConfirmExport)
        assertThat((vm.state.value.backup as BackupDialog.Export).error).isNotNull()

        vm.onIntent(SettingsIntent.EditBackupConfirm("right password"))
        vm.onIntent(SettingsIntent.SetBackupSecrets(true))
        vm.onIntent(SettingsIntent.ConfirmExport)
        assertThat(vm.effects.first()).isEqualTo(SettingsEffect.PickBackupDestination(SettingsBackup.FILE_NAME))

        vm.onIntent(SettingsIntent.BackupDestinationChosen("content://backup"))
        advanceUntilIdle()
        assertThat(String(docs.files.getValue("content://backup"))).isEqualTo("sealed:true:right password")
        assertThat(vm.state.value.backup).isNull()
    }

    @Test fun `restore asks for the password, then confirmation`() = runTest(dispatcher) {
        val backups = FakeBackups()
        val docs = FakeDocuments().apply { files["content://file"] = "sealed".toByteArray(); files["content://junk"] = "junk".toByteArray() }
        val vm = SettingsViewModel(FakeSettingsStore(), FakeServer(), "1.0", backups = backups, documents = docs)
        advanceUntilIdle()

        vm.onIntent(SettingsIntent.StartImport)
        assertThat(vm.effects.first()).isEqualTo(SettingsEffect.PickBackupSource)
        vm.onIntent(SettingsIntent.BackupSourceChosen("content://file"))
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.EditBackupPassword("nope"))
        vm.onIntent(SettingsIntent.ConfirmUnlock)
        advanceUntilIdle()
        assertThat((vm.state.value.backup as BackupDialog.Unlock).error).isEqualTo("Wrong password")

        vm.onIntent(SettingsIntent.EditBackupPassword("right password"))
        vm.onIntent(SettingsIntent.ConfirmUnlock)
        advanceUntilIdle()
        assertThat(vm.state.value.backup).isInstanceOf(BackupDialog.ConfirmRestore::class.java)
        vm.onIntent(SettingsIntent.ConfirmRestore)
        advanceUntilIdle()
        assertThat(backups.restored).isEqualTo(backups.contents)
        assertThat(vm.effects.first()).isEqualTo(SettingsEffect.Message("Settings restored"))

        // Something that isn't a backup says so and closes the dialog.
        vm.onIntent(SettingsIntent.BackupSourceChosen("content://junk"))
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.EditBackupPassword("whatever"))
        vm.onIntent(SettingsIntent.ConfirmUnlock)
        advanceUntilIdle()
        assertThat(vm.state.value.backup).isNull()
        assertThat(vm.effects.first()).isEqualTo(SettingsEffect.Message("Not a droid-mcp backup"))
    }
}
