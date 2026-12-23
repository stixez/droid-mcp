package io.droidmcp.sms

import android.content.Context
import android.net.Uri
import android.provider.Telephony
import io.droidmcp.core.OutputSchema
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** SMS and MMS read together, newest first; the shared half of the reading tools. */
internal class MessageStore(context: Context) {

    private val resolver = context.contentResolver
    val mms = MmsStore(resolver)

    /**
     * The newest messages, at most [limit].
     *
     * @param box `inbox`, `sent` or `all`.
     * @param address Only from this sender (inbox) or to this recipient (sent); see [SmsUtils.addressMatches].
     * @param sinceMillis Only from this time on.
     * @param threadId Only in this conversation.
     */
    fun messages(box: String, limit: Int, address: String? = null, sinceMillis: Long? = null, threadId: Long? = null): List<StoredMessage> =
        newest(sms(box, limit, address, sinceMillis, threadId), mms(box, limit, address, sinceMillis, threadId), limit)

    private fun sms(box: String, limit: Int, address: String?, sinceMillis: Long?, threadId: Long?): List<StoredMessage> {
        val selection = mutableListOf(
            when (box) {
                "inbox" -> "type = ${Telephony.Sms.MESSAGE_TYPE_INBOX}"
                "sent" -> "type = ${Telephony.Sms.MESSAGE_TYPE_SENT}"
                else -> "type IN (${Telephony.Sms.MESSAGE_TYPE_INBOX}, ${Telephony.Sms.MESSAGE_TYPE_SENT})"
            },
        )
        val args = mutableListOf<String>()
        // Stored addresses vary in formatting and country prefix ("+1 555-0109" vs "5550109"),
        // which a plain substring LIKE can't reconcile, so addressMatches decides below. The LIKE
        // pre-filter only narrows the candidates (always a superset of the matches).
        address?.let(SmsUtils::addressPrefilter)?.let {
            selection += it.selection
            args += it.arg
        }
        sinceMillis?.let { selection += "date >= $it" }
        threadId?.let { selection += "thread_id = $it" }
        return querySms(selection.joinToString(" AND "), args, limit) { address == null || SmsUtils.addressMatches(it, address) }
    }

    fun searchSms(pattern: String, limit: Int): List<StoredMessage> =
        querySms("${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'", listOf(pattern), limit)

    private fun querySms(selection: String, args: List<String>, limit: Int, accept: (String?) -> Boolean = { true }): List<StoredMessage> {
        val found = mutableListOf<StoredMessage>()
        resolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf("_id", "thread_id", "address", "body", "date", "read", "type"),
            selection, args.toTypedArray(), "date DESC",
        )?.use { c ->
            while (found.size < limit && c.moveToNext()) {
                val rowAddress = c.getString(2)
                if (!accept(rowAddress)) continue
                found += StoredMessage(
                    id = c.getLong(0),
                    type = MmsStore.TYPE_SMS,
                    threadId = c.getLong(1),
                    address = rowAddress,
                    body = c.getString(3),
                    dateMillis = c.getLong(4),
                    read = c.getInt(5) == 1,
                    sent = c.getInt(6) != Telephony.Sms.MESSAGE_TYPE_INBOX,
                )
            }
        }
        return found
    }

    private fun mms(box: String, limit: Int, address: String?, sinceMillis: Long?, threadId: Long?): List<StoredMessage> {
        val selection = mutableListOf(
            when (box) {
                "inbox" -> "msg_box = ${Telephony.Mms.MESSAGE_BOX_INBOX}"
                "sent" -> "msg_box = ${Telephony.Mms.MESSAGE_BOX_SENT}"
                else -> "msg_box IN (${Telephony.Mms.MESSAGE_BOX_INBOX}, ${Telephony.Mms.MESSAGE_BOX_SENT})"
            },
        )
        sinceMillis?.let { selection += "date >= ${it / 1000}" }
        threadId?.let { selection += "thread_id = $it" }
        if (address == null) return mms.messages(selection, limit)
        // An MMS keeps its addresses in a table of their own, so look only in conversations this
        // address takes part in instead of asking about every message.
        val threads = mms.threads(MAX_THREADS) { t -> t.participants.any { SmsUtils.addressMatches(it, address) } }
        if (threads.isEmpty()) return emptyList()
        selection += "thread_id IN (${threads.joinToString(",") { it.id.toString() }})"
        return mms.messages(selection, limit) { m ->
            if (m.sent) m.recipients.orEmpty().any { SmsUtils.addressMatches(it, address) } else SmsUtils.addressMatches(m.address, address)
        }
    }

    fun searchMms(pattern: String, limit: Int): List<StoredMessage> {
        val ids = mms.idsWithText(pattern)
        return if (ids.isEmpty()) emptyList() else mms.messages(listOf("_id IN (${ids.joinToString(",")})"), limit)
    }

    /** Unread incoming messages by conversation. */
    fun unreadByThread(): Map<Long, Int> {
        val counts = HashMap<Long, Int>()
        fun count(uri: Uri, selection: String) {
            resolver.query(uri, arrayOf("thread_id"), selection, null, null)?.use { c ->
                while (c.moveToNext()) counts.merge(c.getLong(0), 1, Int::plus)
            }
        }
        count(Telephony.Sms.CONTENT_URI, "read = 0 AND type = ${Telephony.Sms.MESSAGE_TYPE_INBOX}")
        count(Telephony.Mms.CONTENT_URI, "read = 0 AND msg_box = ${Telephony.Mms.MESSAGE_BOX_INBOX} AND ${MmsStore.IS_MESSAGE}")
        return counts
    }

    companion object {
        private const val MAX_THREADS = 200

        /** Pure: the [limit] newest of two lists. */
        fun newest(a: List<StoredMessage>, b: List<StoredMessage>, limit: Int): List<StoredMessage> =
            (a + b).sortedByDescending { it.dateMillis }.take(limit)

        /** [message] as the reading tools return it; matches [messageFields]. */
        fun toMap(message: StoredMessage): Map<String, Any?> = buildMap {
            put("id", message.id)
            put("type", message.type)
            put("thread_id", message.threadId)
            put("box", message.box)
            put("address", message.address)
            put("body", message.body)
            put("date", formatDate(message.dateMillis))
            put("read", message.read)
            message.subject?.let { put("subject", it) }
            message.recipients?.let { put("recipients", it) }
            if (message.attachments.isNotEmpty()) {
                put("attachments", message.attachments.map { mapOf("attachment_id" to it.id, "content_type" to it.contentType, "name" to it.name) })
            }
        }

        fun formatDate(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))
    }
}

/** Output-schema fields matching [MessageStore.toMap]. */
internal fun OutputSchema.ObjectBuilder.messageFields() {
    integer("id", "Unique within its type")
    string("type", "sms, or mms for picture and group messages")
    integer("thread_id", "The conversation; see list_conversations")
    string("box", "inbox or sent")
    string("address", "The sender, or the (first) recipient of a sent message", nullable = true)
    string("body", nullable = true)
    string("date")
    boolean("read")
    string("subject", "MMS only", optional = true)
    arrayOf("recipients", OutputSchema.string(), "MMS only: everyone it went to; may include this phone's own number", optional = true)
    array("attachments", "MMS only: see get_message_attachment", optional = true) {
        integer("attachment_id")
        string("content_type")
        string("name", nullable = true)
    }
}
