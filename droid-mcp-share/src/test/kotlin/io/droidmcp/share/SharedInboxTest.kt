package io.droidmcp.share

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.io.InputStream

class SharedInboxTest {

    @TempDir
    lateinit var base: File

    private var now = 1_800_000_000_000L
    private var free = 10L * 1024 * 1024 * 1024
    private val folder get() = File(base, "shared")
    private fun inbox() = SharedInbox(folder, { now }, { free })

    @Test
    fun `keeps text and files, newest first and in the order they were shared`() {
        val inbox = inbox()
        inbox.addText("https://example.com/članak", "A page", now)
        now += 1000
        inbox.addFile("a.jpg", "image/jpeg", now) { byteArrayOf(1, 2, 3).inputStream() }
        inbox.addFile("b.jpg", "image/jpeg", now) { byteArrayOf(4).inputStream() }

        // Another instance reads the same from disk.
        val items = inbox().list()
        assertThat(items.map { it.name }).containsExactly("a.jpg", "b.jpg", "A page").inOrder()
        assertThat(items[0].sizeBytes).isEqualTo(3)
        assertThat(items[0].preview).isNull()
        assertThat(inbox.content(items[0]).readBytes()).isEqualTo(byteArrayOf(1, 2, 3))
        assertThat(items[2].kind).isEqualTo(SharedItem.Kind.Text)
        assertThat(items[2].preview).isEqualTo("https://example.com/članak")
        assertThat(inbox.content(items[2]).readText()).isEqualTo("https://example.com/članak")
    }

    @Test
    fun `nothing stays of a copy that fails or is stopped`() {
        val inbox = inbox()
        val broken = object : InputStream() {
            private var left = 100_000
            override fun read(): Int = if (left-- > 0) 1 else throw IOException("gone")
        }
        assertThat(assertThrows<ShareException> { inbox.addFile("x", "a/b", now) { broken } }.problem).isEqualTo(ShareProblem.Unreadable)
        assertThat(assertThrows<ShareException> { inbox.addFile("x", "a/b", now) { null } }.problem).isEqualTo(ShareProblem.Unreadable)
        assertThat(assertThrows<ShareException> { inbox.addFile("x", "a/b", now) { throw SecurityException() } }.problem).isEqualTo(ShareProblem.Unreadable)
        assertThrows<IllegalStateException> { inbox.addFile("x", "a/b", now, onBytes = { error("stop") }) { ByteArray(10).inputStream() } }
        assertThat(inbox.list()).isEmpty()
        assertThat(folder.list()).isEmpty()
    }

    @Test
    fun `leaves room on the phone, whether or not the size was announced`() {
        val inbox = inbox()
        free = SharedInbox.KEEP_FREE_BYTES + 10
        var opened = false
        val announced = assertThrows<ShareException> {
            inbox.addFile("x", "a/b", now, expectedSize = 11) { opened = true; ByteArray(11).inputStream() }
        }
        assertThat(announced.problem).isEqualTo(ShareProblem.NoSpace)
        assertThat(opened).isFalse()
        assertThat(assertThrows<ShareException> { inbox.addFile("x", "a/b", now) { ByteArray(11).inputStream() } }.problem).isEqualTo(ShareProblem.NoSpace)
        assertThat(inbox.addFile("x", "a/b", now) { ByteArray(10).inputStream() }.sizeBytes).isEqualTo(10)
    }

    @Test
    fun `items go after a week, from the disk too`() {
        val inbox = inbox()
        inbox.addText("old", null, now)
        now += SharedInbox.KEEP_DAYS * 24 * 60 * 60 * 1000L
        inbox.addText("new", null, now)
        assertThat(inbox.list()).hasSize(2)
        now += 1
        inbox.deleteExpired()
        assertThat(folder.list()).hasLength(1)
        assertThat(inbox.list().map { it.preview }).containsExactly("new")
        assertThat(folder.list()).hasLength(1)
    }

    @Test
    fun `takes a limited number of items`() {
        val inbox = inbox()
        repeat(SharedInbox.MAX_ITEMS) { inbox.addText("$it", null, now) }
        assertThat(assertThrows<ShareException> { inbox.addText("more", null, now) }.problem).isEqualTo(ShareProblem.InboxFull)
        inbox.delete(listOf(inbox.list().first().id))
        inbox.addText("more", null, now)
    }

    @Test
    fun `delete takes only known ids, never a path, and tells the listeners`() {
        val inbox = inbox()
        val outside = File(base, "keep.txt").apply { writeText("x") }
        val item = inbox.addText("a", null, now)
        inbox.addText("b", null, now)
        val before = SharedInbox.changes.value
        assertThat(inbox.delete(listOf("../keep.txt", "..", ""))).isEqualTo(0)
        assertThat(SharedInbox.changes.value).isEqualTo(before)
        assertThat(inbox.delete(listOf(item.id))).isEqualTo(1)
        assertThat(SharedInbox.changes.value).isNotEqualTo(before)
        assertThat(inbox.find(item.id)).isNull()
        assertThat(inbox.clear()).isEqualTo(1)
        assertThat(outside.exists()).isTrue()
        assertThat(folder.list()).isEmpty()
    }
}
