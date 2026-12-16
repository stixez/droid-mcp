package io.droidmcp.app.data.server

import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings
import java.io.ByteArrayOutputStream

/**
 * The few multicast DNS (RFC 6762) messages the phone's name needs: reading questions and
 * answers, and writing an answer that gives the phone's IPv4 address for `<name>.local`.
 * Pure byte work, so it's unit-tested without a network.
 */
internal object MdnsCodec {

    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    const val TYPE_NSEC = 47
    const val TYPE_ANY = 255
    private const val CLASS_IN = 1
    private const val CACHE_FLUSH = 0x8000
    private const val UNICAST_RESPONSE = 0x8000
    private const val FLAG_RESPONSE = 0x8000
    private const val FLAG_AUTHORITATIVE = 0x0400

    /** RFC 6762 §10: host records live 120 s. */
    const val HOST_TTL = 120

    data class Question(val name: String, val type: Int, val unicastResponse: Boolean)

    data class Record(val name: String, val type: Int, val ttl: Long, val data: ByteArray) {
        override fun equals(other: Any?) =
            other is Record && name == other.name && type == other.type && ttl == other.ttl && data.contentEquals(other.data)

        override fun hashCode() = 31 * (31 * name.hashCode() + type) + data.contentHashCode()
    }

    data class Message(
        val id: Int,
        val isResponse: Boolean,
        val questions: List<Question>,
        /** Answer, authority and additional records together. */
        val records: List<Record>,
    )

    /** Null when [packet] isn't a well-formed DNS message. */
    fun parse(packet: ByteArray, length: Int = packet.size): Message? = runCatching {
        val r = Reader(packet, length)
        val id = r.u16()
        val flags = r.u16()
        val qd = r.u16()
        val an = r.u16()
        val ns = r.u16()
        val ar = r.u16()
        val questions = List(qd) {
            val name = r.name()
            val type = r.u16()
            val cls = r.u16()
            Question(name, type, cls and UNICAST_RESPONSE != 0)
        }
        val records = List(an + ns + ar) {
            val name = r.name()
            val type = r.u16()
            r.u16() // class
            val ttl = r.u32()
            val len = r.u16()
            Record(name, type, ttl, r.bytes(len))
        }
        Message(id, flags and FLAG_RESPONSE != 0, questions, records)
    }.getOrNull()

    /** A query for [host]'s address (type ANY), as sent while checking that nobody else uses it. */
    fun probe(host: String): ByteArray = Writer().run {
        header(id = 0, flags = 0, questions = 1, answers = 0, additional = 0)
        name(host)
        u16(TYPE_ANY)
        u16(CLASS_IN or UNICAST_RESPONSE)
        bytes()
    }

    /**
     * An authoritative answer: [host] is at [ipv4], and has no IPv6 address (an NSEC record, so
     * a client asking for AAAA doesn't wait for one). [ttl] 0 says goodbye. With [id] and
     * [legacyQuestion] it answers a one-shot query sent from a port other than 5353, which per
     * RFC 6762 §6.7 needs the query's id, its question repeated, and no cache-flush bit.
     */
    fun answer(
        host: String,
        ipv4: ByteArray,
        ttl: Int = HOST_TTL,
        id: Int = 0,
        legacyQuestion: Question? = null,
    ): ByteArray = Writer().run {
        val legacy = legacyQuestion != null
        val recordClass = if (legacy) CLASS_IN else CLASS_IN or CACHE_FLUSH
        val recordTtl = if (legacy) minOf(ttl, LEGACY_TTL) else ttl
        header(id = id, flags = FLAG_RESPONSE or FLAG_AUTHORITATIVE, questions = if (legacy) 1 else 0, answers = 1, additional = 1)
        if (legacyQuestion != null) {
            name(legacyQuestion.name)
            u16(legacyQuestion.type)
            u16(CLASS_IN)
        }
        // Answer: the A record.
        name(host)
        u16(TYPE_A)
        u16(recordClass)
        u32(recordTtl.toLong())
        u16(4)
        raw(ipv4)
        // Additional: NSEC listing A as the only type the name has.
        name(host)
        u16(TYPE_NSEC)
        u16(recordClass)
        u32(recordTtl.toLong())
        val next = encodeName(host)
        u16(next.size + 3)
        raw(next)
        raw(byteArrayOf(0, 1, 0x40)) // window 0, 1 byte of bitmap, bit 1 (type A) set
        bytes()
    }

    /** RFC 6762 §6.7: answers to legacy queries should not outlive 10 s. */
    private const val LEGACY_TTL = 10

    /** Whether [message] says someone else has [host] at another address. */
    fun conflictsWith(message: Message, host: String, ipv4: ByteArray): Boolean =
        message.isResponse && message.records.any {
            it.name.equals(host, ignoreCase = true) && it.type == TYPE_A && it.ttl > 0 && !it.data.contentEquals(ipv4)
        }

    /** Questions in [message] about [host] that this phone answers: A, AAAA (with NSEC) or ANY. */
    fun questionsFor(message: Message, host: String): List<Question> =
        if (message.isResponse) emptyList()
        else message.questions.filter {
            it.name.equals(host, ignoreCase = true) && (it.type == TYPE_A || it.type == TYPE_AAAA || it.type == TYPE_ANY)
        }

    private fun encodeName(host: String): ByteArray = Writer().run {
        name(host)
        bytes()
    }

    private class Writer {
        private val out = ByteArrayOutputStream()

        fun header(id: Int, flags: Int, questions: Int, answers: Int, additional: Int) {
            u16(id)
            u16(flags)
            u16(questions)
            u16(answers)
            u16(0)
            u16(additional)
        }

        fun name(host: String) {
            host.trimEnd('.').split('.').forEach { label ->
                val b = label.toByteArray(Charsets.UTF_8)
                require(b.size in 1..63) { "bad label in $host" }
                out.write(b.size)
                out.write(b)
            }
            out.write(0)
        }

        fun u16(v: Int) {
            out.write(v ushr 8 and 0xff)
            out.write(v and 0xff)
        }

        fun u32(v: Long) {
            u16((v ushr 16).toInt() and 0xffff)
            u16(v.toInt() and 0xffff)
        }

        fun raw(b: ByteArray) = out.write(b)

        fun bytes(): ByteArray = out.toByteArray()
    }

    private class Reader(private val buf: ByteArray, private val length: Int) {
        private var pos = 0

        private fun byte(at: Int): Int {
            if (at !in 0 until length) throw IndexOutOfBoundsException()
            return buf[at].toInt() and 0xff
        }

        fun u16(): Int = (byte(pos) shl 8 or byte(pos + 1)).also { pos += 2 }

        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        fun bytes(n: Int): ByteArray {
            if (n < 0 || pos + n > length) throw IndexOutOfBoundsException()
            return buf.copyOfRange(pos, pos + n).also { pos += n }
        }

        /** A name with RFC 1035 compression; pointers may only go backwards, so loops can't happen. */
        fun name(): String {
            val labels = mutableListOf<String>()
            var at = pos
            var jumped = false
            var guard = 0
            while (true) {
                val len = byte(at)
                when {
                    len == 0 -> {
                        if (!jumped) pos = at + 1
                        return labels.joinToString(".")
                    }
                    len and 0xc0 == 0xc0 -> {
                        val target = (len and 0x3f) shl 8 or byte(at + 1)
                        if (target >= at || ++guard > MAX_JUMPS) throw IllegalArgumentException("bad pointer")
                        if (!jumped) pos = at + 2
                        jumped = true
                        at = target
                    }
                    len and 0xc0 != 0 -> throw IllegalArgumentException("bad label")
                    else -> {
                        if (at + 1 + len > length) throw IndexOutOfBoundsException()
                        labels += String(buf, at + 1, len, Charsets.UTF_8)
                        at += 1 + len
                    }
                }
            }
        }

        private companion object {
            const val MAX_JUMPS = 32
        }
    }
}

/** Pure: null when [name] can be the phone's `.local` name, else why not. */
fun validateLocalName(name: String): String? = when {
    name.isEmpty() -> Strings.get(R.string.localname_error_empty)
    name.length > 63 -> Strings.get(R.string.localname_error_too_long)
    !name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' } -> Strings.get(R.string.localname_error_characters)
    name.startsWith('-') || name.endsWith('-') -> Strings.get(R.string.localname_error_dash)
    else -> null
}

/** Pure: the address computers use for [name]. */
fun localHost(name: String): String = "$name.local"
