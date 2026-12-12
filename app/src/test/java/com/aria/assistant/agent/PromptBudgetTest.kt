package com.aria.assistant.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBudgetTest {

    /** ~2,006 tokens, matching Aria's measured on-device system prompt. */
    private val systemPrompt = "s".repeat(2006 * PromptBudget.CHARS_PER_TOKEN)

    private fun msg(role: ChatMessage.Role, chars: Int) =
        ChatMessage(role, "x".repeat(chars))

    @Test
    fun `messages under budget are returned unchanged`() {
        val messages = listOf(
            ChatMessage(ChatMessage.Role.SYSTEM, "short system prompt"),
            ChatMessage(ChatMessage.Role.USER, "hello")
        )
        assertSame(messages, PromptBudget.trimToBudget(messages, 4096))
    }

    @Test
    fun `low end prompt with history and evidence is trimmed under the cap`() {
        val budget = 4096 - 512 // cap minus reserved output tokens, as in AgentRunner
        val messages = listOf(
            ChatMessage(ChatMessage.Role.SYSTEM, systemPrompt),
            msg(ChatMessage.Role.USER, 2000),
            msg(ChatMessage.Role.MODEL, 2000),
            msg(ChatMessage.Role.USER, 2000),
            msg(ChatMessage.Role.MODEL, 2000),
            ChatMessage(ChatMessage.Role.USER, "what is the weather today?"),
            msg(ChatMessage.Role.TOOL, 8000) // web evidence
        )
        val trimmed = PromptBudget.trimToBudget(messages, budget)
        assertTrue(
            "estimate ${PromptBudget.estimateTokens(trimmed)} must fit budget $budget",
            PromptBudget.estimateTokens(trimmed) <= budget
        )
        // System prompt and current request survive intact.
        assertEquals(systemPrompt, trimmed.first { it.role == ChatMessage.Role.SYSTEM }.content)
        assertEquals(
            "what is the weather today?",
            trimmed.last { it.role == ChatMessage.Role.USER }.content
        )
    }

    @Test
    fun `oldest history is dropped before newer history`() {
        val budget = 4096 - 512
        val oldest = ChatMessage(ChatMessage.Role.USER, "OLDEST " + "a".repeat(4000))
        val newer = ChatMessage(ChatMessage.Role.MODEL, "NEWER " + "b".repeat(4000))
        val messages = listOf(
            ChatMessage(ChatMessage.Role.SYSTEM, systemPrompt),
            oldest,
            newer,
            ChatMessage(ChatMessage.Role.USER, "current question")
        )
        val trimmed = PromptBudget.trimToBudget(messages, budget)
        assertTrue(PromptBudget.estimateTokens(trimmed) <= budget)
        assertTrue("oldest history should be dropped", trimmed.none { it.content.startsWith("OLDEST") })
    }

    @Test
    fun `evidence is truncated when dropping history is not enough`() {
        val budget = 4096 - 512
        val evidence = "e".repeat(12000)
        val messages = listOf(
            ChatMessage(ChatMessage.Role.SYSTEM, systemPrompt),
            ChatMessage(ChatMessage.Role.USER, "current question"),
            ChatMessage(ChatMessage.Role.TOOL, evidence)
        )
        val trimmed = PromptBudget.trimToBudget(messages, budget)
        assertTrue(PromptBudget.estimateTokens(trimmed) <= budget)
        val tool = trimmed.first { it.role == ChatMessage.Role.TOOL }
        assertTrue("evidence must be shortened", tool.content.length < evidence.length)
        assertEquals(systemPrompt, trimmed.first { it.role == ChatMessage.Role.SYSTEM }.content)
    }

    @Test
    fun `estimate uses roughly four chars per token plus per-message overhead`() {
        assertEquals(10, PromptBudget.estimateTokens("x".repeat(40)))
        val two = listOf(
            ChatMessage(ChatMessage.Role.USER, "x".repeat(40)),
            ChatMessage(ChatMessage.Role.USER, "x".repeat(40))
        )
        assertEquals(20 + 2 * PromptBudget.PER_MESSAGE_OVERHEAD_TOKENS, PromptBudget.estimateTokens(two))
    }
}
