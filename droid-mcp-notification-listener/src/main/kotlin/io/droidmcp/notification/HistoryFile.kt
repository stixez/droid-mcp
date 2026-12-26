package io.droidmcp.notification

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The notifications [NotificationHistory] keeps, in memory and as one JSON object per line in
 * [file]. New ones are appended; the file is written afresh once enough of its lines are stale.
 * Any app can post as much as it likes, so there's a limit in all and one per app.
 */
internal class HistoryFile(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxTotal: Int = 1_000,
    private val maxPerApp: Int = 200,
) {
    private var closed = false
    private var loaded = false
    private val entries = ArrayList<PastNotification>()

    /** Keys kept whose notification has left the phone since: the next one under them is a new arrival. */
    private val gone = HashSet<String>()

    /** Lines in [file], stale ones included. */
    private var lines = 0

    @Synchronized
    fun add(entry: PastNotification) {
        if (closed) return
        load()
        if (entry.postedAt < now() - NotificationHistory.KEEP_MILLIS) return
        // Apps post the same notification again for small changes, and a reconnected listener
        // reports the ones still showing. The same text after the first was gone is another one,
        // like a second missed call.
        val last = entries.lastOrNull { it.key == entry.key }
        val arrivedAgain = gone.remove(entry.key) && last?.postedAt != entry.postedAt
        if (last != null && !arrivedAgain && last.title == entry.title && last.text == entry.text) return
        entries += entry
        // The line break comes first, so a line cut short by a crash can't spoil the next one.
        file.appendText("\n" + entry.toJson())
        lines++
        trim()
        if (lines - entries.size >= REWRITE_AFTER) rewrite()
    }

    /** The notifications under the kept keys [isGone] picks have left the phone. */
    @Synchronized
    fun markGone(isGone: (String) -> Boolean) {
        if (closed) return
        load()
        entries.forEach { if (isGone(it.key)) gone += it.key }
    }

    @Synchronized
    fun list(): List<PastNotification> {
        if (closed) return emptyList()
        load()
        trim()
        return entries.sortedByDescending { it.postedAt }
    }

    @Synchronized
    fun deleteExpired() {
        if (closed) return
        load()
        trim()
        if (lines > entries.size) rewrite()
    }

    /** Deletes the file; whatever is added afterwards is dropped. */
    @Synchronized
    fun close() {
        closed = true
        entries.clear()
        gone.clear()
        delete(file)
    }

    private fun load() {
        if (loaded) return
        loaded = true
        if (!file.exists()) return
        runCatching {
            file.forEachLine { line ->
                if (line.isBlank()) return@forEachLine
                lines++
                parse(line)?.let(entries::add)
            }
        }
        trim()
    }

    private fun trim() {
        val oldest = now() - NotificationHistory.KEEP_MILLIS
        entries.removeAll { it.postedAt < oldest }
        entries.groupBy { it.packageName }.values.filter { it.size > maxPerApp }.forEach { ofApp ->
            val extra = ofApp.take(ofApp.size - maxPerApp).toSet()
            entries.removeAll { it in extra }
        }
        if (entries.size > maxTotal) entries.subList(0, entries.size - maxTotal).clear()
    }

    private fun rewrite() {
        val fresh = unfinished(file)
        fresh.writeText(entries.joinToString("\n") { it.toJson() })
        // Not renameTo: on Windows, where the tests run too, that doesn't replace a file.
        runCatching { Files.move(fresh.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            .onSuccess { lines = entries.size }
            .onFailure { fresh.delete() }
    }

    private fun PastNotification.toJson(): String = buildJsonObject {
        put("key", key)
        put("package", packageName)
        put("title", title)
        put("text", text)
        put("category", category)
        put("posted", postedAt)
    }.toString()

    private fun parse(line: String): PastNotification? = runCatching {
        val json = Json.parseToJsonElement(line).jsonObject
        PastNotification(
            key = json.text("key")!!,
            packageName = json.text("package")!!,
            title = json.text("title"),
            text = json.text("text"),
            category = json.text("category"),
            postedAt = (json["posted"] as JsonPrimitive).longOrNull!!,
        )
    }.getOrNull()

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    companion object {
        private const val REWRITE_AFTER = 50

        /** Deletes [file], and what a rewrite that was cut short left next to it. */
        fun delete(file: File) {
            file.delete()
            unfinished(file).delete()
        }

        private fun unfinished(file: File) = File(file.path + ".tmp")
    }
}
