package io.droidmcp.app.data.backup

import io.droidmcp.app.R
import io.droidmcp.app.data.server.validateLocalName
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.data.settings.SettingsRepository
import io.droidmcp.app.data.settings.ThemeMode
import io.droidmcp.app.feature.settings.IDLE_STOP_CHOICES
import io.droidmcp.app.ui.text.Strings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** What a backup file holds once opened. */
data class BackupContents(
    /** The settings to apply; see [SettingsBackup.restore] for what's kept from the phone. */
    val settings: AppSettings,
    /** The HTTPS keystore (PKCS12), present only in a backup made with secrets. */
    val tlsKeystore: ByteArray?,
    /** Made with tokens and the certificate, so connected computers keep working. */
    val hasSecrets: Boolean,
    val computerCount: Int,
) {
    override fun equals(other: Any?): Boolean = other is BackupContents && settings == other.settings &&
        hasSecrets == other.hasSecrets && computerCount == other.computerCount &&
        sameBytes(tlsKeystore, other.tlsKeystore)

    private fun sameBytes(a: ByteArray?, b: ByteArray?): Boolean = if (a == null || b == null) a == b else a.contentEquals(b)

    override fun hashCode() = settings.hashCode() * 31 + hasSecrets.hashCode()
}

/** The file isn't a droid-mcp backup, or is from a newer version. */
class NotABackupException(message: String) : Exception(message)

/**
 * Settings backups, for moving to a new phone. A backup is JSON, encrypted with a key derived from
 * the user's password (PBKDF2-SHA256, AES-256-GCM): it holds trusted Wi-Fi names and the
 * approval list even without secrets, and tokens plus the HTTPS private key with them.
 *
 * Not in a backup: things that belong to this phone (root granted, setup done, update checks).
 */
object SettingsBackup {

    const val FILE_NAME = "droid-mcp-settings.dmcpbackup"
    const val MIME_TYPE = "application/octet-stream"
    private const val FORMAT_VERSION = 1

    /** The settings as backup JSON; [tlsKeystore] is included only [withSecrets]. */
    fun toJson(s: AppSettings, withSecrets: Boolean, tlsKeystore: ByteArray?): String = buildJsonObject {
        put("format", "droid-mcp-settings")
        put("version", FORMAT_VERSION)
        putJsonObject("settings") {
            put("port", s.port)
            put("readOnly", s.readOnly)
            put("tls", s.tlsEnabled)
            put("strictShellPolicy", s.strictShellPolicy)
            put("allowFileWrites", s.allowFileWrites)
            put("keepNotificationHistory", s.keepNotificationHistory)
            put("confirmRiskyCalls", s.confirmRiskyCalls)
            putJsonArray("disabledTools") { s.disabledTools.sorted().forEach { add(it) } }
            put("theme", s.themeMode.name)
            put("startOnBoot", s.startOnBoot)
            put("checkForUpdates", s.checkForUpdates)
            put("usbOnly", s.usbOnly)
            put("trustedWifiOnly", s.trustedWifiOnly)
            putJsonArray("trustedNetworks") { s.trustedNetworks.sorted().forEach { add(it) } }
            putJsonObject("trustedFingerprints") { s.trustedFingerprints.toSortedMap().forEach { (k, v) -> put(k, v) } }
            putJsonArray("alwaysAllowedTools") { s.alwaysAllowedTools.sorted().forEach { add(it) } }
            put("localNameEnabled", s.localNameEnabled)
            put("localName", s.localName)
            put("essentialsHintDismissed", s.essentialsHintDismissed)
            put("vpnEnabled", s.vpnEnabled)
            put("activeHoursEnabled", s.activeHoursEnabled)
            put("activeFrom", s.activeFrom)
            put("activeUntil", s.activeUntil)
            putJsonArray("activeDays") { s.activeDays.sorted().forEach { add(it) } }
            put("idleStopMinutes", s.idleStopMinutes)
        }
        // Without secrets the computers keep their names and limits, and get new tokens on restore.
        putJsonArray("computers") {
            s.pairedComputers.forEach { c ->
                addJsonObject {
                    put("name", c.name)
                    put("createdAt", c.createdAt)
                    put("access", c.access.name)
                    putJsonArray("allowedTools") { c.allowedTools.sorted().forEach { add(it) } }
                    put("approvals", c.approvals.name)
                    if (withSecrets) put("token", c.token)
                }
            }
        }
        if (withSecrets) {
            putJsonObject("secrets") {
                s.token?.let { put("token", it) }
                tlsKeystore?.let { put("tlsKeystore", Base64.getEncoder().encodeToString(it)) }
            }
        }
    }.toString()

    /**
     * Reads backup JSON onto [current]: every setting in the file replaces the phone's, and the
     * phone keeps what a backup never holds. Computers without a token in the file get one from
     * [newToken]; without secrets the shared token stays the phone's own.
     *
     * @throws NotABackupException when [json] isn't a backup this version can read.
     */
    fun fromJson(json: String, current: AppSettings, newToken: () -> String): BackupContents {
        val root = runCatching { Json.parseToJsonElement(json).jsonObject }.getOrNull()
            ?: throw NotABackupException(Strings.get(R.string.backup_not_a_backup))
        if ((root["format"] as? JsonPrimitive)?.content != "droid-mcp-settings") throw NotABackupException(Strings.get(R.string.backup_not_a_backup))
        val version = (root["version"] as? JsonPrimitive)?.intOrNull ?: throw NotABackupException(Strings.get(R.string.backup_not_a_backup))
        if (version > FORMAT_VERSION) throw NotABackupException(Strings.get(R.string.backup_too_new))
        return try {
            val s = root["settings"]!!.jsonObject
            fun bool(key: String, default: Boolean) = (s[key] as? JsonPrimitive)?.booleanOrNull ?: default
            fun minuteOfDay(key: String) = (s[key] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0 until 24 * 60 }
            fun strings(key: String) = (s[key] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet()
            val secrets = root["secrets"] as? JsonObject
            val computers = (root["computers"] as? JsonArray).orEmpty().map { element ->
                val c = element.jsonObject
                PairedComputer(
                    name = c["name"]!!.jsonPrimitive.content,
                    token = (c["token"] as? JsonPrimitive)?.content ?: newToken(),
                    createdAt = c["createdAt"]?.jsonPrimitive?.long ?: 0L,
                    access = AccessLevel.entries.firstOrNull { it.name == c["access"]?.jsonPrimitive?.content } ?: AccessLevel.Chosen,
                    allowedTools = (c["allowedTools"] as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet(),
                    // Backups from before approval levels have none: the phone's setting, as then.
                    approvals = (c["approvals"] as? JsonPrimitive)?.content?.let(SettingsRepository::approvalLevel) ?: ApprovalLevel.Phone,
                )
            }
                // A file can say anything: keep only names the app itself would accept, once each.
                .filter { usableComputerName(it.name) }
                .distinctBy { it.name.lowercase() }
            val restored = current.copy(
                port = s["port"]?.jsonPrimitive?.int?.takeIf { it in 1024..65535 && it != AppSettings.TLS_PORT } ?: current.port,
                readOnly = bool("readOnly", current.readOnly),
                tlsEnabled = bool("tls", current.tlsEnabled),
                strictShellPolicy = bool("strictShellPolicy", current.strictShellPolicy),
                allowFileWrites = bool("allowFileWrites", current.allowFileWrites),
                keepNotificationHistory = bool("keepNotificationHistory", current.keepNotificationHistory),
                confirmRiskyCalls = bool("confirmRiskyCalls", current.confirmRiskyCalls),
                disabledTools = strings("disabledTools"),
                themeMode = ThemeMode.entries.firstOrNull { it.name == s["theme"]?.jsonPrimitive?.content } ?: current.themeMode,
                startOnBoot = bool("startOnBoot", current.startOnBoot),
                checkForUpdates = bool("checkForUpdates", current.checkForUpdates),
                usbOnly = bool("usbOnly", current.usbOnly),
                trustedWifiOnly = bool("trustedWifiOnly", current.trustedWifiOnly),
                trustedNetworks = strings("trustedNetworks"),
                trustedFingerprints = (s["trustedFingerprints"] as? JsonObject)?.mapValues { it.value.jsonPrimitive.content } ?: emptyMap(),
                alwaysAllowedTools = strings("alwaysAllowedTools"),
                localNameEnabled = bool("localNameEnabled", current.localNameEnabled),
                localName = (s["localName"] as? JsonPrimitive)?.content?.takeIf { validateLocalName(it) == null } ?: current.localName,
                essentialsHintDismissed = bool("essentialsHintDismissed", current.essentialsHintDismissed),
                vpnEnabled = bool("vpnEnabled", current.vpnEnabled),
                activeHoursEnabled = bool("activeHoursEnabled", current.activeHoursEnabled),
                activeFrom = minuteOfDay("activeFrom") ?: current.activeFrom,
                activeUntil = minuteOfDay("activeUntil") ?: current.activeUntil,
                activeDays = (s["activeDays"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.intOrNull?.takeIf { d -> d in 1..7 } }?.toSet()
                    ?: current.activeDays,
                idleStopMinutes = (s["idleStopMinutes"] as? JsonPrimitive)?.intOrNull?.takeIf { it in IDLE_STOP_CHOICES } ?: current.idleStopMinutes,
                pairedComputers = computers,
                token = (secrets?.get("token") as? JsonPrimitive)?.content ?: current.token,
            )
            BackupContents(
                settings = restored,
                tlsKeystore = (secrets?.get("tlsKeystore") as? JsonPrimitive)?.content?.let { Base64.getDecoder().decode(it) },
                hasSecrets = secrets != null,
                computerCount = computers.size,
            )
        } catch (e: NotABackupException) {
            throw e
        } catch (e: Exception) {
            throw NotABackupException(Strings.get(R.string.backup_damaged))
        }
    }
}

/** The rules of the Add a computer dialog; "primary" and "anonymous" are the server's own labels. */
private fun usableComputerName(name: String): Boolean =
    name.isNotBlank() && name == name.trim() && name.length <= 40 && name.none { it.isISOControl() } &&
        !name.equals("primary", ignoreCase = true) && !name.equals("anonymous", ignoreCase = true)

/**
 * Password encryption for backups: `DMCPBAK1 | iterations (4) | salt (16) | iv (12) | AES-GCM`.
 * The header is authenticated as associated data, so tampering with it fails the tag check.
 */
object BackupCrypto {

    private val MAGIC = "DMCPBAK1".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256

    /** OWASP's 2023 figure for PBKDF2-HMAC-SHA256; about a second on a phone, once per backup. */
    const val ITERATIONS = 600_000

    /** Shortest password the app accepts for a backup. */
    const val MIN_PASSWORD = 8

    private val random = SecureRandom()

    fun encrypt(plain: ByteArray, password: CharArray, iterations: Int = ITERATIONS): ByteArray {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(MAGIC.size + 4 + SALT_BYTES + IV_BYTES)
            .put(MAGIC).putInt(iterations).put(salt).put(iv).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        return header + cipher.doFinal(plain)
    }

    /**
     * The plain bytes, or null when [password] is wrong (or the file was changed).
     * @throws NotABackupException when [data] isn't a backup at all.
     */
    fun decrypt(data: ByteArray, password: CharArray): ByteArray? {
        val headerSize = MAGIC.size + 4 + SALT_BYTES + IV_BYTES
        if (data.size < headerSize + TAG_BITS / 8 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw NotABackupException(Strings.get(R.string.backup_not_a_backup))
        }
        val buffer = ByteBuffer.wrap(data, MAGIC.size, headerSize - MAGIC.size)
        val iterations = buffer.int
        // A forged header can't make the phone spin for minutes.
        if (iterations !in 1..MAX_ITERATIONS) throw NotABackupException(Strings.get(R.string.backup_not_a_backup))
        val salt = ByteArray(SALT_BYTES).also { buffer.get(it) }
        val iv = ByteArray(IV_BYTES).also { buffer.get(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(password, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(data, 0, headerSize)
        return try {
            cipher.doFinal(data, headerSize, data.size - headerSize)
        } catch (_: AEADBadTagException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    private const val MAX_ITERATIONS = 5_000_000

    private fun key(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
