package com.aria.assistant.engine

/**
 * The one source of truth for the on-device LLM downloads.
 *
 * URLs are pinned to exact Hugging Face revisions — NEVER `resolve/main`.
 * Google re-exported both Gemma 4 files in place on 2026-12-14 (new weights
 * layout); the unpinned URL silently started serving a file the bundled
 * LiteRT-LM 0.13.1 could not load on any backend ("Weights section offset
 * is only supported for GPU backend" on CPU, and the GPU load failed too),
 * which stranded every fresh install on a "Download failed" screen even
 * though the download itself was fine. Model revision and the LiteRT-LM
 * version in `gradle/libs.versions.toml` (0.21.0) change only together,
 * with an on-device test. Expected sizes are the exact Content-Length /
 * X-Linked-Size at the pinned revisions, verified 2026-12-21.
 */
object ModelCatalog {
    const val E2B_URL =
        "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/gemma-4-E2B-it.litertlm"
    const val E2B_FILENAME = "gemma-4-E2B-it.litertlm"
    const val E2B_EXPECTED_BYTES = 2_481_831_936L

    const val E4B_URL =
        "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/b36a48015f01c40eb6f973fc4dd3b7e67d1f734e/gemma-4-E4B-it.litertlm"
    const val E4B_FILENAME = "gemma-4-E4B-it.litertlm"
    const val E4B_EXPECTED_BYTES = 3_486_040_064L

    /** Exact expected size for a known model file, or null if unknown. */
    fun expectedBytesFor(filename: String): Long? = when (filename) {
        E2B_FILENAME -> E2B_EXPECTED_BYTES
        E4B_FILENAME -> E4B_EXPECTED_BYTES
        else -> null
    }

    fun urlAndFilename(model: String): Pair<String, String> =
        if (model == "E4B") E4B_URL to E4B_FILENAME else E2B_URL to E2B_FILENAME
}
