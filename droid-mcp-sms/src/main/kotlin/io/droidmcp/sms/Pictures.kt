package io.droidmcp.sms

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Decoding and shrinking pictures for MMS. */
internal object Pictures {

    /** The picture [open] reads, upright, without transparency and at most [maxSide] pixels a side; null if it isn't one. */
    fun decode(maxSide: Int, open: () -> InputStream?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, maxSide) }
        val bitmap = open()?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val degrees = runCatching {
            open()?.use { rotationOf(ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) }
        }.getOrNull() ?: 0
        val scale = minOf(1f, maxSide.toFloat() / maxOf(bitmap.width, bitmap.height))
        if (scale == 1f && degrees == 0) return opaque(bitmap)
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postRotate(degrees.toFloat())
        }
        return opaque(Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true))
    }

    /**
     * [bitmap] as a JPEG of at most [maxBytes], lowering quality first and then size; null if even a
     * tiny one doesn't fit. Encoding afresh also leaves out where the photo was taken.
     */
    fun jpegWithin(bitmap: Bitmap, maxBytes: Int): ByteArray? {
        var current = bitmap
        while (true) {
            for (quality in intArrayOf(85, 70, 55)) {
                val bytes = ByteArrayOutputStream().also { current.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
                if (bytes.size <= maxBytes) return bytes
            }
            val width = (current.width * 0.7f).toInt()
            val height = (current.height * 0.7f).toInt()
            if (maxOf(width, height) < MIN_SIDE || minOf(width, height) < 1) return null
            current = Bitmap.createScaledBitmap(current, width, height, true)
        }
    }

    /** [bitmap] on white: both users save it as JPEG, which has no transparency and turns it black. */
    private fun opaque(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        return Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888).also {
            Canvas(it).apply {
                drawColor(Color.WHITE)
                drawBitmap(bitmap, 0f, 0f, null)
            }
        }
    }

    /** Pure: the largest power of two that still leaves the longer side at [maxSide] or more. */
    fun sampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        while (maxOf(width, height) / (sample * 2) >= maxSide) sample *= 2
        return sample
    }

    private fun rotationOf(orientation: Int): Int = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90
        ExifInterface.ORIENTATION_ROTATE_180 -> 180
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270
        else -> 0
    }

    private const val MIN_SIDE = 160
}
