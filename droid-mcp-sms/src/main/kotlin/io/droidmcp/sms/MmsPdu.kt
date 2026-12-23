package io.droidmcp.sms

import java.io.ByteArrayOutputStream

/**
 * The binary form of an MMS (WAP-209 / OMA-MMS-ENC), which `SmsManager.sendMultimediaMessage` wants
 * ready-made: Android has no public API that builds one.
 */
internal object MmsPdu {

    /** One part of the message. [name] must be plain ASCII ([safeName]). */
    class Part(val contentType: String, val name: String, val data: ByteArray)

    /** An `M-Send.req` to [to] (phone numbers), with [parts] shown in order on one slide. */
    fun sendRequest(to: List<String>, subject: String?, parts: List<Part>, transactionId: String, dateSeconds: Long): ByteArray {
        val out = Writer()
        out.header(0x8C, 0x80) // X-Mms-Message-Type: m-send-req
        out.byte(0x98); out.text(transactionId)
        out.header(0x8D, 0x92) // X-Mms-MMS-Version: 1.2
        out.byte(0x85); out.long(dateSeconds)
        out.byte(0x89); out.byte(1); out.byte(0x81) // From: the network fills in this phone's number
        to.forEach { out.byte(0x97); out.text("${dialable(it)}/TYPE=PLMN") }
        subject?.let { out.byte(0x96); out.encodedText(it) }
        out.header(0x8A, 0x80) // X-Mms-Message-Class: personal
        out.byte(0x88) // X-Mms-Expiry: relative, a week
        out.valueWithLength { byte(0x81); long(WEEK_SECONDS) }
        out.header(0x8F, 0x81) // X-Mms-Priority: normal
        out.header(0x86, 0x81) // X-Mms-Delivery-Report: no
        out.header(0x90, 0x81) // X-Mms-Read-Report: no

        // Content-Type comes last: application/vnd.wap.multipart.related, starting at the SMIL part.
        out.byte(0x84)
        out.valueWithLength {
            byte(0xB3)
            byte(0x8A); text("<$SMIL_ID>")
            byte(0x89); text(SMIL_TYPE)
        }
        val all = listOf(Part(SMIL_TYPE, SMIL_ID, smil(parts).toByteArray(Charsets.UTF_8))) + parts
        out.uintvar(all.size.toLong())
        all.forEach { part ->
            val headers = Writer().apply {
                valueWithLength {
                    text(part.contentType)
                    byte(0x85); text(part.name) // Name
                    if (part.contentType.startsWith("text/")) { byte(0x81); byte(UTF_8) } // Charset
                }
                byte(0xC0); byte(0x22); text("<${part.name}>") // Content-ID, a quoted string
                byte(0x8E); text(part.name) // Content-Location, which the SMIL refers to
            }.bytes()
            out.uintvar(headers.size.toLong())
            out.uintvar(part.data.size.toLong())
            out.raw(headers)
            out.raw(part.data)
        }
        return out.bytes()
    }

    /** [number] without its formatting, as the network wants it. */
    fun dialable(number: String): String = number.filter { it.isDigit() || it == '+' }

    /** A part name every phone accepts: ASCII letters, digits, `.`, `_` and `-`. */
    fun safeName(name: String): String =
        name.map { if (it.code < 128 && (it.isLetterOrDigit() || it in "._-")) it else '_' }.joinToString("").takeLast(40).trimStart('.', '-').ifEmpty { "file" }

    private fun smil(parts: List<Part>): String = buildString {
        append("<smil><head><layout><root-layout width=\"100%\" height=\"100%\"/>")
        append("<region id=\"Image\" left=\"0\" top=\"0\" width=\"100%\" height=\"80%\" fit=\"meet\"/>")
        append("<region id=\"Text\" left=\"0\" top=\"80%\" width=\"100%\" height=\"20%\" fit=\"scroll\"/>")
        append("</layout></head><body><par dur=\"8000ms\">")
        parts.forEach { part ->
            when (part.contentType.substringBefore('/')) {
                "image" -> append("<img src=\"${part.name}\" region=\"Image\"/>")
                "video" -> append("<video src=\"${part.name}\" region=\"Image\"/>")
                "audio" -> append("<audio src=\"${part.name}\"/>")
                else -> if (part.contentType == "text/plain") append("<text src=\"${part.name}\" region=\"Text\"/>") else append("<ref src=\"${part.name}\"/>")
            }
        }
        append("</par></body></smil>")
    }

    /**
     * The `X-Mms-Response-Status` of the carrier's `M-Send.conf` [reply]: 128 is accepted. Null when
     * the reply doesn't say, or can't be read.
     */
    fun responseStatus(reply: ByteArray?): Int? {
        if (reply == null) return null
        var i = 0
        while (i + 1 < reply.size) {
            val header = reply[i].toInt() and 0xFF
            val value = reply[i + 1].toInt() and 0xFF
            i = when {
                header == 0x92 -> return value
                value >= 0x80 -> i + 2 // one-byte value
                value in 1..30 -> i + 2 + value // length, then the value
                value == 0x1F -> return null // a long value: nothing before the status has one
                else -> { // text up to a zero byte
                    var end = i + 1
                    while (end < reply.size && reply[end].toInt() != 0) end++
                    end + 1
                }
            }
        }
        return null
    }

    private class Writer {
        private val out = ByteArrayOutputStream()
        fun bytes(): ByteArray = out.toByteArray()
        fun raw(data: ByteArray) = out.write(data, 0, data.size)
        fun byte(value: Int) = out.write(value)
        fun header(name: Int, value: Int) { byte(name); byte(value) }

        /** Zero-terminated; a first byte over 127 would read as a number, so it's quoted. */
        fun text(value: String) {
            val data = value.replace("\u0000", "").toByteArray(Charsets.UTF_8)
            if (data.isNotEmpty() && data[0] < 0) byte(0x7F)
            raw(data)
            byte(0)
        }

        /** Text that names its charset, UTF-8. */
        fun encodedText(value: String) = valueWithLength { byte(UTF_8); text(value) }

        fun valueWithLength(block: Writer.() -> Unit) {
            val value = Writer().apply(block).bytes()
            if (value.size <= 30) byte(value.size) else { byte(0x1F); uintvar(value.size.toLong()) }
            raw(value)
        }

        /** A length byte, then the number in as few bytes as it takes. */
        fun long(value: Long) {
            val data = generateSequence(value) { (it ushr 8).takeIf { rest -> rest > 0 } }.map { (it and 0xFF).toInt() }.toList().reversed()
            byte(data.size)
            data.forEach(::byte)
        }

        /** Seven bits a byte, the high bit set on all but the last. */
        fun uintvar(value: Long) {
            val groups = generateSequence(value) { (it ushr 7).takeIf { rest -> rest > 0 } }.map { (it and 0x7F).toInt() }.toList().reversed()
            groups.forEachIndexed { i, g -> byte(if (i < groups.size - 1) g or 0x80 else g) }
        }
    }

    private const val UTF_8 = 0xEA // MIBenum 106 as a short integer
    private const val WEEK_SECONDS = 7 * 24 * 60 * 60L
    private const val SMIL_TYPE = "application/smil"
    private const val SMIL_ID = "smil.xml"
}
