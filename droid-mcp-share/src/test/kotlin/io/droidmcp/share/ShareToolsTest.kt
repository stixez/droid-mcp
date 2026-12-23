package io.droidmcp.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.core.content.IntentCompat
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class ShareToolsTest {

    @TempDir
    lateinit var base: File

    private val inbox by lazy { SharedInbox(File(base, "shared"), { 1_800_000_000_000L }, { Long.MAX_VALUE }) }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `lists what was shared and gets a text`() = runTest {
        inbox.addText("https://example.com", "Example", 1_800_000_000_000L)
        val listed = ListSharedItemsTool { inbox }.execute(emptyMap()).data!!
        assertThat(listed["total"]).isEqualTo(1)
        val item = (listed["items"] as List<*>).single() as Map<*, *>
        assertThat(item["kind"]).isEqualTo("text")
        assertThat(item["preview"]).isEqualTo("https://example.com")

        val got = GetSharedItemTool { inbox }.execute(mapOf("id" to item["id"]!!)).data!!
        assertThat(got).containsAtLeast("text", "https://example.com", "text_truncated", false, "name", "Example")
        assertThat(got).doesNotContainKey("path")
    }

    @Test
    fun `a text file comes as text and a file, and a long text says it was cut`() = runTest {
        val long = "é".repeat(GetSharedItemTool.MAX_TEXT + 5)
        val file = inbox.addFile("notes.md", "text/markdown", 1_800_000_000_000L) { long.byteInputStream() }
        val got = GetSharedItemTool { inbox }.execute(mapOf("id" to file.id)).data!!
        assertThat(got["text"]).isEqualTo("é".repeat(GetSharedItemTool.MAX_TEXT))
        assertThat(got["text_truncated"]).isEqualTo(true)
        // Without an HTTP client there's no address to give.
        assertThat(File(got["path"] as String).readText()).isEqualTo(long)
    }

    @Test
    fun `a cut never splits an emoji`() {
        val file = File(base, "t").apply { writeText("a".repeat(GetSharedItemTool.MAX_TEXT - 1) + "\uD83D\uDE00") }
        assertThat(GetSharedItemTool.readText(file)).isEqualTo("a".repeat(GetSharedItemTool.MAX_TEXT - 1) to true)
    }

    @Test
    fun `unknown ids are errors`() = runTest {
        assertThat(GetSharedItemTool { inbox }.execute(mapOf("id" to "../x")).isSuccess).isFalse()
        assertThat(DeleteSharedItemsTool { inbox }.execute(mapOf("ids" to listOf("nope"))).isSuccess).isFalse()
        assertThat(DeleteSharedItemsTool { inbox }.execute(emptyMap()).isSuccess).isFalse()
        val item = inbox.addText("a", null, 1_800_000_000_000L)
        assertThat(DeleteSharedItemsTool { inbox }.execute(mapOf("ids" to listOf(item.id))).data).isEqualTo(mapOf("deleted" to 1, "remaining" to 0))
    }

    @Test
    fun `reads other apps' files, but no paths and nothing of the app's own`() = runTest {
        val resolver = mockk<ContentResolver> {
            every { query(any(), any(), any(), any(), any()) } returns null
            every { getType(any()) } returns "image/png"
            every { openInputStream(any()) } answers { byteArrayOf(1, 2).inputStream() }
        }
        val context = mockk<Context> {
            every { contentResolver } returns resolver
            every { packageName } returns "io.example.host"
            every { packageManager.resolveContentProvider("io.example.host.files", 0) } returns ProviderInfo().apply { packageName = "io.example.host" }
            every { packageManager.resolveContentProvider("com.gallery", 0) } returns null
            every { checkCallingOrSelfUriPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED
        }
        mockkStatic(MimeTypeMap::class)
        every { MimeTypeMap.getSingleton().getExtensionFromMimeType("image/png") } returns "png"
        val gallery = uri("content", "com.gallery")
        val refused = listOf(uri("file", null), uri("content", "io.example.host.files"), uri("content", "0@io.example.host.files"), uri("http", "x"))
        mockkStatic(IntentCompat::class)
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_SEND_MULTIPLE
            every { type } returns "image/*"
            every { clipData } returns null
            every { getCharSequenceArrayListExtra(any()) } returns null
            every { getCharSequenceExtra(any()) } returns null
            every { getStringExtra(any()) } returns null
        }
        every { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) } returns ArrayList(refused + gallery)

        val progress = mutableListOf<ShareProgress>()
        val result = ShareReceiver(context, inbox).receive(intent) { progress += it }

        assertThat(result.failed).isEqualTo(List(4) { ShareProblem.Unreadable })
        val name = result.saved.single().name
        assertThat(name).matches("shared-\\d{8}-\\d{6}-5\\.png")
        assertThat(progress.last()).isEqualTo(ShareProgress(4, 5, name, 2, null))
        verify(exactly = 1) { resolver.openInputStream(any()) }
        verify { resolver.openInputStream(gallery) }

        // Without access from the sender it's up to the user, and refused when nobody asks.
        every { context.checkCallingOrSelfUriPermission(any(), any()) } returns PackageManager.PERMISSION_DENIED
        val asked = mutableListOf<List<String>>()
        val receiver = ShareReceiver(context, inbox)
        assertThat(receiver.receive(intent).failed).isEqualTo(List(4) { ShareProblem.Unreadable } + ShareProblem.NotConfirmed)
        assertThat(receiver.receive(intent, confirm = { asked += it; false }).saved).isEmpty()
        verify(exactly = 1) { resolver.openInputStream(any()) }
        assertThat(receiver.receive(intent, confirm = { asked += it; true }).saved).hasSize(1)
        assertThat(asked).containsExactly(listOf("com.gallery"), listOf("com.gallery"))
    }

    @Test
    fun `lists with the wrong things in them are ignored, and one text for several files is kept`() {
        mockkStatic(IntentCompat::class)
        val intent = mockk<Intent>(relaxed = true) {
            every { action } returns Intent.ACTION_SEND_MULTIPLE
            every { clipData } returns null
            every { getCharSequenceExtra(Intent.EXTRA_TEXT) } returns "receipts for March"
            every { getStringExtra(any()) } returns null
        }
        val photo = mockk<Uri>()
        @Suppress("UNCHECKED_CAST")
        every { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) } returns
            (arrayListOf<Any>("/sdcard/a.jpg", photo) as ArrayList<Uri>)
        @Suppress("UNCHECKED_CAST")
        every { intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT) } returns (arrayListOf<Any>(1, 2) as ArrayList<CharSequence>)
        val content = SharedContent.of(intent)
        assertThat(content.uris).containsExactly(photo)
        assertThat(content.texts).containsExactly("receipts for March")
    }

    @Test
    fun `files with the same name are saved under different ones`() {
        fun item(id: String, name: String?) = SharedItem(id, SharedItem.Kind.File, name, "a/b", 1, 1, null)
        val all = listOf(item("1", "Photo (1).jpg"), item("2", "photo [1].jpg"), item("3", "other.jpg"), item("4", null))
        assertThat(all.map { GetSharedItemTool.downloadName(it, all) }).containsExactly("Photo (1)-1.jpg", "photo [1]-2.jpg", "other.jpg", "4").inOrder()
    }

    private fun uri(scheme: String, authority: String?): Uri = mockk {
        every { this@mockk.scheme } returns scheme
        every { this@mockk.authority } returns authority
    }

    @Test
    fun `a share is taken without blanks and repeats, up to its limit`() {
        val a = mockk<Uri>()
        val content = SharedContent.of(listOf("x", " ", "x"), listOf(a, a) + List(SharedContent.MAX_PER_SHARE) { mockk<Uri>() }, "  ")
        assertThat(content.texts).containsExactly("x")
        assertThat(content.uris).hasSize(SharedContent.MAX_PER_SHARE - 1)
        assertThat(content.dropped).isEqualTo(2)
        assertThat(content.title).isNull()
    }

    @Test
    fun `file names are made safe and keep their extension`() {
        assertThat(ShareReceiver.fileName("../../etc/pass:wd", null, "unnamed")).isEqualTo("pass_wd")
        assertThat(ShareReceiver.fileName("..", "txt", "unnamed")).isEqualTo("unnamed.txt")
        assertThat(ShareReceiver.fileName(null, "jpg", "unnamed")).isEqualTo("unnamed.jpg")
        assertThat(ShareReceiver.fileName("photo", "jpg", "unnamed")).isEqualTo("photo.jpg")
        assertThat(ShareReceiver.fileName("Račun 12.pdf", "pdf", "unnamed")).isEqualTo("Račun 12.pdf")
        val long = ShareReceiver.fileName("x".repeat(300) + ".pdf", "pdf", "unnamed")
        assertThat(long).hasLength(ShareReceiver.MAX_NAME_LENGTH)
        assertThat(long).endsWith("x.pdf")
    }
}
