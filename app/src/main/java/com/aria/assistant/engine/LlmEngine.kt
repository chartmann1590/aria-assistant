package com.aria.assistant.engine

import com.aria.assistant.agent.ChatMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * One engine initialization failure. [sequence] increments on every failure,
 * so two failures carrying the same [message] are still distinct values.
 * A plain StateFlow<String?> conflates equal values: a retry that fails
 * identically (e.g. the UNSUPPORTED preflight) would never re-emit, and a UI
 * that reset its state when the retry started would sit on a spinner forever.
 */
data class EngineError(val message: String, val sequence: Long)

interface LlmEngine {
    val isReady: StateFlow<Boolean>

    /** Latest initialization failure, or null if the engine started (or hasn't run yet). */
    val lastError: StateFlow<EngineError?>

    /**
     * Hard input-token cap of the currently loaded engine (low-end mode loads
     * with a reduced context), or null when the load is uncapped. Callers that
     * build prompts must keep them under this cap.
     */
    val inputTokenLimit: Int?

    /** Preflight RAM assessment for [modelPath]. Never loads anything. */
    fun assessCompatibility(modelPath: String): ModelCompatibility.Assessment
    suspend fun initialize(modelPath: String)
    fun chat(messages: List<ChatMessage>): Flow<String>
}
