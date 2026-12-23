package io.droidmcp.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import io.droidmcp.core.support.FileTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
 * files into a place clients can read. A file also has to come with access granted by the sender. One
 * without it is readable only through this app's own permissions, which the sender may not have, so an
 * app without access to contacts or photos could have them copied: [receive] asks the user about those.
 */
class ShareReceiver(private val context: Context, private val inbox: SharedInbox = SharedInbox(context)) {

    /**
     * Copies everything in [intent]. Cancelling stops the copy; what was already saved stays.
     *
     * @param confirm Asks the user whether to save the files with these names, which came without
     *   access from the sender; without it they are refused. The Contacts app shares this way with an
     *   app that may read contacts, and on Android 9 so do galleries with one that may read photos.
     */
    suspend fun receive(
        intent: Intent,
        confirm: suspend (names: List<String>) -> Boolean = { false },
        onProgress: (ShareProgress) -> Unit = {},
    ): ShareResult = withContext(Dispatchers.IO) {
        val content = SharedContent.of(intent)
        val sharedAt = System.currentTimeMillis()
        val saved = mutableListOf<SharedItem>()
        val failed = mutableListOf<ShareProblem>()
        fun keep(save: () -> SharedItem) {
            try {
                saved += save()
            } catch (e: ShareException) {
                failed += e.problem
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Whatever another app put in the intent must not bring this one down.
                failed += ShareProblem.Unreadable
            }
        }
        content.texts.forEach { text -> keep { inbox.addText(text, content.title, sharedAt) } }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(sharedAt))
        val access = content.uris.map { uri -> runCatching { accessTo(uri) }.getOrDefault(Access.Refused) }
        val unsure = content.uris.filterIndexed { i, _ -> access[i] == Access.Ask }
        val confirmed = unsure.isNotEmpty() && confirm(unsure.map { details(context.contentResolver, it).first ?: it.authority.orEmpty() })
        content.uris.forEachIndexed { index, uri ->
            ensureActive()
            keep {
                if (access[index] == Access.Refused) throw ShareException(ShareProblem.Unreadable)
                if (access[index] == Access.Ask && !confirmed) throw ShareException(ShareProblem.NotConfirmed)
                save(uri, intent.type, sharedAt, unnamed = "shared-$stamp-${index + 1}") { name, bytes, size ->
                    ensureActive()
                    onProgress(ShareProgress(index, content.uris.size, name, bytes, size))
                }
            }
        }
        repeat(content.dropped) { failed += ShareProblem.InboxFull }
        ShareResult(saved, failed)
    }

    private fun save(uri: Uri, intentType: String?, sharedAt: Long, unnamed: String, onBytes: (String?, Long, Long?) -> Unit): SharedItem {
        val resolver = context.contentResolver
        val (rawName, size) = details(resolver, uri)
        val type = runCatching { resolver.getType(uri) }.getOrNull() ?: intentType?.takeIf { '*' !in it }
            ?: rawName?.let(FileTypes::guess) ?: "application/octet-stream"
        val name = fileName(rawName, MimeTypeMap.getSingleton().getExtensionFromMimeType(type), unnamed)
        onBytes(name, 0, size)
        return inbox.addFile(name, type, sharedAt, size, { onBytes(name, it, size) }) { resolver.openInputStream(uri) }
    }

    private enum class Access { Granted, Ask, Refused }

    private fun accessTo(uri: Uri): Access {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return Access.Refused
        // Another profile's address carries its user number: 10@authority.
        val authority = uri.authority?.substringAfterLast('@') ?: return Access.Refused
        val provider = context.packageManager.resolveContentProvider(authority, 0)
        if (provider?.packageName == context.packageName) return Access.Refused
        // True only for a grant, which Android makes only if the sender may read the address itself; what
        // this app may read by its own permissions doesn't count.
        val granted = context.checkCallingOrSelfUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
        return when {
            granted -> Access.Granted
            // The media provider (Android 10+) always gets a grant, so without one the sender had no access.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && provider?.forceUriPermissions == true -> Access.Refused
            // Others get none when this app has access anyway, so it says nothing about the sender.
            else -> Access.Ask
        }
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

        /** Pure: a name safe to save under, with [extension] added when it has none; [unnamed] if nothing is left of it. */
        fun fileName(raw: String?, extension: String?, unnamed: String): String {
            val clean = raw.orEmpty().substringAfterLast('/').map { if (it.isISOControl() || it in "\\:*?\"<>|") '_' else it }.joinToString("").trim().trimStart('.')
            val base = clean.ifEmpty { unnamed }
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
            // Another app fills these in, with whatever types it likes: older Android doesn't check what a list holds.
            val streams = runCatching {
                if (several) IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty().filterIsInstance<Uri>()
                else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            }.getOrDefault(emptyList())
            // Several files can come with a list of texts or, from ShareCompat, with one.
            val texts = runCatching {
                val list = if (several) intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT).orEmpty().filterIsInstance<CharSequence>() else emptyList()
                list.ifEmpty { listOfNotNull(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)) }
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
