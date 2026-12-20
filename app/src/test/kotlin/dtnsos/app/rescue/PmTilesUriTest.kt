package dtnsos.app.rescue

import dtnsos.app.rescue.providers.PmTilesPackProvider
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class PmTilesUriTest {

    @Test
    fun `buildPmTilesUri returns pmtiles file URI only for non-empty local files`(@TempDir tempDir: File) {
        val missing = File(tempDir, "missing.pmtiles")
        assertNull(PmTilesPackProvider.buildPmTilesUri(missing))

        val empty = File(tempDir, "empty.pmtiles").apply { createNewFile() }
        assertNull(PmTilesPackProvider.buildPmTilesUri(empty))

        val valid = File(tempDir, "region.pmtiles").apply { writeBytes(byteArrayOf(0x50, 0x4D, 0x54)) }
        val uri = PmTilesPackProvider.buildPmTilesUri(valid)
        assertTrue(uri != null && uri.startsWith("pmtiles://file://"), "URI must use pmtiles://file://, was $uri")
    }
}

