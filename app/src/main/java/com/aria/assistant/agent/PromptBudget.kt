package com.aria.assistant.agent

/**
 * Pragmatic input-token budgeting for capped engines. Low-end mode loads
 * LiteRT-LM with a hard context cap (LitertLmEngine.LOW_END_MAX_TOKENS =
 * 4096), and Aria's own system prompt alone measures ~2,006 tokens — history
 * plus web evidence on top of that can push a prompt past the cap, and an
 * over-long prompt fails inference outright ("Input token ids are too long").
 *
 * Token counts are estimated at ~[CHARS_PER_TOKEN] chars/token, which tracks
 * the Gemma tokenizer closely enough for a safety trim; the goal is to stay
 * comfortably under the cap, not to count exactly.
 */
object PromptBudget {

    /** Rough characters-per-token for English text with the Gemma tokenizer. */
    const val CHARS_PER_TOKEN = 4

    /** Per-message overhead for the turn wrapper LitertLmEngine adds around each message. */
    const val PER_MESSAGE_OVERHEAD_TOKENS = 8

    fun estimateTokens(text: String): Int =
        (text.length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN

    fun estimateTokens(messages: List<ChatMessage>): Int =
        messages.sumOf { estimateTokens(it.content) + PER_MESSAGE_OVERHEAD_TOKENS }

    /**
     * Returns [messages] unchanged when it already fits [maxInputTokens];
     * otherwise returns a trimmed copy. The system prompt and the most recent
     * user message (the current request) are never dropped. Trimming order:
     * 1. Drop oldest history messages (this turn's evidence is kept for now).
     * 2. Truncate tool/evidence messages, largest first.
     * 3. Drop tool/evidence messages, oldest first.
     * 4. As a last resort, truncate the current user message itself.
     * The system prompt is never truncated — the tool protocol lives there.
     */
    fun trimToBudget(messages: List<ChatMessage>, maxInputTokens: Int): List<ChatMessage> {
        if (estimateTokens(messages) <= maxInputTokens) return messages

        val systemIndex = messages.indexOfFirst { it.role == ChatMessage.Role.SYSTEM }
        val currentUserIndex = messages.indexOfLast { it.role == ChatMessage.Role.USER }
        val protected = setOfNotNull(
            systemIndex.takeIf { it >= 0 },
            currentUserIndex.takeIf { it >= 0 }
        )

        // 1) Drop oldest history messages until it fits or none are left.
        var result = dropOldest(messages, protected, maxInputTokens) { it.role != ChatMessage.Role.TOOL }
        if (estimateTokens(result) <= maxInputTokens) return result

        // 2) Truncate tool evidence, largest message first.
        val toolIndices = result.indices
            .filter { result[it].role == ChatMessage.Role.TOOL }
            .sortedByDescending { result[it].content.length }
        for (index in toolIndices) {
            val excessTokens = estimateTokens(result) - maxInputTokens
            if (excessTokens <= 0) break
            val msg = result[index]
            val keepChars = (msg.content.length - excessTokens * CHARS_PER_TOKEN)
                .coerceAtLeast(0)
            result = result.toMutableList().also {
                it[index] = msg.copy(content = msg.content.take(keepChars))
            }
        }
        if (estimateTokens(result) <= maxInputTokens) return result

        // 3) Drop tool evidence too, oldest first.
        val resultSystemIndex = result.indexOfFirst { it.role == ChatMessage.Role.SYSTEM }
        val resultUserIndex = result.indexOfLast { it.role == ChatMessage.Role.USER }
        val resultProtected = setOfNotNull(
            resultSystemIndex.takeIf { it >= 0 },
            resultUserIndex.takeIf { it >= 0 }
        )
        result = dropOldest(result, resultProtected, maxInputTokens) { true }
        if (estimateTokens(result) <= maxInputTokens) return result

        // 4) Last resort: truncate the current user message (head kept).
        val userIndex = result.indexOfLast { it.role == ChatMessage.Role.USER }
        if (userIndex >= 0) {
            val excessTokens = estimateTokens(result) - maxInputTokens
            val msg = result[userIndex]
            val keepChars = (msg.content.length - excessTokens * CHARS_PER_TOKEN)
                .coerceAtLeast(0)
            result = result.toMutableList().also {
                it[userIndex] = msg.copy(content = msg.content.take(keepChars))
            }
        }
        return result
    }

    /** Drops non-protected messages matching [droppable], oldest first, until the estimate fits. */
    private fun dropOldest(
        messages: List<ChatMessage>,
        protected: Set<Int>,
        maxInputTokens: Int,
        droppable: (ChatMessage) -> Boolean
    ): List<ChatMessage> {
        val dropped = mutableSetOf<Int>()
        for (index in messages.indices) {
            if (index in protected || !droppable(messages[index])) continue
            val remaining = messages.filterIndexed { i, _ -> i !in dropped }
            if (estimateTokens(remaining) <= maxInputTokens) break
            dropped += index
        }
        return messages.filterIndexed { i, _ -> i !in dropped }
    }
}
