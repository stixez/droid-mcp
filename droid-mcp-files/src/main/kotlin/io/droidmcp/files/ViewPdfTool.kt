package io.droidmcp.files

import android.annotation.TargetApi
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.graphics.pdf.RenderParams
import android.os.Build
import android.os.ParcelFileDescriptor
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * Returns one page of a PDF as a picture the model can look at, drawn by Android's `PdfRenderer` so
 * the longer side is `max_dimension` pixels (64–4096, default 1600). Same [PathValidator] sandbox as
 * `read_file`, which must be available to the client too.
 *
 * Before Android 15 the renderer leaves out what lies on top of the page: annotations and the contents
 * of form fields. It runs in this process, as `PdfRenderer` does by default; see docs/SECURITY.md.
 *
 * PDFs with a password can't be opened. Output: `path`, `page` (from 1), `page_count`, `width` and
 * `height` of the picture, and `image_base64` (sent as an image content block over MCP).
 */
class ViewPdfTool : McpTool {

    override val name = "view_pdf"
    override val description = "Look at one page of a PDF on shared storage, such as a bill, ticket or contract. Returns the page as a picture and how many pages there are; call it again with page for the others. What was filled into a form or added on top, such as a signature or a comment, may be missing from the picture, so don't conclude that a form is empty or unsigned. For text files use read_file, and to copy the PDF to the computer create_download_link."
    override val parameters = listOf(
        ToolParameter("path", "Absolute path of the PDF, e.g. from search_downloads or search_files", ParameterType.STRING, required = true),
        ToolParameter("page", "Which page, counting from 1. Default 1.", ParameterType.INTEGER, minimum = 1.0),
        ToolParameter("max_dimension", "Longest side in pixels of the returned picture (64-4096, default 1600). Raise it to read small print.", ParameterType.INTEGER, minimum = 64.0, maximum = 4096.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        string("path")
        integer("page")
        integer("page_count")
        integer("width", "Of the returned picture")
        integer("height")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val path = params["path"]?.toString() ?: return ToolResult.error("path is required")
        val pageNumber = params["page"]?.let {
            (it as? Number)?.toInt() ?: it.toString().trim().toIntOrNull() ?: return ToolResult.error("page must be a whole number")
        } ?: 1
        if (pageNumber < 1) return ToolResult.error("page must be 1 or more")
        val maxDimension = (params["max_dimension"] as? Number)?.toInt()?.coerceIn(64, 4096) ?: DEFAULT_SIDE
        if (!canCallTool("read_file")) return ToolResult.error("tool_not_allowed", "view_pdf needs read_file, which is off for this client")

        PathValidator.validate(path)?.let { return ToolResult.error(it) }
        val file = File(path)
        if (!file.exists()) return ToolResult.error("File does not exist: $path")
        if (!file.isFile) return ToolResult.error("Path is not a file: $path")
        if (!file.canRead()) return ToolResult.error("Cannot read file: $path. Android 11+ hides other apps' documents unless the user allowed all-files access.")
        if (!isPdf(file)) return ToolResult.error("Not a PDF: $path")

        return try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                PdfRenderer(descriptor).use { pdf ->
                    val pageCount = pdf.pageCount
                    if (pageNumber > pageCount) return ToolResult.error("The PDF has $pageCount ${if (pageCount == 1) "page" else "pages"}, so there is no page $pageNumber")
                    val picture = pdf.openPage(pageNumber - 1).use { draw(it, maxDimension) }
                    val jpeg = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
                    ToolResult.success(
                        mapOf(
                            "path" to path,
                            "page" to pageNumber,
                            "page_count" to pageCount,
                            "width" to picture.width,
                            "height" to picture.height,
                            "image_base64" to Base64.getEncoder().encodeToString(jpeg),
                        ),
                    ).withImage("image_base64", "image/jpeg")
                }
            }
        } catch (_: SecurityException) {
            // What PdfRenderer throws for a password or an unsupported kind of encryption.
            ToolResult.error("The PDF is protected with a password, so it can't be shown: $path")
        } catch (e: Exception) {
            ToolResult.error("Couldn't open the PDF: $path (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private fun draw(page: PdfRenderer.Page, maxSide: Int): Bitmap {
        val (width, height) = size(page.width, page.height, maxSide)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            // Pages have no background of their own, and JPEG would turn that black.
            it.eraseColor(Color.WHITE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                page.render(it, null, null, withAnnotations())
            } else {
                page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    @TargetApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun withAnnotations(): RenderParams = RenderParams.Builder(RenderParams.RENDER_MODE_FOR_DISPLAY)
        .setRenderFlags(RenderParams.FLAG_RENDER_TEXT_ANNOTATIONS or RenderParams.FLAG_RENDER_HIGHLIGHT_ANNOTATIONS)
        .build()

    internal companion object {
        const val DEFAULT_SIDE = 1600

        /** Readers accept a little junk before the marker; so does this. */
        private const val HEADER_BYTES = 1024

        /** Whether [file] has the `%PDF-` marker near its start, whatever it is called. */
        fun isPdf(file: File): Boolean = try {
            file.inputStream().use { stream ->
                val head = ByteArray(HEADER_BYTES)
                var filled = 0
                while (filled < head.size) {
                    val read = stream.read(head, filled, head.size - filled)
                    if (read < 0) break
                    filled += read
                }
                String(head, 0, filled, Charsets.ISO_8859_1).contains("%PDF-")
            }
        } catch (_: Exception) {
            false
        }

        /** Pure: a page of [width] x [height] points, scaled so the longer side is [maxSide] pixels; at least 1 px a side. */
        fun size(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
            val scale = maxSide.toDouble() / maxOf(width, height, 1)
            return Math.round(width * scale).toInt().coerceIn(1, maxSide) to Math.round(height * scale).toInt().coerceIn(1, maxSide)
        }
    }
}
