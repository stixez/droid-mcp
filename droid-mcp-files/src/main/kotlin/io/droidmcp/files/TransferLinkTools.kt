package io.droidmcp.files

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import io.droidmcp.core.FileDownload
import io.droidmcp.core.FileUpload
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.UploadTarget
import io.droidmcp.core.canCallTool
import io.droidmcp.core.offerTransfer
import java.io.File
import java.io.OutputStream
import java.net.URLConnection
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Makes a temporary address from which the client's computer can download one file of any type and
 * size, inside the same [PathValidator] sandbox as `read_file`, which must be available to the
 * client too. The path is checked again on each download. See [offerTransfer] for who can use the
 * address and for how long.
 *
 * Output: `url`, `method` (`GET`), `file_name`, `size_bytes`, `expires_in_seconds`, `command`.
 */
class CreateDownloadLinkTool : McpTool {

    override val name = "create_download_link"
    override val description = "Get a temporary URL for copying a file of any type or size from the phone to the computer (PDFs, photos, videos, APKs). Fetch it with GET and the same Authorization header this MCP connection uses; `command` does that with curl if the environment variable DROID_MCP_TOKEN holds the token. For reading text, use read_file."
    override val parameters = listOf(
        ToolParameter("path", "Absolute path of the file on the phone", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true)
    override val outputSchema = OutputSchema.obj {
        string("url")
        string("method", "GET")
        string("file_name")
        integer("size_bytes")
        integer("expires_in_seconds")
        string("command", "curl command for a POSIX shell; expects the token in the DROID_MCP_TOKEN environment variable")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val path = params["path"]?.toString() ?: return ToolResult.error("path is required")
        if (!canCallTool("read_file")) return ToolResult.error("tool_not_allowed", "create_download_link needs read_file, which is off for this client")
        val file = File(path)
        problemReading(file)?.let { return ToolResult.error(it) }
        val size = file.length()
        val link = offerTransfer(
            FileDownload(
                fileName = file.name,
                size = size,
                mimeType = URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream",
                requiredTools = setOf("read_file"),
                auditArguments = mapOf("path" to path),
            ) {
                problemReading(file)?.let(::error)
                check(file.length() == size) { "The file changed; ask for a new link" }
                file.inputStream()
            },
        ) ?: return ToolResult.error(NO_CLIENT)
        return ToolResult.success(mapOf(
            "url" to link.url,
            "method" to "GET",
            "file_name" to file.name,
            "size_bytes" to size,
            "expires_in_seconds" to link.expiresInSeconds,
            "command" to "${curl(link.url)} -o './${shellSafe(file.name)}' '${link.url}'",
        ))
    }

    private fun problemReading(file: File): String? = PathValidator.validate(file.path) ?: when {
        file.isDirectory -> "Path is a directory: ${file.path}"
        !file.exists() -> "File not found: ${file.path}"
        !file.canRead() -> "Can't read ${file.path}. On Android 11+ other apps' documents need \"All files\" access."
        else -> null
    }
}

/**
 * Makes a temporary address to which the client's computer can upload one file of any type, with the
 * rules of `write_file` (which must be available to the client too): inside the sandbox, never under
 * `Android/`, and over an existing file only with `overwrite`. The bytes go to a temporary file next
 * to the target that is renamed once all of them have arrived, so a broken upload leaves nothing
 * behind and an existing file untouched.
 *
 * Output: `url`, `method` (`PUT`), `path`, `max_bytes`, `expires_in_seconds`, `command`.
 */
class CreateUploadLinkTool(private val context: Context? = null) : McpTool {

    override val name = "create_upload_link"
    override val description = "Get a temporary URL for copying a file of any type or size from the computer to the phone. Send the file as the body of a PUT with the same Authorization header this MCP connection uses; `command` does that with curl if the environment variable DROID_MCP_TOKEN holds the token. Works for one file. For writing text, use write_file."
    override val parameters = listOf(
        ToolParameter("path", "Absolute path to save the file under on the phone, including its name, e.g. /sdcard/Download/report.pdf", ParameterType.STRING, required = true),
        ToolParameter("overwrite", "Replace the file if it exists. Default false.", ParameterType.BOOLEAN),
        ToolParameter("create_dirs", "Create missing parent directories. Default false.", ParameterType.BOOLEAN),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        string("url")
        string("method", "PUT")
        string("path")
        integer("max_bytes")
        integer("expires_in_seconds")
        string("command", "curl command for a POSIX shell; expects the token in the DROID_MCP_TOKEN environment variable. Replace LOCAL_FILE.")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val path = params["path"]?.toString() ?: return ToolResult.error("path is required")
        val overwrite = params["overwrite"] as? Boolean ?: false
        val createDirs = params["create_dirs"] as? Boolean ?: false
        if (!canCallTool("write_file")) return ToolResult.error("tool_not_allowed", "create_upload_link needs write_file, which is off for this client")
        val file = File(path)
        problemWriting(file, overwrite, createDirs)?.let { return ToolResult.error(it) }
        val maxBytes = (freeSpace(file) - KEEP_FREE_BYTES).coerceAtLeast(0)
        if (maxBytes == 0L) return ToolResult.error("The phone's storage is full")
        val link = offerTransfer(
            FileUpload(
                maxBytes = maxBytes,
                requiredTools = setOf("write_file"),
                auditArguments = mapOf("path" to path, "overwrite" to overwrite),
            ) { size ->
                problemWriting(file, overwrite, createDirs)?.let(::error)
                check(size <= freeSpace(file) - KEEP_FREE_BYTES) { "Not enough free space on the phone" }
                FileUploadTarget(file, overwrite) { saved ->
                    // Up to Android 10 a file written directly shows up in galleries only once scanned.
                    if (context != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        MediaScannerConnection.scanFile(context, arrayOf(saved.path), null, null)
                    }
                }
            },
        ) ?: return ToolResult.error(NO_CLIENT)
        return ToolResult.success(mapOf(
            "url" to link.url,
            "method" to "PUT",
            "path" to file.absolutePath,
            "max_bytes" to maxBytes,
            "expires_in_seconds" to link.expiresInSeconds,
            "command" to "${curl(link.url)} -T 'LOCAL_FILE' '${link.url}'",
        ))
    }

    private fun problemWriting(file: File, overwrite: Boolean, createDirs: Boolean): String? {
        PathValidator.validate(file.path)?.let { return it }
        val parent = file.parentFile
        return when {
            PathValidator.isInAndroidDir(file.path) -> "Refusing to write under Android/, which holds other apps' data: ${file.path}"
            file.isDirectory -> "Path is a directory: ${file.path}. Include the file's name."
            file.exists() && !overwrite -> "File already exists: ${file.path} — set overwrite to replace it"
            parent == null -> "Path has no parent directory: ${file.path}"
            !parent.isDirectory && !createDirs -> "Parent directory does not exist: ${parent.path} — set create_dirs to create it"
            else -> null
        }
    }

    /** Free bytes where [file] will be, asked of its nearest existing parent. */
    private fun freeSpace(file: File): Long = generateSequence(file.parentFile) { it.parentFile }.firstOrNull { it.isDirectory }?.usableSpace ?: 0
}

/** Collects an upload in a temporary file next to [file] and moves it into place on [commit]. */
internal class FileUploadTarget(
    private val file: File,
    private val overwrite: Boolean,
    private val onSaved: (File) -> Unit = {},
) : UploadTarget {
    private val target: File
    private val temp: File
    private val out: OutputStream

    init {
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs() || parent.isDirectory) { "Could not create directory: ${parent.path}" }
        // Through a link: replace what it points at (validated to be in the sandbox), not the link.
        target = file.canonicalFile
        deleteLeftovers(target.parentFile)
        // The name keeps its extension: folders such as Pictures/ refuse files of other types.
        temp = File(target.parentFile, ".droid-mcp-${UUID.randomUUID()}-${target.name.takeLast(MAX_TEMP_NAME_TAIL)}")
        out = try {
            temp.outputStream()
        } catch (e: Exception) {
            throw IllegalStateException("Can't write to ${parent.path} — ${e.message}. On Android 11+ most folders outside Download/ and Documents/ are read-only.")
        }
    }

    /** Temporary files of uploads that Android ended together with the app. A live one is written to all the time. */
    private fun deleteLeftovers(folder: File?) {
        val old = System.currentTimeMillis() - LEFTOVER_AGE_MS
        folder?.listFiles { f -> LEFTOVER.containsMatchIn(f.name) && f.isFile && f.lastModified() in 1..old }?.forEach { it.delete() }
    }

    override fun write(buffer: ByteArray, length: Int) = out.write(buffer, 0, length)

    override fun commit(): Map<String, Any?> {
        out.close()
        // The folder may have been swapped for a link since the upload started.
        PathValidator.validate(file.path)?.let(::error)
        check(file.canonicalFile == target) { "The destination changed during the upload" }
        val existed = target.exists()
        try {
            if (overwrite) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } else {
                Files.move(temp.toPath(), target.toPath())
            }
        } catch (_: FileAlreadyExistsException) {
            error("File already exists: ${file.path} — set overwrite to replace it")
        } catch (e: Exception) {
            error("Failed to save ${file.path} — ${e.message}. On Android 11+ other apps' files are read-only.")
        }
        runCatching { onSaved(target) }
        return mapOf("path" to file.absolutePath, "size_bytes" to target.length(), "created" to !existed)
    }

    override fun abort() {
        runCatching { out.close() }
        temp.delete()
    }
}

private const val LEFTOVER_AGE_MS = 60 * 60 * 1000L

/** The temporary names made here and in `write_file`. */
private val LEFTOVER = Regex("^\\.droid-mcp-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}-")

private const val NO_CLIENT = "File links work only for clients connected over HTTP"

/** Left free on the phone, which misbehaves with its storage full. */
private const val KEEP_FREE_BYTES = 200L * 1024 * 1024

/**
 * The start of a curl command for [url]. Without `DROID_MCP_TOKEN` the shell stops with the message
 * here instead of sending an empty token; over HTTPS curl trusts the certificate saved by the
 * app's setup command.
 */
private fun curl(url: String): String = buildString {
    append("curl -f -H \"Authorization: Bearer \${DROID_MCP_TOKEN:?set it to the token this MCP connection uses}\"")
    if (url.startsWith("https:")) append(" --cacert \"\$HOME/droid-mcp.pem\"")
}

/** [name] with everything a shell could act on replaced: file names on the phone can come from anyone. */
internal fun shellSafe(name: String): String = name.map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }.joinToString("")
