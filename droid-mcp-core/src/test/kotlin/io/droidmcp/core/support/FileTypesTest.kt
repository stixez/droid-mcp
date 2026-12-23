package io.droidmcp.core.support

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class FileTypesTest {

    @Test
    fun `a number sign is part of the name`() {
        assertThat(FileTypes.guess("Report #3.pdf")).isEqualTo("application/pdf")
        assertThat(FileTypes.guess("a.b#c.png")).isEqualTo("image/png")
        assertThat(FileTypes.guess("#")).isNull()
    }
}
