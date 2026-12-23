package io.droidmcp.sms

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.support.PictureSupport
import org.junit.jupiter.api.Test

class MmsTest {

    private val jpeg = ByteArray(200) { (it * 7).toByte() }

    private fun pdu(subject: String? = null, to: List<String> = listOf("+1 (555) 010-0100", "5550101")) = MmsPdu.sendRequest(
        to, subject,
        listOf(MmsPdu.Part("image/jpeg", "cat.jpg", jpeg), MmsPdu.Part("text/plain", "text.txt", "héj 😀".toByteArray())),
        "T1", 1_700_000_000,
    )

    /** Just enough of a WAP reader to check the encoder against, written from the spec rather than from it. */
    private class Reader(val b: ByteArray) {
        var i = 0
        fun u8() = b[i++].toInt() and 0xFF
        fun text(): String {
            if (b[i].toInt() == 0x7F) i++
            val start = i
            while (b[i].toInt() != 0) i++
            return String(b, start, i++ - start, Charsets.UTF_8)
        }
        fun uintvar(): Int {
            var v = 0
            while (true) {
                val x = u8()
                v = (v shl 7) or (x and 0x7F)
                if (x and 0x80 == 0) return v
            }
        }
        fun length() = u8().let { if (it == 0x1F) uintvar() else it }
        fun number(): Long = (0 until u8()).fold(0L) { acc, _ -> (acc shl 8) or u8().toLong() }
    }

    @Test
    fun `a send request reads back as what went in`() {
        val r = Reader(pdu(subject = "Žurka"))
        val to = mutableListOf<String>()
        var subject: String? = null
        val seen = mutableListOf<Int>()
        while (true) {
            val header = r.u8()
            seen += header
            when (header) {
                0x8C -> assertThat(r.u8()).isEqualTo(0x80)
                0x98 -> assertThat(r.text()).isEqualTo("T1")
                0x85 -> assertThat(r.number()).isEqualTo(1_700_000_000)
                0x89 -> assertThat(listOf(r.u8(), r.u8())).isEqualTo(listOf(1, 0x81))
                0x97 -> to += r.text()
                0x96 -> { r.length(); assertThat(r.u8()).isEqualTo(0xEA); subject = r.text() }
                0x88 -> { r.length(); assertThat(r.u8()).isEqualTo(0x81); assertThat(r.number()).isEqualTo(604_800) }
                0x84 -> break
                else -> r.u8()
            }
        }
        // The type comes first and the content type last, as the spec demands.
        assertThat(seen.first()).isEqualTo(0x8C)
        assertThat(to).containsExactly("+15550100100/TYPE=PLMN", "5550101/TYPE=PLMN").inOrder()
        assertThat(subject).isEqualTo("Žurka")
        // Read first: += would add to the position from before the length was read.
        val contentType = r.length()
        r.i += contentType

        val parts = List(r.uintvar()) {
            val headers = r.uintvar()
            val size = r.uintvar()
            val end = r.i + headers
            r.length()
            val type = r.text()
            r.i = end
            type to r.b.copyOfRange(r.i, r.i + size).also { r.i += size }
        }
        assertThat(r.i).isEqualTo(r.b.size)
        assertThat(parts.map { it.first }).containsExactly("application/smil", "image/jpeg", "text/plain").inOrder()
        assertThat(String(parts[0].second)).contains("<img src=\"cat.jpg\"")
        assertThat(parts[1].second).isEqualTo(jpeg)
        assertThat(String(parts[2].second)).isEqualTo("héj 😀")
    }

    @Test
    fun `without a subject there is no subject header`() {
        val r = Reader(pdu())
        // type(2) id(4) version(2) date(6) from(3), then the recipients.
        r.i = 17
        assertThat(r.u8()).isEqualTo(0x97)
        r.text()
        assertThat(r.u8()).isEqualTo(0x97)
        r.text()
        assertThat(r.u8()).isEqualTo(0x8A)
    }

    @Test
    fun `the carrier's answer is found behind the other headers`() {
        val accepted = byteArrayOf(0x8C.toByte(), 0x81.toByte(), 0x98.toByte(), 'T'.code.toByte(), 0, 0x8D.toByte(), 0x92.toByte(), 0x92.toByte(), 0x80.toByte())
        assertThat(MmsPdu.responseStatus(accepted)).isEqualTo(128)
        assertThat(MmsPdu.responseStatus(accepted.copyOf().also { it[8] = 0xE0.toByte() })).isEqualTo(224)
        assertThat(MmsPdu.responseStatus(null)).isNull()
        assertThat(MmsPdu.responseStatus(byteArrayOf())).isNull()
        assertThat(MmsPdu.responseStatus(byteArrayOf(0x98.toByte(), 'T'.code.toByte()))).isNull()
    }

    @Test
    fun `part names can't break the message or its layout`() {
        assertThat(MmsPdu.safeName("moja slika š.jpg")).isEqualTo("moja_slika__.jpg")
        assertThat(MmsPdu.safeName("a\"><b.jpg")).doesNotContainMatch("[\"<>]")
        assertThat(MmsPdu.safeName("..")).isEqualTo("file")
        assertThat(MmsPdu.safeName("x".repeat(90) + ".png")).hasLength(40)
    }

    @Test
    fun `subjects are decoded from the bytes Android stores`() {
        val stored = "Žurka".toByteArray(Charsets.UTF_8).toString(Charsets.ISO_8859_1)
        assertThat(MmsStore.decodeHeaderText(stored, 106)).isEqualTo("Žurka")
        assertThat(MmsStore.decodeHeaderText("Žurka", 106)).isEqualTo("Žurka")
        assertThat(MmsStore.decodeHeaderText("caf\u00e9", 4)).isEqualTo("café")
        assertThat(MmsStore.decodeHeaderText(null, 106)).isNull()
    }

    private fun message(id: Long, date: Long, type: String = "sms") = StoredMessage(id, type, 1, "5550100", "b", date, read = true, sent = false)

    @Test
    fun `both kinds are merged by time`() {
        val merged = MessageStore.newest(listOf(message(9, 300), message(8, 100)), listOf(message(1, 200, "mms"), message(2, 50, "mms")), 3)
        assertThat(merged.map { it.type to it.id }).containsExactly("sms" to 9L, "mms" to 1L, "sms" to 8L).inOrder()
    }

    @Test
    fun `messages match what the tools declare`() {
        val schema = OutputSchema.obj { messageFields() }
        val mms = message(1, 0, "mms").copy(
            address = null, body = null, subject = "s", recipients = listOf("1", "2"),
            attachments = listOf(StoredMessage.Attachment(5, "image/jpeg", null)),
        )
        assertThat(OutputSchema.violations(schema, MessageStore.toMap(mms))).isEmpty()
        assertThat(OutputSchema.violations(schema, MessageStore.toMap(message(1, 0)))).isEmpty()
        assertThat(MessageStore.toMap(message(1, 0))).doesNotContainKey("attachments")
    }

    @Test
    fun `only what MMS carries can be attached`() {
        assertThat(SmsUtils.attachmentType("a.jpg", "image/jpeg")).isEqualTo("image/jpeg")
        assertThat(SmsUtils.attachmentType("Ana.VCF", null)).isEqualTo("text/x-vCard")
        assertThat(SmsUtils.attachmentType("a.pdf", "application/pdf")).isNull()
        assertThat(SmsUtils.attachmentType("noext", null)).isNull()
    }

    @Test
    fun `phone numbers`() {
        listOf("+1 (555) 010-0100", "12345", "555.010.0100").forEach { assertThat(SmsUtils.isValidPhoneNumber(it)).isTrue() }
        listOf("", "((((((", "12", "5550100;x", "1234567890123456").forEach { assertThat(SmsUtils.isValidPhoneNumber(it)).isFalse() }
    }

    @Test
    fun `pictures are sampled down without going under the target`() {
        assertThat(PictureSupport.sampleSize(4000, 3000, 1600)).isEqualTo(2)
        assertThat(PictureSupport.sampleSize(1000, 800, 1600)).isEqualTo(1)
        assertThat(PictureSupport.sampleSize(12_000, 9_000, 1280)).isEqualTo(8)
    }
}
