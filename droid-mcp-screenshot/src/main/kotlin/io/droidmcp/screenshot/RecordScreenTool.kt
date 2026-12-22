package io.droidmcp.screenshot

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.Display
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.reportProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records the screen as an MP4 (H.264, no audio) for `duration_sec` seconds and saves it to
 * `Movies/droid-mcp`. Needs the same MediaProjection consent as [CaptureScreenTool] and shares its
 * one virtual display ([MediaProjectionHolder]), so [CaptureScreenTool] fails while a recording runs
 * and only one recording runs at a time.
 *
 * The longer side is scaled down to 1920 pixels, or 1280 when the encoder can't do that. The size is
 * fixed when recording starts, so after a rotation the picture gets black bars. Apps that block
 * screenshots appear black.
 *
 * If the user stops screen capture meanwhile, what was recorded until then is saved and
 * `stopped_early` is true. A cancelled call saves nothing.
 *
 * On API 28 without `WRITE_EXTERNAL_STORAGE` the video goes to the app's private cache
 * (`saved_to = "cache"`), as with screenshots.
 */
class RecordScreenTool(private val context: Context) : McpTool {

    override val name = "record_screen"
    override val description = "Record the screen as a video (no audio) for `duration_sec` seconds and save it to the gallery (Movies/droid-mcp). Returns its path when done, not the video. To record actions, send their calls at the same time as this one; if the phone asks before each call, the user has to allow this tool for an hour first, because actions are refused while a question waits. For a still image use capture_screen. Needs screen-capture consent granted to the host app."
    override val parameters = listOf(
        ToolParameter("duration_sec", "How long to record, in seconds (1-60, default 10)", ParameterType.INTEGER, minimum = 1.0, maximum = 60.0),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        string("path")
        string("uri")
        string("saved_to", "gallery or cache")
        integer("duration_ms")
        integer("width")
        integer("height")
        integer("size_bytes")
        boolean("stopped_early", "The user stopped screen capture before the time was up")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val seconds = (params["duration_sec"] as? Number)?.toInt()?.coerceIn(1, 60) ?: 10
        if (MediaProjectionHolder.projection == null) return ToolResult.error(NO_PROJECTION)
        // Before the encoder and the file exist: phones may have one encoder only, and a refused
        // call must not touch the file of the one that runs.
        if (!running.compareAndSet(false, true)) return busy()
        return try {
            record(seconds)
        } finally {
            running.set(false)
        }
    }

    private fun busy() = ToolResult.error("recording_in_progress", "Another recording is running")

    private suspend fun record(seconds: Int): ToolResult {
        val display = context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return ToolResult.error("Default display not available")
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val dir = File(context.cacheDir, "droid-mcp-recordings").apply { mkdirs() }
        val file = File(dir, "screen_$stamp.mp4")
        var recorder: ScreenRecorder? = null
        var session: MediaProjectionHolder.RecordingSession? = null
        var keepFile = false
        try {
            val size = videoSize(metrics.widthPixels, metrics.heightPixels)
            recorder = ScreenRecorder(file, size, size.bitRate)
            val density = (metrics.densityDpi.toLong() * size.width / metrics.widthPixels).toInt().coerceAtLeast(1)
            session = when (val start = MediaProjectionHolder.startRecording(recorder.surface, size, density, metrics)) {
                is MediaProjectionHolder.RecordingStart.Started -> start.session
                MediaProjectionHolder.RecordingStart.Busy -> return busy()
                MediaProjectionHolder.RecordingStart.NoProjection -> return ToolResult.error(NO_PROJECTION)
            }

            var waited = 0L
            while (recorder.firstFrameUs < 0) {
                if (waited >= FIRST_FRAME_MS || !session.isActive) return ToolResult.error("The screen sent no frames; try again")
                delay(POLL_MS)
                waited += POLL_MS
            }
            val endAt = recorder.firstFrameUs / 1_000 + seconds * 1_000L
            var reported = 0L
            while (session.isActive) {
                val left = endAt - System.nanoTime() / 1_000_000
                if (left <= 0) break
                delay(minOf(left, POLL_MS))
                val elapsed = seconds - (endAt - System.nanoTime() / 1_000_000 + 999) / 1_000
                if (elapsed > reported) {
                    reported = elapsed
                    reportProgress(elapsed.toDouble(), seconds.toDouble(), "Recording")
                }
            }
            val stoppedEarly = !session.isActive
            val durationMs = recorder.finish()
            session.end()
            val saved = save(file)
            keepFile = saved.location == "cache"
            return ToolResult.success(mapOf(
                "path" to saved.path,
                "uri" to saved.uri,
                "saved_to" to saved.location,
                "duration_ms" to durationMs,
                "width" to size.width,
                "height" to size.height,
                "size_bytes" to saved.sizeBytes,
                "stopped_early" to stoppedEarly,
            ))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ToolResult.error("Failed to record the screen: ${e.message}")
        } finally {
            session?.end()
            recorder?.release()
            if (!keepFile) file.delete()
        }
    }

    /** The largest of our sizes the phone's H.264 encoder supports. */
    private fun videoSize(width: Int, height: Int): VideoSize {
        val video = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder }
            .firstNotNullOfOrNull { codec -> avcCapabilities(codec) }
        val alignment = maxOf(2, video?.widthAlignment ?: 2, video?.heightAlignment ?: 2)
        val sizes = LONGEST_SIDES.map { VideoSize.fit(width, height, it, alignment) }
        return sizes.firstOrNull { video == null || video.isSizeSupported(it.width, it.height) } ?: sizes.last()
    }

    private fun avcCapabilities(codec: MediaCodecInfo): MediaCodecInfo.VideoCapabilities? =
        runCatching { codec.getCapabilitiesForType(ScreenRecorder.MIME).videoCapabilities }.getOrNull()

    private class SavedVideo(val path: String, val uri: String, val location: String, val sizeBytes: Long)

    private fun save(file: File): SavedVideo {
        val size = file.length()
        val canUseMediaStore = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        if (!canUseMediaStore) return SavedVideo(file.absolutePath, Uri.fromFile(file).toString(), "cache", size)

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/droid-mcp")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("couldn't create the gallery entry")
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("couldn't write to the gallery")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }
            val path = runCatching {
                @Suppress("DEPRECATION")
                resolver.query(uri, arrayOf(MediaStore.Video.Media.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            return SavedVideo(path ?: uri.toString(), uri.toString(), "gallery", size)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private companion object {
        /** A recording is running or being set up, in any instance: there is one screen. */
        val running = AtomicBoolean(false)
        const val NO_PROJECTION = "MediaProjection not available. The host app must grant screen capture consent first."
        val LONGEST_SIDES = listOf(1920, 1280, 960)
        const val FIRST_FRAME_MS = 3_000L
        const val POLL_MS = 100L
    }
}
