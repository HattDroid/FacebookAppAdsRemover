package tn.loukious.facebookappadsremover.lite

import org.junit.Assert.assertEquals
import org.junit.Test

class LiteDexFilesTest {
    @Test fun `unpacked file names come from the hashes in the metadata`() {
        val metadata = """
            .superpack_files 1
            .superpack_extension spo
            secondary-1.dex bf425770575e34f54337aca078ce2aff7c90f465 secondary.dex01.Canary
            secondary-2.dex 3ff5d4e8e45a92dac2eebfb5da469690491cd7e2 secondary.dex02.Canary
        """.trimIndent()
        assertEquals(
            listOf(
                "prog-bf425770575e34f54337aca078ce2aff7c90f465.dex",
                "prog-3ff5d4e8e45a92dac2eebfb5da469690491cd7e2.dex",
            ),
            LiteAdsHook.dexFileNames(metadata),
        )
    }
}
