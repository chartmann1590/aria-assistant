package com.aria.assistant.engine

import com.aria.assistant.engine.ModelCompatibility.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCompatibilityTest {

    private val gib = 1024L * 1024L * 1024L

    /** Gemma 4 E2B .litertlm as reported by the user: 2.6 GB on disk. */
    private val gemma4E2bBytes = 2_600_000_000L

    @Test
    fun `reporter device - 4 GB RAM with 2_6 GB model - is low end best effort`() {
        // Redmi A7 Pro class: 4 GB total RAM, 2.6 GB model.
        assertEquals(Tier.LOW_END, ModelCompatibility.tierFor(4 * gib, gemma4E2bBytes))
    }

    @Test
    fun `6 GB phone is supported`() {
        assertEquals(Tier.SUPPORTED, ModelCompatibility.tierFor(6 * gib, gemma4E2bBytes))
    }

    @Test
    fun `8 GB and 12 GB phones are supported`() {
        assertEquals(Tier.SUPPORTED, ModelCompatibility.tierFor(8 * gib, gemma4E2bBytes))
        assertEquals(Tier.SUPPORTED, ModelCompatibility.tierFor(12 * gib, gemma4E2bBytes))
    }

    @Test
    fun `exactly twice the model size in RAM is supported`() {
        assertEquals(
            Tier.SUPPORTED,
            ModelCompatibility.tierFor(
                ModelCompatibility.requiredRamBytes(gemma4E2bBytes),
                gemma4E2bBytes
            )
        )
    }

    @Test
    fun `RAM equal to the model size is the low end floor`() {
        assertEquals(Tier.LOW_END, ModelCompatibility.tierFor(gemma4E2bBytes, gemma4E2bBytes))
    }

    @Test
    fun `RAM below the model size itself is unsupported`() {
        assertEquals(Tier.UNSUPPORTED, ModelCompatibility.tierFor(gemma4E2bBytes - 1, gemma4E2bBytes))
        assertEquals(Tier.UNSUPPORTED, ModelCompatibility.tierFor(2 * gib, gemma4E2bBytes))
    }

    @Test
    fun `empty or missing model file is unsupported`() {
        assertEquals(Tier.UNSUPPORTED, ModelCompatibility.tierFor(12 * gib, 0L))
    }

    @Test
    fun `assess carries the measured values through`() {
        val assessment = ModelCompatibility.assess(4 * gib, gemma4E2bBytes)
        assertEquals(Tier.LOW_END, assessment.tier)
        assertEquals(4 * gib, assessment.totalRamBytes)
        assertEquals(gemma4E2bBytes, assessment.modelBytes)
    }

    @Test
    fun `low end warning states the device memory and the best-effort terms`() {
        val message = ModelCompatibility.lowEndWarningMessage(gemma4E2bBytes, 4 * gib)
        assertTrue(message.contains("4 GB"))
        assertTrue(message.contains("best-effort"))
        assertTrue(message.contains("low-memory CPU mode"))
    }

    @Test
    fun `incompatible message explains the RAM shortfall`() {
        val message = ModelCompatibility.incompatibleMessage(gemma4E2bBytes, 2 * gib)
        assertTrue(message.contains("can't run Gemma 4"))
        assertTrue(message.contains("2 GB"))
    }

    @Test
    fun `required RAM is twice the model size`() {
        assertEquals(gemma4E2bBytes * 2, ModelCompatibility.requiredRamBytes(gemma4E2bBytes))
    }
}
