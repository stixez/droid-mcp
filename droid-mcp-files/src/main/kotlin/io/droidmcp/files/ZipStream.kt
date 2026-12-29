package io.droidmcp.files

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.zip.CRC32

/**
 * A zip made while it's read, whose exact size is known beforehand, as a download needs: that's
 * what lets the client see a cut-off file and resume it. The contents aren't compressed (photos,
 * videos and PDFs hardly get smaller), but written as "stored" deflate blocks rather than with the
 * STORED method, which needs each file's checksum in front of it, so every file would be read twice.
 *
 * No Zip64, so [size] must stay at or below [MAX_SIZE], with at most [MAX_ENTRIES] files.
 */
internal class ZipStream(private val entries: List<Entry>) {

    /** One file. [open] is called when its turn comes, and has to deliver exactly [size] bytes. */
    class Entry(val name: String, val size: Long, val modified: Long, val open: () -> InputStream)

    val size: Long = END_BYTES + entries.sumOf {
        val name = it.name.toByteArray().size
        LOCAL_BYTES + name + it.size + blocks(it.size) * BLOCK_HEADER_BYTES + DESCRIPTOR_BYTES + CENTRAL_BYTES + name
    }

    fun open(): InputStream {
        val parts = sequence {
            val directory = LittleEndian()
            var offset = 0L
            for (entry in entries) {
                val header = localHeader(entry)
                yield(header.inputStream())
                val content = StoredBlocks(entry)
                yield(content)
                val packed = entry.size + blocks(entry.size) * BLOCK_HEADER_BYTES
                // Read only now that the content went out, so the checksum is complete.
                yield(LittleEndian().int(0x08074b50).int(content.crc.value).int(packed).int(entry.size).bytes().inputStream())
                directory.central(entry, content.crc.value, packed, offset)
                offset += header.size + packed + DESCRIPTOR_BYTES
            }
            val list = directory.bytes()
            yield(list.inputStream())
            yield(
                LittleEndian().int(0x06054b50).short(0).short(0).short(entries.size).short(entries.size)
                    .int(list.size.toLong()).int(offset).short(0).bytes().inputStream(),
            )
        }
        return Joined(parts.iterator())
    }

    /**
     * [parts] one after the other, each made when its turn comes. Unlike `SequenceInputStream`,
     * closing it early doesn't go through all the parts that are left.
     */
    private class Joined(private val parts: Iterator<InputStream>) : InputStream() {
        private var current: InputStream? = null
        private var closed = false

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("Stream closed")
            if (len == 0) return 0
            while (true) {
                val part = current ?: (if (parts.hasNext()) parts.next() else return -1).also { current = it }
                val count = part.read(buffer, off, len)
                if (count >= 0) return count
                part.close()
                current = null
            }
        }

        override fun close() {
            closed = true
            current?.close()
            current = null
        }
    }

    private fun localHeader(entry: Entry): ByteArray {
        val name = entry.name.toByteArray()
        return LittleEndian().int(0x04034b50).short(VERSION).short(FLAGS).short(DEFLATED).time(entry.modified)
            // Checksum and sizes follow the content.
            .int(0).int(0).int(0).short(name.size).short(0).raw(name).bytes()
    }

    private fun LittleEndian.central(entry: Entry, crc: Long, packed: Long, offset: Long) {
        val name = entry.name.toByteArray()
        int(0x02014b50).short(VERSION).short(VERSION).short(FLAGS).short(DEFLATED).time(entry.modified)
            .int(crc).int(packed).int(entry.size).short(name.size).short(0).short(0).short(0).short(0).int(0).int(offset).raw(name)
    }

    /** The file of [entry] in deflate's uncompressed blocks: a 5-byte header, then up to 65535 bytes. */
    private class StoredBlocks(private val entry: Entry) : InputStream() {
        val crc = CRC32()
        private var file: InputStream? = null
        private var fileLeft = entry.size
        private var blockLeft = 0
        private var header = ByteArray(0)
        private var headerAt = 0
        private var lastBlockStarted = false

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }

        override fun read(buffer: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (headerAt == header.size && blockLeft == 0) {
                if (lastBlockStarted) return -1
                startBlock()
            }
            if (headerAt < header.size) {
                val count = minOf(len, header.size - headerAt)
                header.copyInto(buffer, off, headerAt, headerAt + count)
                headerAt += count
                return count
            }
            val source = file ?: entry.open().also { file = it }
            val count = source.read(buffer, off, minOf(len, blockLeft))
            if (count < 0) throw IOException("${entry.name} got shorter while it was being sent")
            crc.update(buffer, off, count)
            blockLeft -= count
            fileLeft -= count
            return count
        }

        private fun startBlock() {
            blockLeft = minOf(fileLeft, MAX_BLOCK).toInt()
            lastBlockStarted = fileLeft <= MAX_BLOCK
            header = LittleEndian().byte(if (lastBlockStarted) 1 else 0).short(blockLeft).short(blockLeft.inv()).bytes()
            headerAt = 0
        }

        override fun close() {
            file?.close()
        }
    }

    private class LittleEndian {
        private val out = ByteArrayOutputStream()
        fun byte(value: Int) = apply { out.write(value) }
        fun short(value: Int) = byte(value).byte(value shr 8)
        fun int(value: Long) = short(value.toInt()).short((value shr 16).toInt())
        fun raw(value: ByteArray) = apply { out.write(value, 0, value.size) }
        fun bytes(): ByteArray = out.toByteArray()

        /** The DOS format: local time, even seconds, from 1980 on. */
        fun time(millis: Long): LittleEndian {
            val t = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
            if (t.year !in 1980..2107) return short(0).short(1 shl 5 or 1)
            return short(t.hour shl 11 or (t.minute shl 5) or (t.second / 2)).short(t.year - 1980 shl 9 or (t.monthValue shl 5) or t.dayOfMonth)
        }
    }

    companion object {
        /** Offsets and sizes in a plain zip have 32 bits. */
        const val MAX_SIZE = 0xFFFFFFFEL
        const val MAX_ENTRIES = 5000

        private const val MAX_BLOCK = 65_535L
        private const val VERSION = 20
        private const val DEFLATED = 8

        /** Sizes after the content (bit 3), names in UTF-8 (bit 11). */
        private const val FLAGS = 0x0808
        private const val LOCAL_BYTES = 30
        private const val CENTRAL_BYTES = 46
        private const val DESCRIPTOR_BYTES = 16
        private const val END_BYTES = 22L
        private const val BLOCK_HEADER_BYTES = 5

        /** An empty file still takes one, empty, block. */
        private fun blocks(size: Long): Long = ((size + MAX_BLOCK - 1) / MAX_BLOCK).coerceAtLeast(1)
    }
}
