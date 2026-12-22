package io.droidmcp.telephony

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class DialNumberTest {

    @Test
    fun `formatting is dropped, a leading plus stays`() {
        assertThat(DialNumber.normalize(" +1 (555) 010-0123 ")).isEqualTo("+15550100123")
        assertThat(DialNumber.normalize("091 234.5678")).isEqualTo("0912345678")
    }

    @Test
    fun `carrier codes, letters, pauses and other scripts' digits are refused`() {
        for (bad in listOf("*21*5550100#", "#31#5550100", "*#06#", "5550100,,1", "5550100;1", "1-800-FLOWERS", "tel:5550100", "55+50100", "٥٥٥٠١٠٠", "555\u202E0100")) {
            assertThat(DialNumber.normalize(bad)).isNull()
        }
    }

    @Test
    fun `too few or too many digits are refused`() {
        for (bad in listOf("", "()-", "12", "1234567890123456")) assertThat(DialNumber.normalize(bad)).isNull()
        assertThat(DialNumber.normalize("123")).isEqualTo("123")
    }

    @Test
    fun `formatting can't hide an emergency number`() {
        assertThat(DialNumber.normalize("9-1-1")).isIn(DialNumber.ALWAYS_EMERGENCY)
        assertThat(DialNumber.normalize("(112)")).isIn(DialNumber.ALWAYS_EMERGENCY)
    }
}
