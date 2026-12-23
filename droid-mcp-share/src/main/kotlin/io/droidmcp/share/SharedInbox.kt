package io.droidmcp.share

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Properties
import java.util.UUID

/**
 * One thing the user shared to the app.
 *
 * @property name The file's name, or what the sharing app called the text (a page's title); null if it didn't say.
 * @property preview The start of a text; null for a file.
 * @property sharedAt When, in epoch milliseconds.
 */
data class SharedItem(
    val id: String,
    val kind: Kind,
    val name: String?,
    val mimeType: String,
    val sizeBytes: Long,
    val sharedAt: Long,
    val preview: String?,
) {
    enum class Kind { Text, File }
}

/** Why something shared wasn't kept. [NotConfirmed]: the user was asked about it and didn't agree. */
enum class ShareProblem { NoSpace, Unreadable, InboxFull, NotConfirmed }

/** Thrown while saving a shared item; nothing of it stays behind. */
internal class ShareException(val problem: ShareProblem, cause: Throwable? = null) : Exception(problem.name, cause)

/**
 * What the user shared to the app from other apps, waiting for a client to fetch it. Android lets the
 * receiving app read a shared file only briefly, so [ShareReceiver] copies it here, into the app's
 * private storage, where it stays until it's deleted or [KEEP_DAYS] old. Old items go whenever the
 * inbox is used; call [deleteExpired] about once a day so they go without that too. All instances of one app see
 * the same items. Calls touch the disk, so keep them off the main thread.
 *
 * Exclude `files/droid-mcp-shared` from your app's backup.
 */
class SharedInbox internal constructor(
    private val folder: File,
    private val now: () -> Long,
    private val freeSpace: (File) -> Long,
) {
    constructor(context: Context) : this(File(context.filesDir, FOLDER), System::currentTimeMillis, { it.usableSpace })

    /** Everything kept, newest first; things shared together stay in the order they came. */
    fun list(): List<SharedItem> {
        val kept = synchronized(LOCK) {
            deleteOld()
            entries()
        }
        return kept
            .sortedWith(compareByDescending<Pair<SharedItem, Long>> { it.first.sharedAt }.thenBy { it.second })
            .map { it.first }
    }

    /** Deletes what is past its time. */
    fun deleteExpired() = synchronized(LOCK) { deleteOld() }

    /** The item with this [id], or null. */
    fun find(id: String): SharedItem? = list().firstOrNull { it.id == id }

    /** The saved copy of [item]: the file itself, or the text in UTF-8. */
    fun content(item: SharedItem): File = File(File(folder, item.id), CONTENT)

    /** Deletes the items with these [ids] and returns how many there were. */
    fun delete(ids: Collection<String>): Int = synchronized(LOCK) {
        val deleted = entries().map { it.first.id }.filter { it in ids }.count { remove(File(folder, it)) }
        if (deleted > 0) changed()
        deleted
    }

    /** Deletes everything. */
    fun clear(): Int = delete(list().map { it.id })

    /** Keeps [text]; [sharedAt] is the same for everything shared in one go. */
    internal fun addText(text: String, title: String?, sharedAt: Long): SharedItem {
        val bytes = text.toByteArray()
        return add(SharedItem.Kind.Text, title, "text/plain", sharedAt, bytes.size.toLong(), text.take(PREVIEW_LENGTH), {}) { bytes.inputStream() }
    }

    /**
     * Copies a file here. [expectedSize] is what its app says, if anything: too big a file is then
     * refused before copying. [onBytes] is called with the bytes so far, and may throw to stop.
     */
    internal fun addFile(
        name: String?,
        mimeType: String,
        sharedAt: Long,
        expectedSize: Long? = null,
        onBytes: (Long) -> Unit = {},
        open: () -> InputStream?,
    ): SharedItem = add(SharedItem.Kind.File, name, mimeType, sharedAt, expectedSize, null, onBytes, open)

    private fun add(
        kind: SharedItem.Kind,
        name: String?,
        mimeType: String,
        sharedAt: Long,
        expectedSize: Long?,
        preview: String?,
        onBytes: (Long) -> Unit,
        open: () -> InputStream?,
    ): SharedItem {
        val order = synchronized(LOCK) {
            deleteOld()
            if (entries().size >= MAX_ITEMS) throw ShareException(ShareProblem.InboxFull)
            nextOrder++
        }
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw ShareException(ShareProblem.NoSpace)
        val allowed = freeSpace(folder) - KEEP_FREE_BYTES
        if ((expectedSize ?: 0) > allowed) throw ShareException(ShareProblem.NoSpace)
        val id = UUID.randomUUID().toString().take(ID_LENGTH)
        // Under a temporary name until complete, so a half-copied file is never offered.
        val temp = File(folder, TEMP_PREFIX + id)
        try {
            if (!temp.mkdir()) throw ShareException(ShareProblem.NoSpace)
            val size = copy(open, File(temp, CONTENT), allowed, onBytes)
            val item = SharedItem(id, kind, name, mimeType, size, sharedAt, preview)
            File(temp, INFO).outputStream().use { item.toProperties(order).store(it, null) }
            if (!temp.renameTo(File(folder, id))) throw ShareException(ShareProblem.NoSpace)
            changed()
            return item
        } catch (e: Throwable) {
            temp.deleteRecursively()
            // Everything read from the other app is caught in copy(), so this is the phone's storage.
            throw if (e is IOException) ShareException(ShareProblem.NoSpace, e) else e
        }
    }

    private fun copy(open: () -> InputStream?, to: File, allowed: Long, onBytes: (Long) -> Unit): Long {
        // A provider can fail in any way it likes, also while it's read.
        val input = try {
            open()
        } catch (e: Exception) {
            throw ShareException(ShareProblem.Unreadable, e)
        } ?: throw ShareException(ShareProblem.Unreadable)
        var total = 0L
        try {
            to.outputStream().use { out ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = try {
                        input.read(buffer)
                    } catch (e: Exception) {
                        throw ShareException(ShareProblem.Unreadable, e)
                    }
                    if (n < 0) break
                    total += n
                    if (total > allowed) throw ShareException(ShareProblem.NoSpace)
                    out.write(buffer, 0, n)
                    onBytes(total)
                }
            }
        } finally {
            runCatching { input.close() }
        }
        return total
    }

    /** Complete items with their order. A folder without readable details is skipped. */
    private fun entries(): List<Pair<SharedItem, Long>> =
        folder.listFiles { f -> f.isDirectory && !f.name.startsWith(TEMP_PREFIX) }.orEmpty().mapNotNull { dir ->
            runCatching {
                val p = Properties().apply { File(dir, INFO).inputStream().use(::load) }
                SharedItem(
                    id = dir.name,
                    kind = SharedItem.Kind.valueOf(p.getProperty("kind")),
                    name = p.getProperty("name"),
                    mimeType = p.getProperty("mimeType"),
                    sizeBytes = p.getProperty("sizeBytes").toLong(),
                    sharedAt = p.getProperty("sharedAt").toLong(),
                    preview = p.getProperty("preview"),
                ) to p.getProperty("order").toLong()
            }.getOrNull()
        }

    private fun SharedItem.toProperties(order: Long) = Properties().also { p ->
        p["kind"] = kind.name
        name?.let { p["name"] = it }
        p["mimeType"] = mimeType
        p["sizeBytes"] = sizeBytes.toString()
        p["sharedAt"] = sharedAt.toString()
        preview?.let { p["preview"] = it }
        p["order"] = order.toString()
    }

    /** Items past their time, and copies Android ended together with the app. */
    private fun deleteOld() {
        val oldest = now() - KEEP_DAYS * DAY_MS
        val expired = entries().filter { it.first.sharedAt < oldest }.count { remove(File(folder, it.first.id)) }
        folder.listFiles { f -> f.name.startsWith(TEMP_PREFIX) && f.lastModified() in 1 until now() - DAY_MS }?.forEach { it.deleteRecursively() }
        if (expired > 0) changed()
    }

    /** Renamed first: a deletion Android cuts short leaves no item with its file missing. */
    private fun remove(item: File): Boolean {
        val gone = File(folder, TEMP_PREFIX + item.name)
        return if (item.renameTo(gone)) gone.deleteRecursively() else item.deleteRecursively()
    }

    companion object {
        /** How long an item stays. */
        const val KEEP_DAYS = 7

        /** The most items kept at once. */
        const val MAX_ITEMS = 500

        private const val FOLDER = "droid-mcp-shared"
        private const val CONTENT = "content"
        private const val INFO = "info.properties"
        private const val TEMP_PREFIX = ".tmp-"
        private const val ID_LENGTH = 8
        private const val PREVIEW_LENGTH = 200
        private const val BUFFER_BYTES = 64 * 1024
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        /** Left free on the phone, which misbehaves with its storage full. */
        internal const val KEEP_FREE_BYTES = 200L * 1024 * 1024

        private val LOCK = Any()

        /** Orders things shared in the same millisecond; a restart in between changes [SharedItem.sharedAt] anyway. */
        private var nextOrder = 0L

        private val _changes = MutableStateFlow(0)

        /** A number that changes whenever something is added or deleted. Read [list] for the new state. */
        val changes: StateFlow<Int> = _changes.asStateFlow()

        private fun changed() {
            synchronized(LOCK) { _changes.value++ }
        }
    }
}
