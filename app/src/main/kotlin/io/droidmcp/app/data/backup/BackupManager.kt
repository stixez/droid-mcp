package io.droidmcp.app.data.backup

import io.droidmcp.app.R
import io.droidmcp.app.data.server.ServerControl
import io.droidmcp.app.data.settings.SettingsRepository
import io.droidmcp.app.data.settings.SettingsStore
import io.droidmcp.app.ui.text.Strings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** What the Settings screen needs to make and restore backups; [BackupManager] is the real one. */
interface BackupControl {
    /** An encrypted backup of the current settings; with [withSecrets], tokens and the HTTPS key too. */
    suspend fun export(withSecrets: Boolean, password: CharArray): ByteArray

    /**
     * Opens a backup. Null when [password] is wrong.
     * @throws NotABackupException when [data] isn't a backup this version can read.
     */
    suspend fun open(data: ByteArray, password: CharArray): BackupContents?

    /** Replace the phone's settings with [contents] and restart a running server. */
    suspend fun restore(contents: BackupContents)
}

/** Reads and writes the files the user picks (Storage Access Framework URIs). */
interface DocumentIo {
    suspend fun read(uri: String): ByteArray
    suspend fun write(uri: String, bytes: ByteArray)
}

class BackupManager(
    private val settings: SettingsStore,
    private val server: ServerControl,
    /** The server's HTTPS keystore (PKCS12). */
    private val tlsKeystore: File,
) : BackupControl {

    override suspend fun export(withSecrets: Boolean, password: CharArray): ByteArray = withContext(Dispatchers.Default) {
        val keystore = if (withSecrets) withContext(Dispatchers.IO) { tlsKeystore.takeIf { it.exists() }?.readBytes() } else null
        val json = SettingsBackup.toJson(settings.snapshot(), withSecrets, keystore)
        BackupCrypto.encrypt(json.toByteArray(Charsets.UTF_8), password)
    }

    override suspend fun open(data: ByteArray, password: CharArray): BackupContents? = withContext(Dispatchers.Default) {
        val plain = BackupCrypto.decrypt(data, password) ?: return@withContext null
        SettingsBackup.fromJson(plain.toString(Charsets.UTF_8), settings.snapshot(), SettingsRepository::newToken)
    }

    override suspend fun restore(contents: BackupContents) {
        contents.tlsKeystore?.let { bytes ->
            withContext(Dispatchers.IO) {
                // Temp file then rename, like SelfSignedCert, so a kill mid-write can't leave half a keystore.
                val tmp = File(tlsKeystore.parentFile, "${tlsKeystore.name}.restore")
                tmp.writeBytes(bytes)
                try {
                    Files.move(tmp.toPath(), tlsKeystore.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                } catch (e: IOException) {
                    tmp.delete()
                    throw IOException(Strings.get(R.string.backup_certificate_save_failed), e)
                }
            }
        }
        settings.update { current ->
            // What a backup never holds stays the phone's own.
            contents.settings.copy(
                setupCompleted = current.setupCompleted,
                rootGranted = current.rootGranted,
                lastUpdateCheck = current.lastUpdateCheck,
                latestVersion = current.latestVersion,
                dismissedUpdate = current.dismissedUpdate,
            )
        }
        // Computers and tokens are loaded when the server is built.
        server.restartIfRunning()
    }
}
