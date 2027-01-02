package com.jarves.mh.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ModelChoicesTest {
    @Test
    fun `active model first then free then alphabetical`() {
        val choices = modelChoices(
            currentId = "z-current",
            discovered = listOf(
                ModelChoice("b-paid", "Beta"),
                ModelChoice("a-free", "Alpha", isFree = true),
                ModelChoice("z-current", "Zulu"),
                ModelChoice("c-paid", "Charlie"),
            ),
        )
        assertEquals(listOf("z-current", "a-free", "b-paid", "c-paid"), choices.map { it.id })
    }

    @Test
    fun `current model stays selectable when discovery misses it`() {
        val choices = modelChoices(
            currentId = "gemini-3.1-flash-lite",
            discovered = listOf(ModelChoice("other/model", "Other")),
        )
        assertEquals("gemini-3.1-flash-lite", choices.first().id)
        assertEquals(2, choices.size)
    }

    @Test
    fun `dedupes by id and filters by name or id`() {
        val discovered = listOf(
            ModelChoice("nvidia/nemotron-3-ultra:free", "Nemotron 3 Ultra", isFree = true),
            ModelChoice("nvidia/nemotron-3-ultra:free", "Duplicate"),
            ModelChoice("google/gemma-4:free", "Gemma 4", isFree = true),
        )
        assertEquals(2, modelChoices("", discovered).size)
        assertEquals(
            listOf("nvidia/nemotron-3-ultra:free"),
            modelChoices("", discovered, query = "nemotron").map { it.id },
        )
        assertEquals(
            listOf("google/gemma-4:free"),
            modelChoices("", discovered, query = "GEMMA").map { it.id },
        )
    }
}
