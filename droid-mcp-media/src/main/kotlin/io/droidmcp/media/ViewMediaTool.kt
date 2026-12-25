package io.droidmcp.media

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.support.PictureSupport
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Returns one MediaStore photo, or one frame of a video, as a picture the model can look at: upright,
 * re-encoded as JPEG (which drops its metadata, location included) and scaled down so the longer side
 * is at most `max_dimension` (64–4096, default 1280). `at_seconds` picks the frame of a video; without
 * it, Android picks a representative one.
 *
 * Requires `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` on API 33+, else `READ_EXTERNAL_STORAGE`.
 * Output: `id`, `name`, `media_type`, `width` and `height` of the returned picture, for videos
 * `duration_seconds`, and `image_base64` (sent as an image content block over MCP).
 */
class ViewMediaTool(private val context: Context) : McpTool {

    override val name = "view_media"
    override val description = "Look at one photo or screenshot from the gallery, or one frame of a video, by its id from search_media. Returns the picture itself, scaled down. To copy the original file to the computer use create_download_link."
    override val parameters = listOf(
        ToolParameter("media_id", "MediaStore media ID (from search_media results)", ParameterType.INTEGER, required = true, minimum = 1.0),
        ToolParameter("media_type", "Type of media: 'image' or 'video'. Default: 'image'", ParameterType.STRING, enumValues = listOf("image", "video")),
        ToolParameter("at_seconds", "Videos only: which moment to show, in seconds from the start. Without it, a typical frame.", ParameterType.NUMBER, minimum = 0.0),
        ToolParameter("max_dimension", "Longest side in pixels of the returned picture (64-4096, default 1280). Raise it to read small text.", ParameterType.INTEGER, minimum = 64.0, maximum = 4096.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("id")
        string("name", nullable = true)
        string("media_type", "image or video")
        integer("width", "Of the returned picture, not of the original")
        integer("height")
        number("duration_seconds", "Videos only", nullable = true, optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val mediaId = (params["media_id"] as? Number)?.toLong()?.takeIf { it > 0 }
            ?: return ToolResult.error("media_id is required and must be a positive number")
        val mediaType = params["media_type"]?.toString()?.lowercase() ?: "image"
        val isVideo = when (mediaType) {
            "image" -> false
            "video" -> true
            else -> return ToolResult.error("Invalid media_type '$mediaType'. Use: image, video")
        }
        val atSeconds = (params["at_seconds"] as? Number)?.toDouble()
        if (atSeconds != null && !isVideo) return ToolResult.error("at_seconds is only for media_type video")
        if (atSeconds != null && atSeconds < 0) return ToolResult.error("at_seconds must not be negative")
        val maxDimension = (params["max_dimension"] as? Number)?.toInt()?.coerceIn(64, 4096) ?: DEFAULT_SIDE

        val collection = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val uri = ContentUris.withAppendedId(collection, mediaId)
        var found = false
        var name: String? = null
        context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                found = true
                name = cursor.getString(0)
            }
        }
        if (!found) return ToolResult.error("No media found with id $mediaId (type=$mediaType)")

        val data = mutableMapOf<String, Any?>("id" to mediaId, "name" to name, "media_type" to mediaType)
        val picture = try {
            if (isVideo) {
                val frame = frame(uri, atSeconds, maxDimension)
                data["duration_seconds"] = frame.durationSeconds
                if (frame.bitmap == null && atSeconds != null && frame.durationSeconds != null && atSeconds > frame.durationSeconds) {
                    return ToolResult.error("at_seconds is past the end: the video is ${frame.durationSeconds} s long")
                }
                frame.bitmap
            } else {
                PictureSupport.decode(maxDimension) { context.contentResolver.openInputStream(uri) }
            }
        } catch (e: Exception) {
            return ToolResult.error("Couldn't open ${name ?: "media $mediaId"}: ${e.message}")
        } ?: return ToolResult.error("Couldn't read ${name ?: "media $mediaId"} as a picture")

        data["width"] = picture.width
        data["height"] = picture.height
        val jpeg = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        data["image_base64"] = Base64.getEncoder().encodeToString(jpeg)
        return ToolResult.success(data).withImage("image_base64", "image/jpeg")
    }

    private class Frame(val bitmap: Bitmap?, val durationSeconds: Double?)

    private fun frame(uri: Uri, atSeconds: Double?, maxSide: Int): Frame {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { it / 1000.0 }
            if (atSeconds != null && duration != null && atSeconds > duration) return Frame(null, duration)
            val full = if (atSeconds == null) {
                retriever.frameAtTime
            } else {
                retriever.getFrameAtTime((atSeconds * 1_000_000).toLong(), MediaMetadataRetriever.OPTION_CLOSEST)
            }
            return Frame(full?.let { scaled(it, maxSide) }, duration)
        } finally {
            retriever.release()
        }
    }

    private fun scaled(bitmap: Bitmap, maxSide: Int): Bitmap {
        val (width, height) = fit(bitmap.width, bitmap.height, maxSide)
        return if (width == bitmap.width && height == bitmap.height) bitmap else Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    internal companion object {
        const val DEFAULT_SIDE = 1280

        /** Pure: [width] x [height] scaled down, never up, so the longer side is at most [maxSide]; at least 1 px a side. */
        fun fit(width: Int, height: Int, maxSide: Int): Pair<Int, Int> {
            val longest = maxOf(width, height)
            if (longest <= maxSide) return width to height
            val scale = maxSide.toDouble() / longest
            return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
        }
    }
}
