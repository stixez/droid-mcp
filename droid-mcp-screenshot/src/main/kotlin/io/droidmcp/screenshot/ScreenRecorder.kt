package io.droidmcp.screenshot

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

/**
 * Encodes what is drawn on [surface] as H.264 into an MP4 [file], without audio. Uses `MediaCodec`
 * rather than `MediaRecorder` because a still screen sends no new frames: here the last frame is
 * held until [finish], so ten seconds of a still screen are ten seconds of video.
 *
 * Call [finish] once to end the video, and always [release].
 */
internal class ScreenRecorder(private val file: File, val size: VideoSize, bitRate: Int) {

    private val codec = MediaCodec.createEncoderByType(MIME)
    private val muxer: MediaMuxer
    private val drain: Thread

    /** Where the screen is drawn. */
    val surface: Surface

    /** Time of the first frame on the `System.nanoTime` clock, in microseconds; -1 until it comes. */
    @Volatile
    var firstFrameUs = -1L
        private set

    @Volatile
    private var endUs = Long.MAX_VALUE

    @Volatile
    private var failure: Exception? = null

    @Volatile
    private var stopped = false
    private var muxerStarted = false

    init {
        try {
            val format = MediaFormat.createVideoFormat(MIME, size.width, size.height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        drain = thread(name = "droid-mcp-recorder") {
            try {
                drain()
            } catch (e: Exception) {
                failure = e
            }
        }
    }

    /** Ends the video now and writes it out. Returns its length in ms. Blocks for up to a few seconds. */
    fun finish(): Long {
        val end = System.nanoTime() / 1_000
        endUs = end
        codec.signalEndOfInputStream()
        drain.join(FINISH_TIMEOUT_MS)
        if (drain.isAlive) throw IllegalStateException("the video encoder didn't finish")
        failure?.let { throw it }
        check(firstFrameUs >= 0) { "the screen sent no frames" }
        muxer.stop()
        muxerStarted = false
        return (end - firstFrameUs) / 1_000
    }

    fun release() {
        stopped = true
        drain.join(FINISH_TIMEOUT_MS)
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        if (muxerStarted) runCatching { muxer.stop() }
        runCatching { muxer.release() }
    }

    private fun drain() {
        val info = MediaCodec.BufferInfo()
        var track = -1
        var lastUs = -1L
        while (!stopped) {
            val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
                muxerStarted = true
                continue
            }
            if (index < 0) continue
            val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            val buffer = codec.getOutputBuffer(index)
            if (buffer != null && info.size > 0 && !config && track >= 0) {
                if (firstFrameUs < 0) firstFrameUs = info.presentationTimeUs
                val at = info.presentationTimeUs - firstFrameUs
                // The muxer needs growing times; a frame from after the end would lengthen the video.
                if (at > lastUs && info.presentationTimeUs <= endUs) {
                    info.presentationTimeUs = at
                    muxer.writeSampleData(track, buffer, info)
                    lastUs = at
                }
            }
            codec.releaseOutputBuffer(index, false)
            if (ended) {
                // An empty last sample tells the muxer how long the frame before it stays up.
                if (track >= 0 && firstFrameUs >= 0) {
                    val end = maxOf(endUs - firstFrameUs, lastUs + 1)
                    info.set(0, 0, end, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    muxer.writeSampleData(track, ByteBuffer.allocate(0), info)
                }
                return
            }
        }
    }

    companion object {
        const val MIME = "video/avc"
        const val FRAME_RATE = 30
        private const val DEQUEUE_TIMEOUT_US = 50_000L
        private const val FINISH_TIMEOUT_MS = 5_000L
    }
}

/** A video frame size. */
internal data class VideoSize(val width: Int, val height: Int) {

    /** About 0.1 bits per pixel at 30 frames a second, between 1 and 12 Mbit/s. */
    val bitRate: Int get() = (width.toLong() * height * 3).coerceIn(1_000_000L, 12_000_000L).toInt()

    companion object {
        /**
         * [width] x [height] scaled down, never up, until its longer side is at most [longest], with
         * both sides rounded down to a multiple of [alignment], as encoders need.
         */
        fun fit(width: Int, height: Int, longest: Int, alignment: Int = 2): VideoSize {
            val scale = minOf(1.0, longest.toDouble() / maxOf(width, height))
            fun side(value: Int): Int = maxOf(alignment, (value * scale).toInt() / alignment * alignment)
            return VideoSize(side(width), side(height))
        }
    }
}
