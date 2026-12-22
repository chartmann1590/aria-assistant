package com.aria.assistant.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class ModelCatalogTest {

    @Test
    fun modelUrlsArePinnedToExactRevisions() {
        // Regression guard for the Dec 2026 incident: resolve/main silently
        // served a re-exported model the bundled runtime could not load.
        assertFalse(ModelCatalog.E2B_URL.contains("resolve/main"))
        assertFalse(ModelCatalog.E4B_URL.contains("resolve/main"))
        assertTrue(ModelCatalog.E2B_URL.contains("c6a1202a829ddd234650c1adaebfa7215c935c8b"))
        assertTrue(ModelCatalog.E4B_URL.contains("b36a48015f01c40eb6f973fc4dd3b7e67d1f734e"))
    }

    @Test
    fun expectedSizesMatchPinnedFiles() {
        assertEquals(2_481_831_936L, ModelCatalog.expectedBytesFor(ModelCatalog.E2B_FILENAME))
        assertEquals(3_486_040_064L, ModelCatalog.expectedBytesFor(ModelCatalog.E4B_FILENAME))
        assertEquals(null, ModelCatalog.expectedBytesFor("something-else.litertlm"))
    }

    @Test
    fun usableModelFileRequiresExactSizeForKnownModels() {
        val exact = File.createTempFile("model-exact", ".bin")
        val wrongSize = File.createTempFile("model-wrong", ".bin")
        try {
            RandomAccessFile(exact, "rw").use { it.setLength(ModelCatalog.E2B_EXPECTED_BYTES) }
            // The pre-Dec-14 export's size: big, valid-looking, wrong file.
            RandomAccessFile(wrongSize, "rw").use { it.setLength(2_588_147_712L) }
            assertTrue(
                ModelDownloadManager.isUsableModelFile(exact, ModelCatalog.E2B_EXPECTED_BYTES)
            )
            assertFalse(
                ModelDownloadManager.isUsableModelFile(wrongSize, ModelCatalog.E2B_EXPECTED_BYTES)
            )
        } finally {
            exact.delete()
            wrongSize.delete()
        }
    }

    @Test
    fun usableModelFileFallsBackToSizeFloorForUnknownModels() {
        val small = File.createTempFile("model-small", ".bin")
        try {
            RandomAccessFile(small, "rw").use { it.setLength(123L) }
            assertFalse(ModelDownloadManager.isUsableModelFile(small, null))
        } finally {
            small.delete()
        }
    }
}
