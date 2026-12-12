package com.aria.assistant.engine

/**
 * Preflight compatibility assessment that runs BEFORE any native model load.
 *
 * Loading a .litertlm model maps the weights into memory and the LiteRT-LM
 * runtime needs headroom on top of that for its KV cache, compute buffers and
 * the app itself. Devices are sorted into tiers by total RAM vs model size:
 *
 * - [Tier.SUPPORTED]: total RAM >= 2× the model size. Normal GPU→CPU load.
 * - [Tier.LOW_END]: total RAM >= the model size itself, but < 2×. The model
 *   might fit, but there is little headroom — loading is best-effort only:
 *   the user must explicitly accept a warning/disclaimer first, and the load
 *   then runs CPU-only with a reduced context (see LitertLmEngine). This is
 *   the reporter's case: a 4 GB phone (Redmi A7 Pro) with the 2.6 GB model.
 * - [Tier.UNSUPPORTED]: total RAM < the model file size. The weights alone
 *   cannot fit in memory; loading is not attempted at all and the user gets
 *   a clear explanation instead of a silent crash.
 */
object ModelCompatibility {

    enum class Tier { SUPPORTED, LOW_END, UNSUPPORTED }

    data class Assessment(
        val tier: Tier,
        val totalRamBytes: Long,
        val modelBytes: Long
    )

    /** RAM a device needs for the full, normal (GPU-capable) experience. */
    const val SUPPORTED_RAM_MULTIPLIER = 2L

    fun requiredRamBytes(modelBytes: Long): Long = modelBytes * SUPPORTED_RAM_MULTIPLIER

    fun tierFor(totalRamBytes: Long, modelBytes: Long): Tier = when {
        modelBytes <= 0 -> Tier.UNSUPPORTED
        totalRamBytes >= requiredRamBytes(modelBytes) -> Tier.SUPPORTED
        totalRamBytes >= modelBytes -> Tier.LOW_END
        else -> Tier.UNSUPPORTED
    }

    fun assess(totalRamBytes: Long, modelBytes: Long): Assessment =
        Assessment(tierFor(totalRamBytes, modelBytes), totalRamBytes, modelBytes)

    /** Disclaimer shown on LOW_END devices before any load is attempted. */
    fun lowEndWarningMessage(modelBytes: Long, totalRamBytes: Long): String =
        "Your phone has about ${formatGb(totalRamBytes)} of memory, which is below what " +
            "Gemma 4 is designed for. Aria will try a low-memory CPU mode — it may be slow, " +
            "responses may be short, and Android may still close the app if it runs out of " +
            "memory. This is best-effort and not guaranteed to work on this device."

    /** Explanation shown on UNSUPPORTED devices; no load is attempted. */
    fun incompatibleMessage(modelBytes: Long, totalRamBytes: Long): String =
        "This model needs more memory than your phone has. Gemma 4 needs about " +
            "${formatGb(requiredRamBytes(modelBytes))} of RAM to run, but this phone has " +
            "${formatGb(totalRamBytes)}, so Aria can't run Gemma 4 on this device."

    private fun formatGb(bytes: Long): String {
        // Integer arithmetic: a floating-point `gb % 1.0 == 0.0` check is
        // fragile for byte counts that don't divide exactly in binary.
        val bytesPerGb = 1024L * 1024L * 1024L
        val wholeGb = bytes / bytesPerGb
        return if (bytes % bytesPerGb == 0L) {
            "$wholeGb GB"
        } else {
            String.format("%.1f GB", bytes / bytesPerGb.toDouble())
        }
    }
}
