package tn.loukious.facebookappadsremover.lite

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LiteDexFilesTest {
    @get:Rule val folder = TemporaryFolder()

    private val hashes = listOf("first", "second").map(::sha1)

    private fun sha1(text: String) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun zip(name: String, vararg dex: String): File = File(folder.root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { out ->
            dex.forEachIndexed { i, text ->
                out.putNextEntry(ZipEntry("classes${if (i == 0) "" else i + 1}.dex"))
                out.write(text.toByteArray())
            }
        }
    }

    private fun read() = LiteAdsHook.readDex(folder.root, hashes).map { String(it) }

    @Test fun `hashes come from the metadata`() {
        val metadata = """
            .superpack_files 1
            .superpack_extension spo
            secondary-1.dex bf425770575e34f54337aca078ce2aff7c90f465 secondary.dex01.Canary
            secondary-2.dex 3ff5d4e8e45a92dac2eebfb5da469690491cd7e2 secondary.dex02.Canary
        """.trimIndent()
        assertEquals(
            listOf("bf425770575e34f54337aca078ce2aff7c90f465", "3ff5d4e8e45a92dac2eebfb5da469690491cd7e2"),
            LiteAdsHook.dexHashes(metadata),
        )
    }

    @Test fun `separate files are read`() {
        File(folder.root, "prog-${hashes[0]}.dex").writeText("first")
        File(folder.root, "prog-${hashes[1]}.dex").writeText("second")
        assertEquals(listOf("first", "second"), read())
    }

    @Test fun `one archive is read`() {
        zip("z-1.zip", "first", "second")
        assertEquals(listOf("first", "second"), read())
    }

    @Test fun `an archive of another version is skipped`() {
        zip("z-1.zip", "first", "second").setLastModified(1_000_000)
        zip("z-2.zip", "other", "code")
        assertEquals(listOf("first", "second"), read())
    }

    @Test fun `nothing usable gives nothing`() {
        zip("z-2.zip", "other", "code")
        File(folder.root, "z-3.zip").writeText("broken")
        assertEquals(emptyList<String>(), read())
    }
}
