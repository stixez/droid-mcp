package io.droidmcp.files

import android.content.Context
import android.os.Environment
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/** What is checked before Android's PDF renderer, which unit tests don't have, gets the file. */
class ViewPdfToolTest {

    private lateinit var base: File
    private lateinit var download: File

    @BeforeEach
    fun setUp() {
        base = Files.createTempDirectory("files-pdf").toFile().canonicalFile
        download = File(base, "sdcard/Download").apply { mkdirs() }
        File(base, "private.pdf").writeText("%PDF-1.7")
        mockkStatic(Environment::class)
        every { Environment.getExternalStorageDirectory() } returns File(base, "sdcard")
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        base.deleteRecursively()
    }

    private suspend fun error(path: String, vararg more: Pair<String, Any>) =
        ViewPdfTool().execute(mapOf("path" to path, *more)).errorMessage.orEmpty()

    @Test
    fun `refuses what read_file would, and files that are not PDFs`() = runTest {
        assertThat(error(File(base, "private.pdf").path)).contains("Access denied")
        assertThat(error(File(download, "../../private.pdf").path)).contains("Access denied")
        assertThat(error(File(download, "none.pdf").path)).startsWith("File does not exist")
        assertThat(error(download.path)).startsWith("Path is not a file")
        val renamed = File(download, "notes.pdf").apply { writeText("just text") }
        assertThat(error(renamed.path)).startsWith("Not a PDF")
        assertThat(error(File(download, "empty.pdf").apply { createNewFile() }.path)).startsWith("Not a PDF")
    }

    @Test
    fun `page counts from 1`() = runTest {
        val pdf = File(download, "a.pdf").apply { writeText("%PDF-1.7") }
        assertThat(error(pdf.path, "page" to 0)).isEqualTo("page must be 1 or more")
        assertThat(error(pdf.path, "page" to "last")).isEqualTo("page must be a whole number")
    }

    @Test
    fun `a PDF is known by its content, not its name`() {
        assertThat(ViewPdfTool.isPdf(File(download, "bill").apply { writeText("%PDF-1.4\n...") })).isTrue()
        assertThat(ViewPdfTool.isPdf(File(download, "scan.pdf").apply { writeText("\uFEFF\n\n%PDF-1.4") })).isTrue()
        assertThat(ViewPdfTool.isPdf(File(download, "late.pdf").apply { writeText(" ".repeat(5000) + "%PDF-1.4") })).isFalse()
    }

    @Test
    fun `a page fills the asked size, whatever its shape`() {
        assertThat(ViewPdfTool.size(595, 842, 1600)).isEqualTo(1131 to 1600)
        assertThat(ViewPdfTool.size(842, 595, 1600)).isEqualTo(1600 to 1131)
        assertThat(ViewPdfTool.size(3000, 1500, 600)).isEqualTo(600 to 300)
        assertThat(ViewPdfTool.size(1, 10_000, 64)).isEqualTo(1 to 64)
        assertThat(ViewPdfTool.size(0, 0, 64)).isEqualTo(1 to 1)
    }

    @Test
    fun `read_file points to view_pdf`() = runTest {
        val pdf = File(download, "a.pdf").apply { writeBytes("%PDF-1.7\n".toByteArray() + byteArrayOf(0, 1, 2)) }
        val textual = File(download, "b.pdf").apply { writeText("%PDF-1.7\n1 0 obj") }
        val read = ReadFileTool(mockk<Context>(relaxed = true))
        listOf(pdf, textual).forEach {
            assertThat(read.execute(mapOf("path" to it.path)).errorMessage).contains("view_pdf")
        }
    }
}
