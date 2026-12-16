package io.droidmcp.app.ui

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Offer [text] as a file named [fileName] through the share sheet. The file lives in its own
 * cache folder, replaced on every share, so nothing older lingers there.
 */
suspend fun Context.shareTextFile(text: String, fileName: String, mimeType: String, title: String) {
    val file = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, SHARED_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        File(dir, fileName).apply { writeText(text) }
    }
    val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType(mimeType)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(Intent.createChooser(send, title))
}

/** Must match the `shared` entry in res/xml/file_paths.xml. */
private const val SHARED_DIR = "shared"
