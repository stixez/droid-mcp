package io.droidmcp.core.support

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import kotlin.math.roundToInt

class PictureSupportTest {

    @Test
    fun `a long, thin picture keeps at least one pixel a side`() {
        val scale = 1280f / 10_000
        assertThat((2 * PictureSupport.sideScale(2, scale)).roundToInt()).isEqualTo(1)
        assertThat((10_000 * PictureSupport.sideScale(10_000, scale)).roundToInt()).isEqualTo(1280)
    }
}
