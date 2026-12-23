package io.droidmcp.core

import kotlinx.coroutines.currentCoroutineContext
import java.io.InputStream
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A file a tool lets its client fetch or send outside MCP; see [offerTransfer]. */
sealed interface FileTransfer {
    /** Tools besides the calling one that must be available to the client, now and when the link is used. */
    val requiredTools: Set<String>

    /** What the audit log shows as the arguments, e.g. the path. */
    val auditArguments: Map<String, Any>
}

/**
 * A file the client can download.
 *
 * @property fileName Name suggested to the client.
 * @property size Exact size in bytes. Exactly this much is sent; a file that turns out shorter breaks the download off.
 * @property open Opens the file each time the link is used. Runs on `Dispatchers.IO`; check access again here,
 *   since the link can be used minutes later. An exception answers 410.
 */
class FileDownload(
    val fileName: String,
    val size: Long,
    val mimeType: String,
    override val requiredTools: Set<String> = emptySet(),
    override val auditArguments: Map<String, Any> = emptyMap(),
    val open: () -> InputStream,
) : FileTransfer

/**
 * A file the client can upload.
 *
 * @property maxBytes Largest accepted file; a bigger one gets 413 before anything is written.
 * @property open Starts one upload. Runs on `Dispatchers.IO`; check access again here. An exception answers 409
 *   with its message.
 */
class FileUpload(
    val maxBytes: Long,
    override val requiredTools: Set<String> = emptySet(),
    override val auditArguments: Map<String, Any> = emptyMap(),
    val open: (size: Long) -> UploadTarget,
) : FileTransfer

/** Where one upload goes. Exactly one of [commit] and [abort] ends it. All calls run on `Dispatchers.IO`. */
interface UploadTarget {
    fun write(buffer: ByteArray, length: Int)

    /** Every byte arrived: put the file in place and return what to tell the client. */
    fun commit(): Map<String, Any?>

    /** The upload broke off or was refused: leave nothing behind. */
    fun abort()
}

/**
 * An address a client can use for one [FileTransfer], with the same `Authorization` header as for MCP.
 *
 * @property url `http(s)://…/files/<id>` at the address the client already uses.
 * @property expiresInSeconds How long it can be started; a transfer in progress then still finishes.
 */
class TransferLink(val url: String, val expiresInSeconds: Long)

/**
 * Offer [transfer] to the client whose call is running, at a temporary address on the MCP server.
 * MCP carries files only inside JSON, as base64, which limits their size and puts them through the
 * model; this lets the client's computer fetch or send the bytes directly.
 *
 * The address works only with the token of the client it was made for, only while that client may
 * use the calling tool and [FileTransfer.requiredTools], and only for [TransferLink.expiresInSeconds].
 * An upload address works for one successful upload.
 *
 * Returns null when there is no HTTP client to give it to (in-process calls).
 */
suspend fun offerTransfer(transfer: FileTransfer): TransferLink? =
    currentCoroutineContext()[TransferOffers]?.offer?.invoke(transfer)

/**
 * Whether the client whose call is running could also call the tool [name] now: it is registered,
 * switched on and allowed for that client. Use it before returning data another tool guards. True
 * outside a [ToolRegistry] call.
 */
suspend fun canCallTool(name: String): Boolean =
    currentCoroutineContext()[ToolAccess]?.allows?.invoke(name) ?: true

/** Installed by the HTTP transport around a tool call so [offerTransfer] can make an address. */
internal class TransferOffers(val offer: (FileTransfer) -> TransferLink) : AbstractCoroutineContextElement(TransferOffers) {
    companion object Key : CoroutineContext.Key<TransferOffers>
}

/** Installed by [ToolRegistry] around a tool; see [canCallTool]. */
internal class ToolAccess(val allows: (String) -> Boolean) : AbstractCoroutineContextElement(ToolAccess) {
    companion object Key : CoroutineContext.Key<ToolAccess>
}
