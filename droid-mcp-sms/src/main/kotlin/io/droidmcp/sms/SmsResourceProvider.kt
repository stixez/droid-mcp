package io.droidmcp.sms

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import io.droidmcp.core.McpResource
import io.droidmcp.core.ResourceContents
import io.droidmcp.core.ResourceProvider

/**
 * The newest inbox messages as one JSON resource, [URI]: what `read_messages` returns for the
 * inbox (up to 20). Clients can subscribe to it; pair it with [SmsTools.observeInbox] to call
 * `DroidMcp.notifyResourceUpdated(URI)` when a message arrives. Hidden unless `read_messages` is
 * visible to the client; neither listed nor readable without `READ_SMS`.
 */
class SmsResourceProvider(private val context: Context) : ResourceProvider {

    override val requiredTools = setOf("read_messages")

    override suspend fun list(): List<McpResource> = if (!SmsTools.hasReadPermission(context)) emptyList() else listOf(
        McpResource(
            uri = URI,
            name = "sms-inbox",
            title = "Latest text messages",
            description = "The newest text messages in the inbox. Subscribe to hear when one arrives.",
            mimeType = "application/json",
        ),
    )

    override fun handles(uri: String) = uri == URI

    override suspend fun read(uri: String): List<ResourceContents>? {
        if (uri != URI || !SmsTools.hasReadPermission(context)) return null
        val result = ReadMessagesTool(context).execute(mapOf("box" to "inbox", "limit" to LIMIT))
        val data = result.data?.takeIf { result.isSuccess } ?: return null
        return listOf(ResourceContents.json(URI, data))
    }

    companion object {
        const val URI = "droidmcp://sms/inbox"
        private const val LIMIT = 20
    }
}

/** A registered SMS observer; [close] unregisters it. */
internal class SmsObserver(private val context: Context, onChange: () -> Unit) : AutoCloseable {
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = onChange()
    }

    init {
        context.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
        // MMS changes are announced only here.
        context.contentResolver.registerContentObserver(Telephony.MmsSms.CONTENT_URI, true, observer)
    }

    override fun close() = context.contentResolver.unregisterContentObserver(observer)
}
