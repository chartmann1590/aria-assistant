package com.aria.assistant.engine

import com.aria.assistant.agent.ChatMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface LlmEngine {
    val isReady: StateFlow<Boolean>

    /** Last initialization failure, or null if the engine started (or hasn't run yet). */
    val lastError: StateFlow<String?>

    /** Preflight RAM assessment for [modelPath]. Never loads anything. */
    fun assessCompatibility(modelPath: String): ModelCompatibility.Assessment
    suspend fun initialize(modelPath: String)
    fun chat(messages: List<ChatMessage>): Flow<String>
}
