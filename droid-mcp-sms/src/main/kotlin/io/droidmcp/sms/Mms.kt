package io.droidmcp.sms

import android.content.ContentResolver
import android.net.Uri
import android.provider.Telephony
import java.io.InputStream

/** A text message of either kind, as `read_messages` returns it. */
internal data class StoredMessage(
    val id: Long,
    val type: String,
    val threadId: Long,
    val address: String?,
    val body: String?,
    val dateMillis: Long,
    val read: Boolean,
    val sent: Boolean,
    val subject: String? = null,
    val recipients: List<String>? = null,
    val attachments: List<Attachment> = emptyList(),
) {
    data class Attachment(val id: Long, val contentType: String, val name: String?)

    val box: String get() = if (sent) "sent" else "inbox"
}

/** A conversation: everyone in it besides this phone. */
internal data class MessageThread(val id: Long, val dateMillis: Long, val participants: List<String>)

/**
 * Reads the MMS half of the message store: picture messages and group conversations, which the
 * `Telephony.Sms` table never holds. Everything here needs `READ_SMS`.
 */
internal class MmsStore(private val resolver: ContentResolver) {

    /**
     * The newest MMS first, at most [limit]. [accept] sees each message before its parts are read;
     * at most [MAX_SCANNED] messages are looked at.
     */
    fun messages(
        selection: List<String>,
        limit: Int,
        accept: (StoredMessage) -> Boolean = { true },
    ): List<StoredMessage> {
        val where = (selection + IS_MESSAGE).joinToString(" AND ")
        val found = mutableListOf<StoredMessage>()
        resolver.query(
            Telephony.Mms.CONTENT_URI,
            arrayOf("_id", "thread_id", "date", "msg_box", "read", "sub", "sub_cs"),
            where, null, "date DESC",
        )?.use { c ->
            var scanned = 0
            while (found.size < limit && scanned++ < MAX_SCANNED && c.moveToNext()) {
                val id = c.getLong(0)
                val sent = c.getInt(3) != Telephony.Mms.MESSAGE_BOX_INBOX
                val addresses = addresses(id)
                val from = addresses.firstOrNull { it.first == ADDR_FROM }?.second?.takeIf { it != SELF }
                val to = addresses.filter { it.first == ADDR_TO || it.first == ADDR_CC }.map { it.second }.filter { it != SELF }
                val message = StoredMessage(
                    id = id,
                    type = TYPE_MMS,
                    threadId = c.getLong(1),
                    address = if (sent) to.firstOrNull() else from,
                    body = null,
                    // The MMS table counts seconds, the SMS table milliseconds.
                    dateMillis = c.getLong(2) * 1000,
                    read = c.getInt(4) == 1,
                    sent = sent,
                    subject = decodeHeaderText(c.getString(5), c.getInt(6))?.takeIf { it.isNotBlank() },
                    recipients = to,
                )
                if (accept(message)) found += withParts(message)
            }
        }
        return found
    }

    private fun addresses(messageId: Long): List<Pair<Int, String>> = buildList {
        resolver.query(Uri.parse("content://mms/$messageId/addr"), arrayOf("type", "address"), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(1)?.let { add(c.getInt(0) to it) }
        }
    }

    private fun withParts(message: StoredMessage): StoredMessage {
        val texts = mutableListOf<String>()
        val attachments = mutableListOf<StoredMessage.Attachment>()
        resolver.query(
            Uri.parse("content://mms/${message.id}/part"), arrayOf("_id", "ct", "name", "cl", "text", "_data"), null, null, "_id ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val type = c.getString(1)?.lowercase() ?: continue
                when (type) {
                    SMIL -> Unit // Only says how to lay the other parts out.
                    "text/plain" -> (c.getString(4) ?: if (c.getString(5) != null) partFile(id) else null)?.let(texts::add)
                    else -> attachments += StoredMessage.Attachment(id, type, c.getString(2) ?: c.getString(3))
                }
            }
        }
        return message.copy(body = texts.joinToString("\n").takeIf { texts.isNotEmpty() }, attachments = attachments)
    }

    private fun partFile(partId: Long): String? = runCatching {
        openPart(partId)?.use { readUpTo(it, MAX_TEXT_BYTES).toString(Charsets.UTF_8) }
    }.getOrNull()

    /** A text part, up to [MAX_TEXT_BYTES]: Android keeps plain text and HTML in the table and other types in a file. */
    fun partText(partId: Long): String? {
        val inTable = resolver.query(partUri(partId), arrayOf("text"), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        return inTable?.take(MAX_TEXT_BYTES) ?: partFile(partId)
    }

    fun openPart(partId: Long): InputStream? = resolver.openInputStream(partUri(partId))

    /** Content type and name of attachment [partId], or null when there's no such attachment. */
    fun part(partId: Long): Pair<String, String?>? =
        resolver.query(partUri(partId), arrayOf("ct", "name", "cl"), null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val type = c.getString(0)?.lowercase()?.takeIf { it != SMIL } ?: return@use null
            type to (c.getString(1) ?: c.getString(2))
        }

    /** Ids of the MMS with a text part matching the SQL `LIKE` [pattern]. */
    fun idsWithText(pattern: String): Set<Long> = buildSet {
        resolver.query(
            Uri.parse("content://mms/part"), arrayOf("mid"), "ct = 'text/plain' AND text LIKE ? ESCAPE '\\'", arrayOf(pattern), "_id DESC",
        )?.use { c ->
            while (size < MAX_SCANNED && c.moveToNext()) add(c.getLong(0))
        }
    }

    /** Conversations, the most recently used first; stops once [accept]ed [limit] of them. */
    fun threads(limit: Int, accept: (MessageThread) -> Boolean = { true }): List<MessageThread> {
        val canonical = canonicalAddresses()
        val found = mutableListOf<MessageThread>()
        resolver.query(
            Uri.parse("content://mms-sms/conversations?simple=true"), arrayOf("_id", "date", "recipient_ids"), "message_count > 0", null, "date DESC",
        )?.use { c ->
            while (found.size < limit && c.moveToNext()) {
                val participants = c.getString(2).orEmpty().split(' ').mapNotNull { it.toLongOrNull() }.mapNotNull(canonical::get)
                val thread = MessageThread(c.getLong(0), c.getLong(1), participants)
                if (accept(thread)) found += thread
            }
        }
        return found
    }

    /** The store's own id for every number it has exchanged messages with. */
    private fun canonicalAddresses(): Map<Long, String> = buildMap {
        resolver.query(Uri.parse("content://mms-sms/canonical-addresses"), arrayOf("_id", "address"), null, null, null)?.use { c ->
            while (c.moveToNext()) c.getString(1)?.let { put(c.getLong(0), it) }
        }
    }

    companion object {
        const val TYPE_SMS = "sms"
        const val TYPE_MMS = "mms"
        private const val SMIL = "application/smil"

        /** `m_type` of a sent and a received message; the others are delivery reports and notices. */
        private const val SEND_REQ = 128
        private const val RETRIEVE_CONF = 132
        const val IS_MESSAGE = "m_type IN ($SEND_REQ, $RETRIEVE_CONF)"

        private const val ADDR_FROM = 137
        private const val ADDR_TO = 151
        private const val ADDR_CC = 130

        /** What the store holds in place of this phone's own number. */
        private const val SELF = "insert-address-token"
        private const val MAX_SCANNED = 1_000
        const val MAX_TEXT_BYTES = 64 * 1024

        private fun partUri(partId: Long): Uri = Uri.parse("content://mms/part/$partId")

        /** The bytes of [input] up to [max]. */
        fun readUpTo(input: InputStream, max: Int): ByteArray {
            val buffer = ByteArray(max)
            var size = 0
            while (size < max) {
                val read = input.read(buffer, size, max - size)
                if (read < 0) break
                size += read
            }
            return buffer.copyOf(size)
        }

        /**
         * A subject as stored: Android keeps the raw bytes of its [charset] (106 is UTF-8) one per
         * character. A value with wider characters was stored decoded, and is left alone.
         */
        fun decodeHeaderText(stored: String?, charset: Int): String? = when {
            stored == null || charset != UTF_8_MIB || stored.any { it.code > 0xFF } -> stored
            else -> stored.toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
        }

        private const val UTF_8_MIB = 106
    }
}
