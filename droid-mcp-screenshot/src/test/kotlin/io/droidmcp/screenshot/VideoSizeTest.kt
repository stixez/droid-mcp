package io.droidmcp.screenshot

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class VideoSizeTest {

    @Test
    fun `a tall screen is scaled down to the longest side, in either orientation`() {
        assertThat(VideoSize.fit(1080, 2400, 1920)).isEqualTo(VideoSize(864, 1920))
        assertThat(VideoSize.fit(2400, 1080, 1920)).isEqualTo(VideoSize(1920, 864))
    }

    @Test
    fun `a small screen is never scaled up`() {
        assertThat(VideoSize.fit(320, 640, 1920)).isEqualTo(VideoSize(320, 640))
    }

    @Test
    fun `sides are multiples of the encoder's alignment`() {
        assertThat(VideoSize.fit(1081, 1919, 1920)).isEqualTo(VideoSize(1080, 1918))
        val aligned = VideoSize.fit(1440, 3120, 1920, alignment = 16)
        assertThat(aligned.width % 16).isEqualTo(0)
        assertThat(aligned.height % 16).isEqualTo(0)
    }

    @Test
    fun `the bit rate stays within bounds`() {
        assertThat(VideoSize(320, 640).bitRate).isEqualTo(1_000_000)
        assertThat(VideoSize(864, 1920).bitRate).isEqualTo(4_976_640)
        assertThat(VideoSize(3000, 3000).bitRate).isEqualTo(12_000_000)
    }
}
