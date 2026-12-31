package com.jarves.mh.runtime.local

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkSplitterTest {
    private fun run(vararg chunks: String): List<ThinkPiece> {
        val splitter = ThinkSplitter()
        return chunks.flatMap { splitter.feed(it) } + splitter.finish()
    }

    @Test
    fun plainAnswerPassesThrough() {
        assertEquals(
            listOf(ThinkPiece.Answer("hello "), ThinkPiece.Answer("world")),
            run("hello ", "world"),
        )
    }

    @Test
    fun thinkBlockBecomesReasoning() {
        val pieces = run("<think>hmm</think>\n\nHi there")
        assertEquals(
            listOf(
                ThinkPiece.Reasoning("hmm", isFinal = true),
                ThinkPiece.Answer("Hi there"),
            ),
            pieces,
        )
    }

    @Test
    fun tagsSplitAcrossTokens() {
        val pieces = run("<th", "ink>rea", "soning</thi", "nk>answer")
        val reasoning = pieces.filterIsInstance<ThinkPiece.Reasoning>()
        val answer = pieces.filterIsInstance<ThinkPiece.Answer>().joinToString("") { it.text }
        assertEquals("reasoning", reasoning.last().cumulative)
        assertEquals(true, reasoning.last().isFinal)
        assertEquals("answer", answer)
    }

    @Test
    fun unclosedThinkFlushesAsReasoning() {
        val pieces = run("<think>still thinking")
        val reasoning = pieces.filterIsInstance<ThinkPiece.Reasoning>()
        assertEquals("still thinking", reasoning.last().cumulative)
        assertEquals(true, reasoning.last().isFinal)
    }

    @Test
    fun angleBracketTextIsNotHeldForever() {
        val pieces = run("a < b and <div>")
        val answer = pieces.filterIsInstance<ThinkPiece.Answer>().joinToString("") { it.text }
        assertEquals("a < b and <div>", answer)
    }
}
