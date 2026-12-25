package io.droidmcp.app.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import io.droidmcp.app.data.server.ActiveHours
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64

/** Light, dark, or whatever the phone uses. */
enum class ThemeMode { System, Light, Dark }

/** How much of the server a paired computer may use. */
enum class AccessLevel {
    /** Every tool switched on for the phone. */
    Everything,

    /** Only tools that read, never ones that send, change or delete. */
    ReadOnly,

    /** Only the tools in [PairedComputer.allowedTools]. */
    Chosen,
}

/** When the phone asks before a paired computer's calls run. */
enum class ApprovalLevel {
    /** As "Ask before risky actions" on the Tools screen says for everyone. */
    Phone,

    /** Before anything that sends, changes, deletes or goes online, even with that switch off. */
    Risky,

    /** Before every call, reads included. */
    Every,
}

/** A computer with its own token, revocable on its own, and its own limit on tools. */
data class PairedComputer(
    val name: String,
    val token: String,
    val createdAt: Long,
    val access: AccessLevel = AccessLevel.Everything,
    /** The tools it may use when [access] is [AccessLevel.Chosen]; ignored otherwise. */
    val allowedTools: Set<String> = emptySet(),
    val approvals: ApprovalLevel = ApprovalLevel.Phone,
) {
    /** Pure: whether this computer may see and call the tool [toolName]. */
    fun allows(toolName: String, readOnly: Boolean): Boolean = when (access) {
        AccessLevel.Everything -> true
        AccessLevel.ReadOnly -> readOnly
        AccessLevel.Chosen -> toolName in allowedTools
    }
}

/** Everything the user can configure, as one immutable snapshot. */
data class AppSettings(
    /** Bearer token clients send. Generated once and kept, so pairings survive restarts. */
    val token: String? = null,
    val port: Int = DEFAULT_PORT,
    val readOnly: Boolean = false,
    val tlsEnabled: Boolean = false,
    /** Shell tools refuse sensitive settings and permission grants when true. */
    val strictShellPolicy: Boolean = true,
    /** Opt-in for write_file, move_file, delete_file and create_directory. */
    val allowFileWrites: Boolean = false,
    /** Opt-in: keep a day of notifications on the phone for list_notification_history. */
    val keepNotificationHistory: Boolean = false,
    /** Ask on the phone before tools that send, delete or change things. */
    val confirmRiskyCalls: Boolean = true,
    /** Tools the user switched off; hidden from tools/list and refused by tools/call. */
    val disabledTools: Set<String> = emptySet(),
    val setupCompleted: Boolean = false,
    /** Root was granted once; a restarted process re-opens the root shell on its own. */
    val rootGranted: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.System,
    /** The user said "Not now" to the screen-control nudge on Home. */
    val essentialsHintDismissed: Boolean = false,
    /** Start the server when the phone finishes booting. */
    val startOnBoot: Boolean = false,
    /** Ask GitHub once a day whether a newer version is out. */
    val checkForUpdates: Boolean = true,
    val lastUpdateCheck: Long = 0L,
    /** Newest version GitHub reported, without the leading "v". */
    val latestVersion: String? = null,
    /** The user tapped "Later" on the banner for this version. */
    val dismissedUpdate: String? = null,
    /** The version a notification has announced, so each is announced once. */
    val notifiedUpdate: String? = null,
    /** Listen on 127.0.0.1 only: reachable through `adb forward` over USB, never over Wi-Fi. */
    val usbOnly: Boolean = false,
    /** Only serve on the Wi-Fi networks in [trustedNetworks]; pause everywhere else. */
    val trustedWifiOnly: Boolean = false,
    /**
     * Wi-Fi names (SSIDs) the server may run on: the only ones with [trustedWifiOnly], and the
     * ones it serves on without asking when HTTPS is off.
     */
    val trustedNetworks: Set<String> = emptySet(),
    /**
     * Fingerprint ([io.droidmcp.app.data.server.LocalNetwork.fingerprint]) -> the trusted network's
     * name, or "" for one trusted while its name was hidden, or a wired one. Recognises a trusted
     * network while Android hides its name. Only for serving without HTTPS, not "trusted Wi-Fi only".
     */
    val trustedFingerprints: Map<String, String> = emptyMap(),
    /** Tools that run without asking even when approvals are on. */
    val alwaysAllowedTools: Set<String> = emptySet(),
    /** Computers paired with their own tokens. */
    val pairedComputers: List<PairedComputer> = emptyList(),
    /** Answer for `<localName>.local` on the Wi-Fi, so clients needn't know the phone's address. */
    val localNameEnabled: Boolean = true,
    val localName: String = DEFAULT_LOCAL_NAME,
    /** The HTTPS certificate was made again (new names, or an upgrade); Home says so until dismissed. */
    val certificateChanged: Boolean = false,
    /** Also answer on Tailscale and other VPNs; off, requests that arrive there get 403. */
    val vpnEnabled: Boolean = false,
    /** The phone's last Tailscale address, named in the HTTPS certificate while [vpnEnabled]. */
    val tailscaleAddress: String? = null,
    /** Serve only during [activeFrom]..[activeUntil] on [activeDays]; pause outside them. */
    val activeHoursEnabled: Boolean = false,
    /** Minutes after midnight. */
    val activeFrom: Int = ActiveHours.DEFAULT_START,
    val activeUntil: Int = ActiveHours.DEFAULT_END,
    /** 1 = Monday … 7 = Sunday. */
    val activeDays: Set<Int> = ActiveHours.WEEKDAYS,
    /** Stop the server after this many minutes without a tool call; 0 never. */
    val idleStopMinutes: Int = 0,
) {
    /** The port the server binds: the fixed HTTPS port when HTTPS is on, else [port]. */
    val activePort: Int get() = if (tlsEnabled) TLS_PORT else port

    /** Host names the HTTPS certificate must carry, so clients that check names accept it. */
    fun certificateHosts(localNameSupported: Boolean): List<String> =
        listOfNotNull("localhost", if (localNameSupported && localNameEnabled) "$localName.local" else null)

    /** The active hours while they're on, else null. */
    fun activeHours(): ActiveHours? = if (activeHoursEnabled) ActiveHours(activeFrom, activeUntil, activeDays) else null

    /** IP addresses the HTTPS certificate must carry: loopback for USB, and Tailscale's when served. */
    fun certificateAddresses(): List<String> =
        listOfNotNull("127.0.0.1", tailscaleAddress?.takeIf { vpnEnabled })

    companion object {
        const val DEFAULT_PORT = 8080
        const val TLS_PORT = 8443
        const val DEFAULT_LOCAL_NAME = "droid-mcp"
    }
}

/** Settings source the features depend on; [SettingsRepository] is the DataStore-backed one. */
interface SettingsStore {
    val settings: Flow<AppSettings>
    suspend fun snapshot(): AppSettings
    suspend fun update(transform: (AppSettings) -> AppSettings)

    /** The persisted token, generating and saving one on first use. */
    suspend fun ensureToken(): String

    /** Replace the token; every client has to re-pair. */
    suspend fun rotateToken(): String
}

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

class SettingsRepository(context: Context) : SettingsStore {

    private val store = context.applicationContext.dataStore

    override val settings: Flow<AppSettings> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { it.toSettings() }

    override suspend fun snapshot(): AppSettings = settings.first()

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        store.edit { prefs ->
            val updated = transform(prefs.toSettings())
            prefs.write(updated)
        }
    }

    override suspend fun ensureToken(): String {
        var token: String? = null
        store.edit { prefs ->
            token = prefs[Keys.TOKEN] ?: newToken().also { prefs[Keys.TOKEN] = it }
        }
        return checkNotNull(token)
    }

    override suspend fun rotateToken(): String {
        val fresh = newToken()
        store.edit { it[Keys.TOKEN] = fresh }
        return fresh
    }

    private fun Preferences.toSettings() = AppSettings(
        token = this[Keys.TOKEN],
        port = this[Keys.PORT] ?: AppSettings.DEFAULT_PORT,
        readOnly = this[Keys.READ_ONLY] ?: false,
        tlsEnabled = this[Keys.TLS] ?: false,
        strictShellPolicy = this[Keys.STRICT_SHELL] ?: true,
        allowFileWrites = this[Keys.FILE_WRITES] ?: false,
        keepNotificationHistory = this[Keys.NOTIFICATION_HISTORY] ?: false,
        confirmRiskyCalls = this[Keys.CONFIRM_RISKY] ?: true,
        disabledTools = this[Keys.DISABLED_TOOLS] ?: emptySet(),
        setupCompleted = this[Keys.SETUP_DONE] ?: false,
        rootGranted = this[Keys.ROOT_GRANTED] ?: false,
        themeMode = this[Keys.THEME]?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } } ?: ThemeMode.System,
        essentialsHintDismissed = this[Keys.ESSENTIALS_HINT_DISMISSED] ?: false,
        startOnBoot = this[Keys.START_ON_BOOT] ?: false,
        checkForUpdates = this[Keys.CHECK_UPDATES] ?: true,
        lastUpdateCheck = this[Keys.LAST_UPDATE_CHECK] ?: 0L,
        latestVersion = this[Keys.LATEST_VERSION],
        dismissedUpdate = this[Keys.DISMISSED_UPDATE],
        notifiedUpdate = this[Keys.NOTIFIED_UPDATE],
        usbOnly = this[Keys.USB_ONLY] ?: false,
        trustedWifiOnly = this[Keys.TRUSTED_WIFI_ONLY] ?: false,
        trustedNetworks = this[Keys.TRUSTED_NETWORKS] ?: emptySet(),
        trustedFingerprints = decodeFingerprints(this[Keys.TRUSTED_FINGERPRINTS] ?: emptySet()),
        alwaysAllowedTools = this[Keys.ALWAYS_ALLOWED] ?: emptySet(),
        pairedComputers = decodeComputers(this[Keys.PAIRED_COMPUTERS] ?: emptySet()),
        localNameEnabled = this[Keys.LOCAL_NAME_ENABLED] ?: true,
        localName = this[Keys.LOCAL_NAME] ?: AppSettings.DEFAULT_LOCAL_NAME,
        certificateChanged = this[Keys.CERTIFICATE_CHANGED] ?: false,
        vpnEnabled = this[Keys.VPN_ENABLED] ?: false,
        tailscaleAddress = this[Keys.TAILSCALE_ADDRESS],
        activeHoursEnabled = this[Keys.ACTIVE_HOURS] ?: false,
        activeFrom = this[Keys.ACTIVE_FROM]?.takeIf { it in 0 until MINUTES_PER_DAY } ?: ActiveHours.DEFAULT_START,
        activeUntil = this[Keys.ACTIVE_UNTIL]?.takeIf { it in 0 until MINUTES_PER_DAY } ?: ActiveHours.DEFAULT_END,
        activeDays = this[Keys.ACTIVE_DAYS]?.mapNotNull { it.toIntOrNull()?.takeIf { d -> d in 1..7 } }?.toSet() ?: ActiveHours.WEEKDAYS,
        idleStopMinutes = this[Keys.IDLE_STOP] ?: 0,
    )

    private fun MutablePreferences.write(s: AppSettings) {
        if (s.token != null) this[Keys.TOKEN] = s.token else remove(Keys.TOKEN)
        this[Keys.PORT] = s.port
        this[Keys.READ_ONLY] = s.readOnly
        this[Keys.TLS] = s.tlsEnabled
        this[Keys.STRICT_SHELL] = s.strictShellPolicy
        this[Keys.FILE_WRITES] = s.allowFileWrites
        this[Keys.NOTIFICATION_HISTORY] = s.keepNotificationHistory
        this[Keys.CONFIRM_RISKY] = s.confirmRiskyCalls
        this[Keys.DISABLED_TOOLS] = s.disabledTools
        this[Keys.SETUP_DONE] = s.setupCompleted
        this[Keys.ROOT_GRANTED] = s.rootGranted
        this[Keys.THEME] = s.themeMode.name
        this[Keys.ESSENTIALS_HINT_DISMISSED] = s.essentialsHintDismissed
        this[Keys.START_ON_BOOT] = s.startOnBoot
        this[Keys.CHECK_UPDATES] = s.checkForUpdates
        this[Keys.LAST_UPDATE_CHECK] = s.lastUpdateCheck
        if (s.latestVersion != null) this[Keys.LATEST_VERSION] = s.latestVersion else remove(Keys.LATEST_VERSION)
        if (s.dismissedUpdate != null) this[Keys.DISMISSED_UPDATE] = s.dismissedUpdate else remove(Keys.DISMISSED_UPDATE)
        if (s.notifiedUpdate != null) this[Keys.NOTIFIED_UPDATE] = s.notifiedUpdate else remove(Keys.NOTIFIED_UPDATE)
        this[Keys.USB_ONLY] = s.usbOnly
        this[Keys.TRUSTED_WIFI_ONLY] = s.trustedWifiOnly
        this[Keys.TRUSTED_NETWORKS] = s.trustedNetworks
        this[Keys.TRUSTED_FINGERPRINTS] = encodeFingerprints(s.trustedFingerprints)
        this[Keys.ALWAYS_ALLOWED] = s.alwaysAllowedTools
        this[Keys.PAIRED_COMPUTERS] = encodeComputers(s.pairedComputers)
        this[Keys.LOCAL_NAME_ENABLED] = s.localNameEnabled
        this[Keys.LOCAL_NAME] = s.localName
        this[Keys.CERTIFICATE_CHANGED] = s.certificateChanged
        this[Keys.VPN_ENABLED] = s.vpnEnabled
        if (s.tailscaleAddress != null) this[Keys.TAILSCALE_ADDRESS] = s.tailscaleAddress else remove(Keys.TAILSCALE_ADDRESS)
        this[Keys.ACTIVE_HOURS] = s.activeHoursEnabled
        this[Keys.ACTIVE_FROM] = s.activeFrom
        this[Keys.ACTIVE_UNTIL] = s.activeUntil
        this[Keys.ACTIVE_DAYS] = s.activeDays.map { it.toString() }.toSet()
        this[Keys.IDLE_STOP] = s.idleStopMinutes
    }

    private object Keys {
        val TOKEN = stringPreferencesKey("token")
        val PORT = intPreferencesKey("port")
        val READ_ONLY = booleanPreferencesKey("read_only")
        val TLS = booleanPreferencesKey("tls")
        val STRICT_SHELL = booleanPreferencesKey("strict_shell")
        val FILE_WRITES = booleanPreferencesKey("file_writes")
        val NOTIFICATION_HISTORY = booleanPreferencesKey("notification_history")
        val CONFIRM_RISKY = booleanPreferencesKey("confirm_risky")
        val DISABLED_TOOLS = stringSetPreferencesKey("disabled_tools")
        val SETUP_DONE = booleanPreferencesKey("setup_done")
        val ROOT_GRANTED = booleanPreferencesKey("root_granted")
        val THEME = stringPreferencesKey("theme")
        val ESSENTIALS_HINT_DISMISSED = booleanPreferencesKey("essentials_hint_dismissed")
        val START_ON_BOOT = booleanPreferencesKey("start_on_boot")
        val CHECK_UPDATES = booleanPreferencesKey("check_updates")
        val LAST_UPDATE_CHECK = longPreferencesKey("last_update_check")
        val LATEST_VERSION = stringPreferencesKey("latest_version")
        val DISMISSED_UPDATE = stringPreferencesKey("dismissed_update")
        val NOTIFIED_UPDATE = stringPreferencesKey("notified_update")
        val USB_ONLY = booleanPreferencesKey("usb_only")
        val TRUSTED_WIFI_ONLY = booleanPreferencesKey("trusted_wifi_only")
        val TRUSTED_NETWORKS = stringSetPreferencesKey("trusted_networks")
        val TRUSTED_FINGERPRINTS = stringSetPreferencesKey("trusted_fingerprints")
        val ALWAYS_ALLOWED = stringSetPreferencesKey("always_allowed_tools")
        val PAIRED_COMPUTERS = stringSetPreferencesKey("paired_computers")
        val LOCAL_NAME_ENABLED = booleanPreferencesKey("local_name_enabled")
        val LOCAL_NAME = stringPreferencesKey("local_name")
        val CERTIFICATE_CHANGED = booleanPreferencesKey("certificate_changed")
        val VPN_ENABLED = booleanPreferencesKey("vpn_enabled")
        val TAILSCALE_ADDRESS = stringPreferencesKey("tailscale_address")
        val ACTIVE_HOURS = booleanPreferencesKey("active_hours")
        val ACTIVE_FROM = intPreferencesKey("active_from")
        val ACTIVE_UNTIL = intPreferencesKey("active_until")
        val ACTIVE_DAYS = stringSetPreferencesKey("active_days")
        val IDLE_STOP = intPreferencesKey("idle_stop_minutes")
    }

    companion object {
        private val random = SecureRandom()
        private const val MINUTES_PER_DAY = 24 * 60
        private const val FIELD_SEPARATOR = '\u001f'

        /**
         * One entry per computer: name, token, time, access level, allowed tools (comma
         * separated) and approval level, joined by a unit separator nobody types. Entries from
         * before access levels have only the first three fields and read as
         * [AccessLevel.Everything]; entries from before approval levels have five and read as
         * [ApprovalLevel.Phone].
         */
        internal fun encodeComputers(list: List<PairedComputer>): Set<String> =
            list.map {
                listOf(
                    it.name, it.token, it.createdAt.toString(), it.access.name,
                    it.allowedTools.sorted().joinToString(","), it.approvals.name,
                ).joinToString(FIELD_SEPARATOR.toString())
            }.toSet()

        internal fun decodeComputers(raw: Set<String>): List<PairedComputer> =
            raw.mapNotNull { entry ->
                val parts = entry.split(FIELD_SEPARATOR)
                if (parts.size != 3 && parts.size != 5 && parts.size != 6) return@mapNotNull null
                val computer = PairedComputer(parts[0], parts[1], parts[2].toLongOrNull() ?: 0L)
                if (parts.size == 3) return@mapNotNull computer
                // An unknown level (from a newer version) falls back to the narrowest one.
                val access = AccessLevel.entries.firstOrNull { it.name == parts[3] } ?: AccessLevel.Chosen
                val approvals = if (parts.size == 6) approvalLevel(parts[5]) else ApprovalLevel.Phone
                computer.copy(access = access, allowedTools = parts[4].split(',').filter { it.isNotBlank() }.toSet(), approvals = approvals)
            }.sortedBy { it.createdAt }

        /** An unknown name (from a newer version) asks the most. */
        internal fun approvalLevel(name: String?): ApprovalLevel =
            ApprovalLevel.entries.firstOrNull { it.name == name } ?: ApprovalLevel.Every

        internal fun encodeFingerprints(map: Map<String, String>): Set<String> =
            map.map { (fingerprint, name) -> "$fingerprint$FIELD_SEPARATOR$name" }.toSet()

        internal fun decodeFingerprints(raw: Set<String>): Map<String, String> =
            raw.mapNotNull { entry ->
                val parts = entry.split(FIELD_SEPARATOR)
                if (parts.size != 2 || parts[0].isEmpty()) null else parts[0] to parts[1]
            }.toMap()

        /** 32 random bytes, URL-safe base64: 43 chars, well above the server's 16-char floor. */
        fun newToken(): String {
            val bytes = ByteArray(32).also(random::nextBytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
