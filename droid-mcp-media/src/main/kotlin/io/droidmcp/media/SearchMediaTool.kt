package io.droidmcp.media

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import io.droidmcp.core.*
import io.droidmcp.core.support.SqlLike
import io.droidmcp.core.support.StrictDates
import java.text.SimpleDateFormat
import java.util.*

/**
 * Searches the MediaStore for images and/or videos by `DISPLAY_NAME` substring (`%`, `_`, `\`
 * match literally) and/or `DATE_TAKEN` range (strict `yyyy-MM-dd`, device timezone),
 * newest-first, with `limit`/`offset` paging. The `media_type` param selects `images`,
 * `videos`, or `all` (default); `all` runs one `MediaStore.Files` query filtered to image and
 * video rows, so both kinds are merged by date and `offset` pages consistently across them.
 * Requires `READ_MEDIA_IMAGES`/`READ_MEDIA_VIDEO` on API 33+, else `READ_EXTERNAL_STORAGE`.
 * Output: `results` (each `{id, name, path, date_taken, date_modified, size_bytes, mime_type, width,
 * height, media_type}`), `count`, and `media_type`.
 */
class SearchMediaTool(private val context: Context) : McpTool {

    override val name = "search_media"
    override val description = "Find photos and videos in the gallery by file name or date range, newest first. Returns each item's id (for get_media_metadata), path, date, size and dimensions."
    override val parameters = listOf(
        ToolParameter("query", "Filename keyword to search for (case-insensitive substring). Optional.", ParameterType.STRING),
        ToolParameter("start_date", "From this date (YYYY-MM-DD): the date taken, or last modified when the file has none. Optional.", ParameterType.STRING),
        ToolParameter("end_date", "Until this date (YYYY-MM-DD, inclusive). Optional.", ParameterType.STRING),
        ToolParameter("media_type", "Type of media to search: 'images', 'videos', or 'all'. Default: 'all'", ParameterType.STRING, enumValues = listOf("images", "videos", "all")),
        ToolParameter("limit", "Max number of results to return. Default 10.", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
        ToolParameter("offset", "Number of results to skip for pagination. Default 0.", ParameterType.INTEGER, minimum = 0.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("results") {
            integer("id")
            string("name", nullable = true)
            string("path", nullable = true)
            string("date_taken", "Null when the file doesn't say, as for most screenshots and downloads", nullable = true)
            string("date_modified", nullable = true)
            integer("size_bytes")
            string("mime_type", nullable = true)
            integer("width")
            integer("height")
            string("media_type", "image or video")
        }
        integer("count")
        string("media_type")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val query = params["query"]?.toString()
        val startDateStr = params["start_date"]?.toString()
        val endDateStr = params["end_date"]?.toString()
        val mediaType = params["media_type"]?.toString()?.lowercase() ?: "all"
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 10
        val offset = (params["offset"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0

        val displayFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

        val startMillis = startDateStr?.let {
            (StrictDates.parse("yyyy-MM-dd", it) ?: return ToolResult.error("Invalid start_date format. Use YYYY-MM-DD")).time
        }
        val endMillis = endDateStr?.let {
            val parsed = StrictDates.parse("yyyy-MM-dd", it) ?: return ToolResult.error("Invalid end_date format. Use YYYY-MM-DD")
            // End of day; Calendar.add rather than +86_400_000 so a DST switch doesn't shift it.
            Calendar.getInstance().apply {
                time = parsed
                add(Calendar.DAY_OF_MONTH, 1)
            }.timeInMillis
        }

        // A single cursor per call: for 'all', MediaStore.Files filtered to image+video rows,
        // so results interleave by date and `offset` pages through one consistent ordering
        // (previously images and videos were queried back to back and concatenated).
        val uri: Uri
        val typeCondition: String?
        when (mediaType) {
            "images" -> { uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI; typeCondition = null }
            "videos" -> { uri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI; typeCondition = null }
            "all" -> {
                uri = MediaStore.Files.getContentUri("external")
                typeCondition = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (" +
                    "${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
            }
            else -> return ToolResult.error("Invalid media_type '$mediaType'. Use: images, videos, all")
        }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
        )
        if (mediaType == "all") projection.add(MediaStore.Files.FileColumns.MEDIA_TYPE)

        val conditions = mutableListOf<String>()
        val args = mutableListOf<String>()
        typeCondition?.let { conditions.add(it) }
        query?.let {
            conditions.add("${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'")
            args.add("%${SqlLike.escape(it)}%")
        }
        // Written into the query: arguments are bound as text, and SQLite sorts every number before
        // any text when the other side is an expression rather than a column.
        startMillis?.let { conditions.add("$EFFECTIVE_DATE >= $it") }
        endMillis?.let { conditions.add("$EFFECTIVE_DATE < $it") }

        val selection = if (conditions.isEmpty()) null else conditions.joinToString(" AND ")
        val selectionArgs = if (args.isEmpty()) null else args.toTypedArray()
        val sortOrder = "$EFFECTIVE_DATE DESC"

        val results = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(uri, projection.toTypedArray(), selection, selectionArgs, sortOrder)
            ?.use { cursor ->
                val typeIdx = cursor.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
                var skipped = 0
                while (cursor.moveToNext() && results.size < limit) {
                    // Paging in the cursor loop — LIMIT/OFFSET in sortOrder isn't portable.
                    if (skipped < offset) {
                        skipped++
                        continue
                    }
                    val dateTaken = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN))
                    val dateModified = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)) * 1000
                    val isVideo = when (mediaType) {
                        "videos" -> true
                        "images" -> false
                        else -> typeIdx >= 0 &&
                            cursor.getInt(typeIdx) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                    }
                    results.add(mapOf(
                        "id" to cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)),
                        "name" to cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                        "path" to cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)),
                        "date_taken" to if (dateTaken > 0) displayFormat.format(Date(dateTaken)) else null,
                        "date_modified" to if (dateModified > 0) displayFormat.format(Date(dateModified)) else null,
                        "size_bytes" to cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)),
                        "mime_type" to cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)),
                        "width" to cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)),
                        "height" to cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)),
                        "media_type" to if (isVideo) "video" else "image",
                    ))
                }
            }

        return ToolResult.success(mapOf(
            "results" to results,
            "count" to results.size,
            "media_type" to mediaType,
        ))
    }

    private companion object {
        /**
         * When it was taken, or last changed when the file doesn't say: screenshots, downloads and
         * images from chats often have no capture date, and would otherwise match no date range.
         */
        private const val EFFECTIVE_DATE = "CASE WHEN ${MediaStore.MediaColumns.DATE_TAKEN} > 0 THEN ${MediaStore.MediaColumns.DATE_TAKEN} " +
            "ELSE ${MediaStore.MediaColumns.DATE_MODIFIED} * 1000 END"
    }
}
