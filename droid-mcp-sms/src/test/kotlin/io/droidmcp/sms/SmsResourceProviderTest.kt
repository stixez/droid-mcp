package io.droidmcp.sms

import android.content.Context
import android.content.pm.PackageManager
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SmsResourceProviderTest {

    private val context = mockk<Context>(relaxed = true) {
        every { checkPermission(any(), any(), any()) } returns PackageManager.PERMISSION_DENIED
        every { checkSelfPermission(any()) } returns PackageManager.PERMISSION_DENIED
    }
    private val provider = SmsResourceProvider(context)

    @Test
    fun `one resource, gated on read_messages`() = runBlocking {
        assertThat(provider.requiredTools).containsExactly("read_messages")
        assertThat(provider.handles(SmsResourceProvider.URI)).isTrue()
        assertThat(provider.handles("droidmcp://sms/sent")).isFalse()
    }

    @Test
    fun `neither listed nor readable without READ_SMS, instead of throwing`() = runBlocking {
        assertThat(provider.list()).isEmpty()
        assertThat(provider.read(SmsResourceProvider.URI)).isNull()
    }
}
