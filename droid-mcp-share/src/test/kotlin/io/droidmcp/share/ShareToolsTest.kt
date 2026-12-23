package io.droidmcp.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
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
            every { getStringExtra(any()) } returns null
        }
        every { IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) } returns ArrayList(refused + gallery)

        val progress = mutableListOf<ShareProgress>()
        val result = ShareReceiver(context, inbox).receive(intent) { progress += it }

        assertThat(result.failed).isEqualTo(List(4) { ShareProblem.Unreadable })
        assertThat(result.saved.single().name).isEqualTo("shared.png")
        assertThat(progress.last()).isEqualTo(ShareProgress(4, 5, "shared.png", 2, null))
        verify(exactly = 1) { resolver.openInputStream(any()) }
        verify { resolver.openInputStream(gallery) }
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
        assertThat(ShareReceiver.fileName("../../etc/pass:wd", null)).isEqualTo("pass_wd")
        assertThat(ShareReceiver.fileName("..", "txt")).isEqualTo("shared.txt")
        assertThat(ShareReceiver.fileName(null, "jpg")).isEqualTo("shared.jpg")
        assertThat(ShareReceiver.fileName("photo", "jpg")).isEqualTo("photo.jpg")
        assertThat(ShareReceiver.fileName("Račun 12.pdf", "pdf")).isEqualTo("Račun 12.pdf")
        val long = ShareReceiver.fileName("x".repeat(300) + ".pdf", "pdf")
        assertThat(long).hasLength(ShareReceiver.MAX_NAME_LENGTH)
        assertThat(long).endsWith("x.pdf")
    }
}
