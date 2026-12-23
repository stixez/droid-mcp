package io.droidmcp.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.URLConnection

/**
 * What came of one share.
 *
 * @property saved The items now in the [SharedInbox].
 * @property failed One entry for each thing that couldn't be kept.
 */
data class ShareResult(val saved: List<SharedItem>, val failed: List<ShareProblem>)

/** How far one share is. [totalBytes] is null when the sharing app doesn't say how big the file is. */
data class ShareProgress(val index: Int, val count: Int, val name: String?, val bytes: Long, val totalBytes: Long?)

/**
 * Saves what another app shares into the [SharedInbox]. Call it from an exported activity that
 * handles `ACTION_SEND` and `ACTION_SEND_MULTIPLE`, and keep that activity open until it returns:
 * Android takes the access to the shared files away when the activity goes.
 *
 * Any app can start such an activity, so only `content://` addresses are read, and none of the
 * app's own: a `file://` path or an address of its own provider would make the app copy its private
 * files into a place clients can read.
 */
class ShareReceiver(private val context: Context, private val inbox: SharedInbox = SharedInbox(context)) {

    /** Copies everything in [intent]. Cancelling stops the copy; what was already saved stays. */
    suspend fun receive(intent: Intent, onProgress: (ShareProgress) -> Unit = {}): ShareResult = withContext(Dispatchers.IO) {
        val content = SharedContent.of(intent)
        val sharedAt = System.currentTimeMillis()
        val saved = mutableListOf<SharedItem>()
        val failed = mutableListOf<ShareProblem>()
        fun keep(save: () -> SharedItem) {
            try {
                saved += save()
            } catch (e: ShareException) {
                failed += e.problem
            }
        }
        content.texts.forEach { text -> keep { inbox.addText(text, content.title, sharedAt) } }
        content.uris.forEachIndexed { index, uri ->
            ensureActive()
            keep { save(uri, intent.type, sharedAt) { name, bytes, size ->
                ensureActive()
                onProgress(ShareProgress(index, content.uris.size, name, bytes, size))
            } }
        }
        repeat(content.dropped) { failed += ShareProblem.InboxFull }
        ShareResult(saved, failed)
    }

    private fun save(uri: Uri, intentType: String?, sharedAt: Long, onBytes: (String?, Long, Long?) -> Unit): SharedItem {
        if (!isForeign(uri)) throw ShareException(ShareProblem.Unreadable)
        val resolver = context.contentResolver
        val (rawName, size) = details(resolver, uri)
        val type = runCatching { resolver.getType(uri) }.getOrNull() ?: intentType?.takeIf { '*' !in it }
            ?: rawName?.let(URLConnection::guessContentTypeFromName) ?: "application/octet-stream"
        val name = fileName(rawName, MimeTypeMap.getSingleton().getExtensionFromMimeType(type))
        onBytes(name, 0, size)
        return inbox.addFile(name, type, sharedAt, size, { onBytes(name, it, size) }) { resolver.openInputStream(uri) }
    }

    private fun isForeign(uri: Uri): Boolean {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return false
        // Another profile's address carries its user number: 10@authority.
        val authority = uri.authority?.substringAfterLast('@') ?: return false
        return context.packageManager.resolveContentProvider(authority, 0)?.packageName != context.packageName
    }

    private fun details(resolver: ContentResolver, uri: Uri): Pair<String?, Long?> = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
            val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)
            name to size?.takeIf { it > 0 }
        }
    }.getOrNull() ?: (null to null)

    internal companion object {
        const val MAX_NAME_LENGTH = 120

        /** Pure: a name safe to save under, with [extension] added when it has none. Never empty. */
        fun fileName(raw: String?, extension: String?): String {
            val clean = raw.orEmpty().substringAfterLast('/').map { if (it.isISOControl() || it in "\\:*?\"<>|") '_' else it }.joinToString("").trim().trimStart('.')
            val base = clean.ifEmpty { "shared" }
            val named = if ('.' in base || extension == null) base else "$base.$extension"
            if (named.length <= MAX_NAME_LENGTH) return named
            val tail = named.substringAfterLast('.', "").take(10)
            return named.take(MAX_NAME_LENGTH - tail.length - 1).trimEnd() + if (tail.isEmpty()) "" else ".$tail"
        }
    }
}

/** The texts and files one share carries. [dropped] is how many were past [MAX_PER_SHARE]. */
internal data class SharedContent(val texts: List<String>, val uris: List<Uri>, val title: String?, val dropped: Int = 0) {
    companion object {
        const val MAX_PER_SHARE = 100

        fun of(intent: Intent): SharedContent {
            val several = intent.action == Intent.ACTION_SEND_MULTIPLE
            // Another app fills these in, with whatever types it likes.
            val streams = runCatching {
                if (several) IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterNotNull()
                else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            }.getOrDefault(emptyList())
            val texts = runCatching {
                if (several) intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT).orEmpty().filterNotNull()
                else listOfNotNull(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
            }.getOrDefault(emptyList())
            // Only when nothing else is there: browsers put a picture of the page in the clip, for the share sheet to show.
            val clip = if (streams.isEmpty() && texts.isEmpty()) {
                intent.clipData?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it) } }.orEmpty()
            } else {
                emptyList()
            }
            val title = runCatching { intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: intent.getStringExtra(Intent.EXTRA_TITLE) }.getOrNull()
            return of(texts.map { it.toString() } + clip.mapNotNull { it.text?.toString() }, streams + clip.mapNotNull { it.uri }, title)
        }

        /** Pure: without empty texts and repeats, and at most [MAX_PER_SHARE] things. */
        fun of(texts: List<String>, uris: List<Uri>, title: String?): SharedContent {
            val realTexts = texts.filter { it.isNotBlank() }.distinct()
            val realUris = uris.distinct()
            val keptTexts = realTexts.take(MAX_PER_SHARE)
            val keptUris = realUris.take(MAX_PER_SHARE - keptTexts.size)
            return SharedContent(
                keptTexts, keptUris, title?.trim()?.take(MAX_TITLE_LENGTH)?.ifEmpty { null },
                dropped = realTexts.size + realUris.size - keptTexts.size - keptUris.size,
            )
        }

        private const val MAX_TITLE_LENGTH = 200
    }
}
