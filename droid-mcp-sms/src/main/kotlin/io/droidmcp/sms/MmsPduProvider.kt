package io.droidmcp.sms

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/**
 * Hands an outgoing MMS to Android's MMS service, which takes it only as a content URI. Not
 * exported: only an app given access to one URI can read it, and only that file.
 */
internal class MmsPduProvider : ContentProvider() {

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment?.takeIf(NAME::matches) ?: throw FileNotFoundException("No such message")
        if (mode != "r") throw SecurityException("Read only")
        return ParcelFileDescriptor.open(File(directory(requireNotNull(context)), name), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = "application/vnd.wap.mms-message"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    companion object {
        private val NAME = Regex("[0-9a-f-]{36}\\.pdu")
        private const val STALE_MS = 24 * 60 * 60 * 1000L

        private fun directory(context: Context) = File(context.cacheDir, "droid-mcp-mms")

        /** Saves [pdu] for the MMS service; delete the file once it was sent. */
        fun save(context: Context, pdu: ByteArray): Pair<File, Uri> {
            val dir = directory(context).apply { mkdirs() }
            // Left behind by a send that never reported back.
            dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > STALE_MS }?.forEach { it.delete() }
            val file = File(dir, "${UUID.randomUUID()}.pdu").apply { writeBytes(pdu) }
            return file to Uri.parse("content://${context.packageName}.droidmcp.mms/${file.name}")
        }
    }
}
