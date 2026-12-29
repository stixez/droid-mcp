package io.droidmcp.files

import android.os.Environment
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlin.random.Random

/** Folders and several files as one zip. */
class ZipDownloadTest {

    private lateinit var base: File
    private lateinit var root: File

    @BeforeEach
    fun setUp() {
        base = Files.createTempDirectory("files-zip").toFile().canonicalFile
        root = File(base, "sdcard").apply { mkdirs() }
        mockkStatic(Environment::class)
        every { Environment.getExternalStorageDirectory() } returns root
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        base.deleteRecursively()
    }

    private fun file(path: String, content: ByteArray = path.toByteArray()) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(content)
    }

    private fun ready(vararg files: File) = planZip(files.map { it.path }) as ZipPlan.Ready

    private fun refused(vararg files: File) = (planZip(files.map { it.path }) as ZipPlan.Refused).reason

    /** Read the way streaming unpackers do, from front to back. */
    private fun unzip(bytes: ByteArray): Map<String, ByteArray> = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
    }

    @Test
    fun `the size is exact, and both kinds of reader get the same files back`() {
        val contents = mapOf(
            "empty.txt" to 0, "one.bin" to 1, "block.bin" to 65_535, "over.bin" to 65_536, "slike/žaba 🐸.jpg" to 200_001,
        ).mapValues { Random(it.value).nextBytes(it.value) }
        val zip = ZipStream(contents.map { (name, bytes) -> ZipStream.Entry(name, bytes.size.toLong(), 1_767_000_000_000) { bytes.inputStream() } })
        val bytes = zip.open().readBytes()
        assertThat(bytes.size.toLong()).isEqualTo(zip.size)
        val streamed = unzip(bytes)
        assertThat(streamed.keys).containsExactlyElementsIn(contents.keys).inOrder()
        val saved = File(base, "x.zip").apply { writeBytes(bytes) }
        ZipFile(saved).use { file ->
            contents.forEach { (name, content) ->
                assertThat(streamed.getValue(name)).isEqualTo(content)
                assertThat(file.getInputStream(file.getEntry(name)).readBytes()).isEqualTo(content)
            }
        }
        // A resumed download makes it again and skips the start: both have to be the same bytes.
        assertThat(zip.open().apply { skip(70_000) }.readBytes()).isEqualTo(bytes.copyOfRange(70_000, bytes.size))
    }

    @Test
    fun `a file that got shorter breaks the zip off`() {
        val zip = ZipStream(listOf(ZipStream.Entry("a", 10, 0) { ByteArray(5).inputStream() }))
        assertThrows<java.io.IOException> { zip.open().readBytes() }
    }

    @Test
    fun `closing early opens no further files`() {
        var opened = 0
        var closed = 0
        val zip = ZipStream(List(50) {
            ZipStream.Entry("$it", 100, 0) {
                opened++
                object : java.io.FilterInputStream(ByteArray(100).inputStream()) {
                    override fun close() { closed++ }
                }
            }
        })
        val stream = zip.open()
        // Into the second file.
        assertThat(java.io.DataInputStream(stream).run { readFully(ByteArray(200)); true }).isTrue()
        stream.close()
        assertThat(opened).isEqualTo(2)
        assertThat(closed).isEqualTo(2)
        assertThrows<java.io.IOException> { stream.read() }
    }

    @Test
    fun `a path that ends in dots doesn't lead out of the zip`() {
        file("Download/a.txt")
        val up = File(root, "Download/..")
        val plan = ready(up)
        assertThat(plan.name).isEqualTo("sdcard.zip")
        assertThat(plan.hasFolder).isTrue()
        assertThat(unzip(plan.zip.open().readBytes()).keys).containsExactly("sdcard/Download/a.txt")
        assertThat(unzip(ready(File(root, "Download/.")).zip.open().readBytes()).keys).containsExactly("Download/a.txt")
        assertThat(ready(File(root, "Download/a.txt")).hasFolder).isFalse()
    }

    @Test
    fun `a folder keeps its structure, without hidden files`() {
        file("DCIM/Camera/a.jpg")
        file("DCIM/Camera/trip/b.jpg")
        file("DCIM/Camera/.thumbnails/c.jpg")
        file("DCIM/Camera/.nomedia")
        val plan = ready(File(root, "DCIM/Camera"))
        assertThat(plan.name).isEqualTo("Camera.zip")
        assertThat(plan.fileCount).isEqualTo(2)
        assertThat(unzip(plan.zip.open().readBytes()).keys).containsExactly("Camera/a.jpg", "Camera/trip/b.jpg")
    }

    @Test
    fun `several files of the same name all fit`() {
        val plan = ready(file("a/x.pdf"), file("b/x.pdf"), file("c/X.pdf"), file("d/x"), file("e/x/y.txt").parentFile!!)
        assertThat(plan.name).isEqualTo("phone-files.zip")
        val files = unzip(plan.zip.open().readBytes())
        assertThat(files.keys).containsExactly("x.pdf", "x (2).pdf", "X (3).pdf", "x", "x (2)/y.txt")
        assertThat(String(files.getValue("x (2).pdf"))).isEqualTo("b/x.pdf")
    }

    @Test
    fun `refuses what read_file would, and other apps' data`() {
        File(base, "private.txt").writeText("secret")
        val fine = file("Download/a.txt")
        file("Android/data/com.x/secret.txt")
        assertThat(refused(fine, File(base, "private.txt"))).contains("Access denied")
        assertThat(refused(base)).contains("Access denied")
        assertThat(refused(File(root, "Download/../../private.txt"))).contains("Access denied")
        assertThat(refused(fine, File(root, "none.txt"))).contains("not found")
        assertThat(refused(File(root, "Android/data"))).contains("Android/")
        assertThat(refused(File(root, "empty").apply { mkdirs() })).contains("No files")
        assertThat(unzip(ready(root).zip.open().readBytes()).keys).containsExactly("sdcard/Download/a.txt")
    }

    @Test
    fun `links in a folder aren't followed`() {
        File(base, "private").mkdirs()
        File(base, "private/secret.txt").writeText("secret")
        file("Download/a.txt")
        val linked = runCatching { Files.createSymbolicLink(File(root, "Download/out").toPath(), File(base, "private").toPath()) }
        org.junit.jupiter.api.Assumptions.assumeTrue(linked.isSuccess)
        assertThat(unzip(ready(File(root, "Download")).zip.open().readBytes()).keys).containsExactly("Download/a.txt")
    }

    @Test
    fun `a file changed since then stops the download before it starts`() {
        val first = file("a.txt")
        val plan = ready(first, file("b.txt"))
        plan.check()
        first.writeText("something longer than before")
        assertThat(assertThrows<IllegalStateException> { plan.check() }.message).contains("changed")
        first.delete()
        assertThat(assertThrows<IllegalStateException> { plan.check() }.message).contains("not found")
    }
}
