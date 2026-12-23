package io.droidmcp.files

import android.os.Environment
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.nio.file.Files

/** The link tools' own checks, and what an upload leaves on disk. The links themselves are tested in core. */
class TransferLinkToolsTest {

    private lateinit var base: File
    private lateinit var download: File

    @BeforeEach
    fun setUp() {
        base = Files.createTempDirectory("files-links").toFile().canonicalFile
        val root = File(base, "sdcard")
        download = File(root, "Download").apply { mkdirs() }
        File(base, "private.txt").writeText("secret")
        mockkStatic(Environment::class)
        every { Environment.getExternalStorageDirectory() } returns root
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        base.deleteRecursively()
    }

    private suspend fun downloadError(path: String) = CreateDownloadLinkTool().execute(mapOf("path" to path)).errorMessage.orEmpty()

    private suspend fun uploadError(path: String, vararg more: Pair<String, Any>) =
        CreateUploadLinkTool().execute(mapOf("path" to path, *more)).errorMessage.orEmpty()

    @Test
    fun `download refuses what read_file would`() = runTest {
        assertThat(downloadError(File(base, "private.txt").path)).contains("Access denied")
        assertThat(downloadError(File(download, "../../private.txt").path)).contains("Access denied")
        assertThat(downloadError(download.path)).contains("directory")
        assertThat(downloadError(File(download, "none.pdf").path)).contains("not found")
    }

    @Test
    fun `upload refuses what write_file would`() = runTest {
        val existing = File(download, "a.pdf").apply { writeText("old") }
        assertThat(uploadError(File(base, "x.pdf").path)).contains("Access denied")
        assertThat(uploadError(File(download.parentFile, "Android/data/x.pdf").path, "create_dirs" to true)).contains("Android/")
        assertThat(uploadError(existing.path)).contains("already exists")
        assertThat(uploadError(download.path)).contains("directory")
        assertThat(uploadError(File(download, "new/x.pdf").path)).contains("create_dirs")
        // Allowed, but there is no HTTP client here to give a link to.
        assertThat(uploadError(File(download, "x.pdf").path)).contains("HTTP")
        assertThat(uploadError(existing.path, "overwrite" to true)).contains("HTTP")
    }

    private fun FileUploadTarget.send(text: String) = write(text.toByteArray(), text.length)

    @Test
    fun `an upload appears only once it is complete`() {
        val file = File(download, "sub/a.bin")
        val target = FileUploadTarget(file, overwrite = false)
        target.send("hello")
        assertThat(file.exists()).isFalse()
        assertThat(target.commit()).isEqualTo(mapOf("path" to file.path, "size_bytes" to 5L, "created" to true))
        assertThat(file.readText()).isEqualTo("hello")
        assertThat(file.parentFile!!.list()).asList().containsExactly("a.bin")
    }

    @Test
    fun `a broken upload keeps the old file and leaves nothing else`() {
        val file = File(download, "a.bin").apply { writeText("old") }
        FileUploadTarget(file, overwrite = true).apply { send("new") }.abort()
        assertThat(file.readText()).isEqualTo("old")
        assertThat(download.list()).asList().containsExactly("a.bin")
    }

    @Test
    fun `leftovers of a killed app go with the next upload, and nothing else does`() {
        fun file(name: String, ageHours: Int) = File(download, name).apply {
            writeText("x")
            setLastModified(System.currentTimeMillis() - ageHours * 3_600_000L)
        }
        val id = "0f8fad5b-d9cb-469f-a165-70867728950e"
        file(".droid-mcp-$id-a.bin", 2)
        file(".droid-mcp-$id-running.bin", 0)
        file(".droid-mcp-notes", 2)
        file("old.bin", 2)
        FileUploadTarget(File(download, "new.bin"), overwrite = false).apply { send("new") }.commit()
        assertThat(download.list()).asList().containsExactly(".droid-mcp-$id-running.bin", ".droid-mcp-notes", "old.bin", "new.bin")
    }

    @Test
    fun `overwrite replaces, and without it a file that appeared meanwhile stays`() {
        val file = File(download, "a.bin").apply { writeText("old") }
        assertThat(FileUploadTarget(file, overwrite = true).apply { send("new") }.commit()["created"]).isEqualTo(false)
        assertThat(file.readText()).isEqualTo("new")

        val late = FileUploadTarget(file, overwrite = false).apply { send("other") }
        val refused = assertThrows<IllegalStateException> { late.commit() }
        late.abort()
        assertThat(refused.message).contains("already exists")
        assertThat(file.readText()).isEqualTo("new")
        assertThat(download.list()).asList().containsExactly("a.bin")
    }

    @Test
    fun `a file name can't smuggle a command into the curl line`() {
        assertThat(shellSafe("a'; rm -rf ~; '\$(x)`y`.pdf")).doesNotContainMatch("['\$`;()]")
        assertThat(shellSafe("Račun 2026-12.pdf")).isEqualTo("Račun 2026-12.pdf")
    }
}
