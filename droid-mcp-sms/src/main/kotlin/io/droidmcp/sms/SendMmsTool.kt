package io.droidmcp.sms

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Environment
import android.telephony.SmsManager
import io.droidmcp.core.*
import io.droidmcp.core.support.PictureSupport
import io.droidmcp.core.support.FileTypes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sends an MMS: a picture, video, sound or contact card, and/or text to several people as one group
 * conversation, through `SmsManager.sendMultimediaMessage`. Requires `SEND_SMS`, and mobile data
 * from a carrier with MMS. Pictures are re-encoded to fit the carrier's size limit, which also drops
 * where they were taken; other files must fit as they are. The attachment must be on shared storage.
 *
 * Waits up to 50 s for the result, reporting progress: many clients give up on a call after 60 s, and
 * would then miss that it mustn't be repeated. Like `send_message`, a timeout is not an error (`sent: false`,
 * `status: "timeout"`): the message may still go out, and an error would invite a second one.
 */
class SendMmsTool(private val context: Context) : McpTool {

    override val name = "send_mms"
    override val description = "Send a picture, video, sound or contact card by MMS, or a message to several people as one group conversation, where everyone sees the others' numbers and replies. For plain text to one person use send_message. On status \"timeout\" the message may still arrive, so don't resend it automatically."
    override val parameters = listOf(
        ToolParameter("to", "Recipient phone numbers. More than one makes a group; to answer in an existing group, pass all its participants from list_conversations.", ParameterType.ARRAY, required = true, itemsType = ParameterType.STRING),
        ToolParameter("body", "Message text", ParameterType.STRING),
        ToolParameter("attachment_path", "Absolute path of the picture, video, sound or .vcf file on the phone. Needs read_file to be allowed too.", ParameterType.STRING),
        ToolParameter("subject", "Subject line, at most 40 characters with most carriers; most messages don't need one", ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("sent", "Whether the carrier accepted the message")
        arrayOf("to", OutputSchema.string())
        integer("size_bytes")
        string("status", "sent or timeout")
        string("error", "Present when status is timeout", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        // Whoever may not text, or read files, can't do it this way either.
        if (!canCallTool("send_message")) return ToolResult.error("tool_not_allowed", "send_mms needs send_message, which is off for this client")
        val to = when (val raw = params["to"]) {
            is List<*> -> raw.map { it?.toString().orEmpty().trim() }
            is String -> listOf(raw.trim())
            else -> return ToolResult.error("to is required")
        }.distinctBy(MmsPdu::dialable)
        if (to.isEmpty()) return ToolResult.error("to is required")
        to.firstOrNull { !SmsUtils.isValidPhoneNumber(it) }?.let { return ToolResult.error("Invalid phone number format: $it") }
        val body = params["body"]?.toString()?.takeIf { it.isNotEmpty() }
        val path = params["attachment_path"]?.toString()?.takeIf { it.isNotBlank() }
        if (path != null && !canCallTool("read_file")) return ToolResult.error("tool_not_allowed", "attachment_path needs read_file, which is off for this client")
        if (body == null && path == null) return ToolResult.error("body or attachment_path is required")

        val smsManager = try {
            SmsUtils.smsManager(context)
        } catch (e: Exception) {
            return ToolResult.error("Failed to send MMS: ${e.message}")
        } ?: return ToolResult.error("Failed to send MMS: SmsManager unavailable")
        val config = runCatching { smsManager.carrierConfigValues }.getOrNull()
        if (config?.getBoolean(SmsManager.MMS_CONFIG_MMS_ENABLED, true) == false) return ToolResult.error("This carrier doesn't support MMS")
        if (to.size > 1 && config?.getBoolean(SmsManager.MMS_CONFIG_GROUP_MMS_ENABLED, true) == false) {
            return ToolResult.error("This carrier doesn't support group messages; send to one person at a time")
        }
        val maxRecipients = config?.getInt(SmsManager.MMS_CONFIG_RECIPIENT_LIMIT, MAX_RECIPIENTS)?.takeIf { it in 1..MAX_RECIPIENTS } ?: MAX_RECIPIENTS
        if (to.size > maxRecipients) return ToolResult.error("At most $maxRecipients recipients")
        val maxSize = config?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, DEFAULT_MAX_SIZE)?.takeIf { it > OVERHEAD } ?: DEFAULT_MAX_SIZE

        val text = body?.toByteArray(Charsets.UTF_8)
        val subject = params["subject"]?.toString()?.takeIf { it.isNotBlank() }
        val maxSubject = config?.getInt(SmsManager.MMS_CONFIG_SUBJECT_MAX_LENGTH, MAX_SUBJECT)?.takeIf { it > 0 } ?: MAX_SUBJECT
        if (subject != null && subject.length > maxSubject) return ToolResult.error("The subject can have at most $maxSubject characters; put the rest in body")
        val room = maxSize - OVERHEAD - (text?.size ?: 0) - (subject?.toByteArray(Charsets.UTF_8)?.size ?: 0)
        if (room <= 0) return ToolResult.error("The text is too long for one MMS")
        val parts = buildList {
            if (path != null) add(attachment(path, room).getOrElse { return ToolResult.error(it.message ?: "Can't attach $path") })
            if (text != null) add(MmsPdu.Part("text/plain", "text.txt", text))
        }
        val pdu = MmsPdu.sendRequest(
            to = to,
            subject = subject,
            parts = parts,
            transactionId = "T" + UUID.randomUUID().toString().take(12),
            dateSeconds = System.currentTimeMillis() / 1000,
        )
        return send(smsManager, pdu, to)
    }

    /** The file at [path] as a part of at most [maxBytes]. */
    private fun attachment(path: String, maxBytes: Int): Result<MmsPdu.Part> = runCatching {
        val file = File(path).canonicalFile
        val root = Environment.getExternalStorageDirectory().canonicalFile
        require(file.startsWith(root)) { "Access denied: path is outside allowed storage directories" }
        require(file.isFile && file.canRead()) { "File not found or not readable: $path" }
        val type = SmsUtils.attachmentType(file.name, FileTypes.guess(file.name))
            ?: error("Only pictures, videos, sound and contact cards (.vcf) can be sent by MMS")
        val fits = file.length() <= maxBytes
        if (type.startsWith("image/") && !(type == "image/gif" && fits)) {
            val bitmap = PictureSupport.decode(MAX_PICTURE_SIDE) { file.inputStream() } ?: error("Couldn't read the picture: $path")
            val jpeg = Pictures.jpegWithin(bitmap, maxBytes) ?: error("The picture doesn't fit in an MMS")
            return@runCatching MmsPdu.Part("image/jpeg", MmsPdu.safeName(file.nameWithoutExtension) + ".jpg", jpeg)
        }
        require(fits) { "The file is ${file.length() / 1024} KB and this carrier takes at most ${maxBytes / 1024} KB in one MMS" }
        MmsPdu.Part(type, MmsPdu.safeName(file.name), file.readBytes())
    }

    private suspend fun send(smsManager: SmsManager, pdu: ByteArray, to: List<String>): ToolResult {
        val (file, uri) = MmsPduProvider.save(context, pdu)
        val action = "$ACTION_MMS_SENT.${UUID.randomUUID()}"
        val reported = CompletableDeferred<Pair<Int, Int?>>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                reported.complete(resultCode to MmsPdu.responseStatus(intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA)))
            }
        }
        registerSentReceiver(receiver, IntentFilter(action))
        try {
            // Mutable, since Android adds the carrier's reply to it; explicit, so only we receive it.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val sentIntent = PendingIntent.getBroadcast(
                context, requestCodes.getAndIncrement(), Intent(action).setPackage(context.packageName), mutable or PendingIntent.FLAG_ONE_SHOT,
            )
            try {
                smsManager.sendMultimediaMessage(context, uri, null, null, sentIntent)
            } catch (e: Exception) {
                file.delete()
                return ToolResult.error("Failed to send MMS: ${e.message}")
            }
            val result = awaitReporting(reported)
            // On a timeout the service may still need the file; the next send clears it away.
            if (result != null) file.delete()
            val (code, status) = result ?: return ToolResult.success(mapOf(
                "sent" to false,
                "to" to to,
                "size_bytes" to pdu.size,
                "status" to "timeout",
                "error" to "No answer from the carrier within ${SEND_TIMEOUT_MS / 1000}s; the message may or may not have been sent",
            ))
            if (code != Activity.RESULT_OK) return ToolResult.error("MMS send failed: ${describeError(code)}")
            if (status != null && status != MMS_STATUS_OK) return ToolResult.error("The carrier refused the MMS (status $status)")
            return ToolResult.success(mapOf("sent" to true, "to" to to, "size_bytes" to pdu.size, "status" to "sent"))
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    /** The carrier's answer, or null after [SEND_TIMEOUT_MS]; tells the client every few seconds that it's still waiting. */
    private suspend fun <T : Any> awaitReporting(answer: CompletableDeferred<T>): T? {
        var waited = 0L
        while (waited < SEND_TIMEOUT_MS) {
            withTimeoutOrNull(PROGRESS_MS) { answer.await() }?.let { return it }
            waited += PROGRESS_MS
            reportProgress(waited / 1000.0, SEND_TIMEOUT_MS / 1000.0, "Waiting for the carrier")
        }
        return null
    }

    /** Registers [receiver] non-exported: the broadcast comes from our own PendingIntent. */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerSentReceiver(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }

    private fun describeError(code: Int): String = when (code) {
        SmsManager.MMS_ERROR_INVALID_APN -> "the phone has no MMS settings (APN) for this carrier"
        SmsManager.MMS_ERROR_UNABLE_CONNECT_MMS -> "couldn't connect to the carrier's MMS server"
        SmsManager.MMS_ERROR_HTTP_FAILURE -> "the carrier's MMS server returned an error"
        SmsManager.MMS_ERROR_IO_ERROR -> "the message couldn't be read or written"
        SmsManager.MMS_ERROR_RETRY -> "a temporary failure; try again later"
        SmsManager.MMS_ERROR_CONFIGURATION_ERROR -> "the carrier's MMS settings are wrong"
        SmsManager.MMS_ERROR_NO_DATA_NETWORK -> "no mobile data; MMS needs it even on Wi-Fi"
        else -> "error code $code"
    }

    private companion object {
        const val ACTION_MMS_SENT = "io.droidmcp.sms.MMS_SENT"
        const val SEND_TIMEOUT_MS = 50_000L
        const val PROGRESS_MS = 5_000L

        /** `X-Mms-Response-Status: Ok`. */
        const val MMS_STATUS_OK = 128

        /** Android's own default when the carrier says nothing. */
        const val DEFAULT_MAX_SIZE = 300 * 1024

        /** Room for headers, recipients and the slide layout. */
        const val OVERHEAD = 6 * 1024
        private const val MAX_SUBJECT = 40
        const val MAX_RECIPIENTS = 20
        const val MAX_PICTURE_SIDE = 1600
        val requestCodes = AtomicInteger(0x5AD0_0000)
    }
}
