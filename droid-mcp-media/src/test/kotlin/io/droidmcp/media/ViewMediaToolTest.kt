package io.droidmcp.media

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class ViewMediaToolTest {

    private val tool = ViewMediaTool(mockk(relaxed = true))

    @Test
    fun `validates before touching the provider`() = runTest {
        assertThat(tool.execute(emptyMap()).errorMessage).startsWith("media_id is required")
        assertThat(tool.execute(mapOf("media_id" to 0)).errorMessage).startsWith("media_id is required")
        assertThat(tool.execute(mapOf("media_id" to 5, "media_type" to "audio")).errorMessage).startsWith("Invalid media_type")
        assertThat(tool.execute(mapOf("media_id" to 5, "at_seconds" to 3)).errorMessage).isEqualTo("at_seconds is only for media_type video")
        assertThat(tool.execute(mapOf("media_id" to 5, "media_type" to "video", "at_seconds" to -1.5)).errorMessage)
            .isEqualTo("at_seconds must not be negative")
    }

    @Test
    fun `frames shrink to the longer side and never grow`() {
        assertThat(ViewMediaTool.fit(3840, 2160, 1280)).isEqualTo(1280 to 720)
        assertThat(ViewMediaTool.fit(1080, 2400, 1280)).isEqualTo(576 to 1280)
        assertThat(ViewMediaTool.fit(640, 480, 1280)).isEqualTo(640 to 480)
        assertThat(ViewMediaTool.fit(10_000, 2, 100)).isEqualTo(100 to 1)
    }

    @Test
    fun `switching it off hides the pictures as resources too`() {
        assertThat(MediaTools.resources(mockk(relaxed = true)).requiredTools).contains(tool.name)
    }

    @Test
    fun `only reads`() {
        assertThat(tool.annotations.readOnlyHint).isTrue()
        assertThat(tool.outputSchema.toString()).doesNotContain("image_base64")
    }
}
