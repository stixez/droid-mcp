package io.droidmcp.files

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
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
import io.droidmcp.core.support.CurlCommands
import io.droidmcp.core.support.FileTypes
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Makes a temporary address from which the client's computer can download a file of any type and
 * size, or a folder or several files as one zip, inside the same [PathValidator] sandbox as
 * `read_file`, which must be available to the client too. Every path is checked again on each
 * download. See [offerTransfer] for who can use the address and for how long.
 *
 * A zip leaves out links, hidden files and what other apps keep under `Android/`, and counts files and
 * folders it can't read in `skipped`.
 *
 * Output: `url`, `method` (`GET`), `file_name`, `size_bytes`, `expires_in_seconds`, `command`, and
 * for a zip `file_count`, `skipped` and sometimes `note`.
 */
class CreateDownloadLinkTool : McpTool {

    override val name = "create_download_link"
    override val description = "Get a temporary URL for copying a file of any type or size from the phone to the computer (PDFs, photos, videos, APKs), or a folder or several files as one zip. Fetch it with GET and the same Authorization header this MCP connection uses; `command` does that with curl if the environment variable DROID_MCP_TOKEN holds the token. For reading text, use read_file."
    override val parameters = listOf(
        ToolParameter("path", "Absolute path of the file or folder on the phone", ParameterType.STRING),
        ToolParameter("paths", "Several files and folders to put in one zip, instead of path", ParameterType.ARRAY, itemsType = ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true)
    override val outputSchema = OutputSchema.obj {
        string("url")
        string("method", "GET")
        string("file_name")
        integer("size_bytes")
        integer("expires_in_seconds")
        string("command", "curl command for a POSIX shell; expects the token in the DROID_MCP_TOKEN environment variable")
        integer("file_count", "For a zip: files in it", optional = true)
        integer("skipped", "For a zip: files and folders left out because they can't be read", optional = true)
        string("note", "For a zip of a folder: why it may be incomplete", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val paths = (params["paths"] as? List<*>).orEmpty().mapNotNull { it?.toString() }
        val path = params["path"]?.toString()
        if ((path == null) == paths.isEmpty()) return ToolResult.error("Give either path or paths")
        if (!canCallTool("read_file")) return ToolResult.error("tool_not_allowed", "create_download_link needs read_file, which is off for this client")
        return if (path != null && !(PathValidator.isAllowed(path) && File(path).isDirectory)) one(path) else zip(path?.let(::listOf) ?: paths)
    }

    private suspend fun one(path: String): ToolResult {
        val file = File(path)
        problemReading(file)?.let { return ToolResult.error(it) }
        val size = file.length()
        val open = unchanged(file)
        return offer(
            FileDownload(
                fileName = file.name,
                size = size,
                mimeType = FileTypes.guess(file.name) ?: "application/octet-stream",
                requiredTools = setOf("read_file"),
                auditArguments = mapOf("path" to path),
                open = open,
            ),
        )
    }

    private suspend fun zip(paths: List<String>): ToolResult {
        val plan = when (val made = planZip(paths)) {
            is ZipPlan.Ready -> made
            is ZipPlan.Refused -> return ToolResult.error(made.reason)
        }
        return offer(
            FileDownload(
                fileName = plan.name,
                size = plan.zip.size,
                mimeType = "application/zip",
                requiredTools = setOf("read_file"),
                auditArguments = if (paths.size == 1) mapOf("path" to paths.single()) else mapOf("paths" to paths),
            ) {
                // All of them first: a file that is gone should answer 410, not break off the zip.
                plan.check()
                plan.zip.open()
            },
            buildMap {
                put("file_count", plan.fileCount)
                put("skipped", plan.skipped)
                if (plan.hasFolder && hidesDocuments()) {
                    put("note", "Without \"All files\" access Android hides documents that other apps saved, so the folder may hold more than this zip.")
                }
            },
        )
    }

    private suspend fun offer(download: FileDownload, more: Map<String, Any> = emptyMap()): ToolResult {
        val link = offerTransfer(download) ?: return ToolResult.error(NO_CLIENT)
        return ToolResult.success(mapOf(
            "url" to link.url,
            "method" to "GET",
            "file_name" to download.fileName,
            "size_bytes" to download.size,
            "expires_in_seconds" to link.expiresInSeconds,
            "command" to CurlCommands.download(link.url, download.fileName),
        ) + more)
    }
}

/** What a zip of some files and folders will hold, or why there is none. */
internal sealed interface ZipPlan {
    class Ready(val name: String, val zip: ZipStream, val fileCount: Int, val skipped: Int, val hasFolder: Boolean, val check: () -> Unit) : ZipPlan
    class Refused(val reason: String) : ZipPlan
}

/** Lists the readable files of [paths] and names them inside the zip. */
internal fun planZip(paths: List<String>): ZipPlan {
    val files = LinkedHashMap<String, File>()
    var skipped = 0
    var tooMany = false

    fun add(name: String, file: File) {
        if (files.size >= ZipStream.MAX_ENTRIES) tooMany = true else files[name] = file
    }

    /** The first free one of `a.jpg`, `a (2).jpg`, …: two folders can hold files of the same name. */
    fun freeName(file: File, taken: Set<String>): String = generateSequence(1) { it + 1 }
        .map { n ->
            val name = zipName(file)
            val extension = if (file.isDirectory) "" else name.substringAfterLast('.', "")
            when {
                n == 1 -> name
                extension.isEmpty() -> "$name ($n)"
                else -> "${name.substringBeforeLast('.')} ($n).$extension"
            }
        }
        .first { it.lowercase() !in taken }

    fun walk(folder: File, prefix: String) {
        val children = folder.listFiles()
        if (children == null) skipped++
        for (child in children.orEmpty().sortedBy { it.name }) {
            if (tooMany) return
            when {
                child.name.startsWith(".") || PathValidator.isSymlink(child) || PathValidator.isInAndroidDir(child.path) -> Unit
                child.isDirectory -> walk(child, "$prefix/${zipName(child)}")
                problemReading(child) != null -> skipped++
                else -> add("$prefix/${zipName(child)}", child)
            }
        }
    }

    val taken = mutableSetOf<String>()
    for (path in paths.distinct()) {
        val file = File(path)
        if (PathValidator.isAllowed(path) && file.isDirectory) {
            PathValidator.validate(path)?.let { return ZipPlan.Refused(it) }
            if (PathValidator.isInAndroidDir(path)) return ZipPlan.Refused("Android/ holds other apps' data: $path")
            walk(file, freeName(file, taken).also { taken += it.lowercase() })
        } else {
            problemReading(file)?.let { return ZipPlan.Refused(it) }
            add(freeName(file, taken).also { taken += it.lowercase() }, file)
        }
    }
    if (tooMany) return ZipPlan.Refused("More than ${ZipStream.MAX_ENTRIES} files; ask for smaller folders one by one")
    if (files.isEmpty()) {
        return ZipPlan.Refused(if (skipped > 0) "None of the $skipped files and folders in it can be read. On Android 11+ other apps' documents need \"All files\" access." else "No files in ${paths.joinToString()}")
    }
    val opens = files.values.map(::unchanged)
    val zip = ZipStream(files.entries.mapIndexed { i, (name, file) -> ZipStream.Entry(name, file.length(), file.lastModified(), opens[i]) })
    if (zip.size > ZipStream.MAX_SIZE) return ZipPlan.Refused("Together larger than 4 GB; ask for fewer files at a time, or for a large file by itself")
    val sizes = files.values.map { Triple(it, it.length(), it.lastModified()) }
    val name = paths.distinct().singleOrNull()?.let { zipName(File(it)) + ".zip" } ?: "phone-files.zip"
    return ZipPlan.Ready(name, zip, files.size, skipped, hasFolder = paths.any { File(it).isDirectory }) { sizes.forEach { (file, size, modified) -> checkUnchanged(file, size, modified) } }
}

/**
 * What [file] is called inside a zip: never `..` or `.`, which a path may end in and which would
 * lead out of the folder it's unpacked to, and without the backslash, a separator on Windows.
 */
internal fun zipName(file: File): String = file.absoluteFile.toPath().normalize().toFile().name.replace('\\', '_').ifEmpty { "phone" }

/** Android 11+ leaves other apps' documents out of folder listings without an error, unless "All files" is on. */
private fun hidesDocuments(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()

/** Opens [file] as long as it's still readable and the same: a resumed download would otherwise join parts of two versions. */
private fun unchanged(file: File): () -> InputStream {
    val size = file.length()
    val modified = file.lastModified()
    return {
        checkUnchanged(file, size, modified)
        file.inputStream()
    }
}

private fun checkUnchanged(file: File, size: Long, modified: Long) {
    problemReading(file)?.let(::error)
    check(file.length() == size && file.lastModified() == modified) { "The file changed; ask for a new link: ${file.path}" }
}

private fun problemReading(file: File): String? = PathValidator.validate(file.path) ?: when {
    file.isDirectory -> "Path is a directory: ${file.path}"
    !file.exists() -> "File not found: ${file.path}"
    !file.canRead() -> "Can't read ${file.path}. On Android 11+ other apps' documents need \"All files\" access."
    else -> null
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
            "command" to CurlCommands.upload(link.url),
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
