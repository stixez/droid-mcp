package io.droidmcp.telephony

import android.content.Context
import android.telephony.PhoneNumberUtils
import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.PermissionHelper
import io.droidmcp.core.ToolResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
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

    @Test
    fun `emergency numbers are refused with a plus too`() = runBlocking {
        val refused = listOf("+112", "+911", "+ 1 1 2", "112")
        refused.forEach { assertThat(call(it).errorMessage).startsWith("emergency_number_refused") }
    }

    @Test
    fun `a short number is refused when the phone can't say what it is`() = runBlocking {
        // Unit tests see API 0, where the lookup throws.
        assertThat(call("113").errorMessage).startsWith("emergency_number_refused")
    }

    private suspend fun call(number: String): ToolResult {
        mockkObject(PermissionHelper)
        try {
            every { PermissionHelper.hasPermissions(any(), any()) } returns true
            val context = mockk<Context> { every { getSystemService(any<Class<*>>()) } returns null }
            mockkStatic(PhoneNumberUtils::class)
            every { @Suppress("DEPRECATION") PhoneNumberUtils.isEmergencyNumber(any()) } throws IllegalStateException("restarting")
            return MakeCallTool(context).execute(mapOf("number" to number))
        } finally {
            unmockkAll()
        }
    }
}
