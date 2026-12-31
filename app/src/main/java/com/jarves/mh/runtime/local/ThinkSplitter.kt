package com.jarves.mh.runtime.local

/** One routed piece of a streamed local-model reply. */
internal sealed interface ThinkPiece {
    /** Cumulative reasoning text so far; [isFinal] once `</think>` closed. */
    data class Reasoning(val cumulative: String, val isFinal: Boolean) : ThinkPiece

    /** A piece of the visible answer. */
    data class Answer(val text: String) : ThinkPiece
}

/**
 * Splits a streamed reply into reasoning (`<think>...</think>`) and answer
 * parts. Tags may arrive split across tokens, so a trailing partial tag is
 * held back until the next piece decides it. A reply that never opens a
 * think block is passed through as answer text unchanged; an unclosed think
 * block is flushed as reasoning by [finish].
 */
internal class ThinkSplitter {
    private val holdback = StringBuilder()
    private val reasoning = StringBuilder()
    private var state = State.BEFORE
    private var answerStarted = false

    private enum class State { BEFORE, IN_THINK, AFTER }

    fun feed(text: String): List<ThinkPiece> {
        holdback.append(text)
        return drain(final = false)
    }

    fun finish(): List<ThinkPiece> = drain(final = true)

    private fun drain(final: Boolean): List<ThinkPiece> {
        val pieces = mutableListOf<ThinkPiece>()
        while (true) {
            val buffer = holdback.toString()
            when (state) {
                State.BEFORE -> {
                    val open = buffer.indexOf(OPEN_TAG)
                    if (open >= 0) {
                        emitAnswer(pieces, buffer.substring(0, open))
                        holdback.delete(0, open + OPEN_TAG.length)
                        state = State.IN_THINK
                    } else {
                        val keep = if (final) 0 else partialTagSuffix(buffer, OPEN_TAG)
                        emitAnswer(pieces, buffer.substring(0, buffer.length - keep))
                        holdback.delete(0, buffer.length - keep)
                        return pieces
                    }
                }
                State.IN_THINK -> {
                    val close = buffer.indexOf(CLOSE_TAG)
                    if (close >= 0) {
                        reasoning.append(buffer.substring(0, close))
                        holdback.delete(0, close + CLOSE_TAG.length)
                        state = State.AFTER
                        pieces += ThinkPiece.Reasoning(reasoning.toString().trim(), isFinal = true)
                    } else {
                        val keep = if (final) 0 else partialTagSuffix(buffer, CLOSE_TAG)
                        val take = buffer.length - keep
                        if (take > 0) {
                            reasoning.append(buffer.substring(0, take))
                            holdback.delete(0, take)
                            pieces += ThinkPiece.Reasoning(
                                reasoning.toString().trim(),
                                isFinal = final,
                            )
                        } else if (final && reasoning.isNotEmpty()) {
                            pieces += ThinkPiece.Reasoning(reasoning.toString().trim(), isFinal = true)
                        }
                        return pieces
                    }
                }
                State.AFTER -> {
                    emitAnswer(pieces, buffer)
                    holdback.setLength(0)
                    return pieces
                }
            }
        }
    }

    private fun emitAnswer(pieces: MutableList<ThinkPiece>, text: String) {
        // Drop the blank line models usually put between </think> and the answer.
        val cleaned = if (answerStarted) text else text.trimStart('\n', '\r')
        if (cleaned.isEmpty()) return
        answerStarted = true
        pieces += ThinkPiece.Answer(cleaned)
    }

    /** Length of the longest suffix of [buffer] that could start [tag]. */
    private fun partialTagSuffix(buffer: String, tag: String): Int {
        val max = minOf(buffer.length, tag.length - 1)
        for (length in max downTo 1) {
            if (buffer.endsWith(tag.substring(0, length))) return length
        }
        return 0
    }

    private companion object {
        const val OPEN_TAG = "<think>"
        const val CLOSE_TAG = "</think>"
    }
}
