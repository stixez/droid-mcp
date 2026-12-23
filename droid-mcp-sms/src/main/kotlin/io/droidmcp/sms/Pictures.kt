package io.droidmcp.sms

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/** Shrinking pictures to what one MMS carries. */
internal object Pictures {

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

    private const val MIN_SIDE = 160
}
