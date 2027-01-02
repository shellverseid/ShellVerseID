package com.jarves.mh.runtime.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalToolsTest {
    @Test
    fun parsesQwenToolCall() {
        val call = LocalToolCallParser.parse(
            "<tool_call>{\"name\": \"read_file\", \"arguments\": {\"path\": \"README.md\"}}</tool_call>",
        )
        assertEquals("read_file", call?.name)
        assertEquals("README.md", call?.args?.get("path"))
    }

    @Test
    fun parsesBareJsonWithStringArguments() {
        val call = LocalToolCallParser.parse(
            "{\"tool\": \"search_text\", \"args\": \"{\\\"query\\\": \\\"halo dunia\\\"}\"}",
        )
        assertEquals("search_text", call?.name)
        assertEquals("halo dunia", call?.args?.get("query"))
    }

    @Test
    fun ordinaryAnswerIsNotAToolCall() {
        assertNull(LocalToolCallParser.parse("Jawabannya {\"name\": \"read_file\"} kira-kira begitu."))
        assertNull(LocalToolCallParser.parse("{\"name\": \"delete_file\", \"arguments\": {}}"))
        assertNull(LocalToolCallParser.parse("Halo bro, ada yang bisa dibantu?"))
    }

    @Test
    fun executorReadsListsAndSearchesInsideWorkspaceOnly() {
        val root = Files.createTempDirectory("local-tools").toFile()
        try {
            File(root, "README.md").writeText("Halo ShellVerse\nBaris kedua")
            File(root, "src").mkdirs()
            File(root, "src/Main.kt").writeText("fun main() = println(\"halo\")")
            val executor = LocalToolExecutor(root, { "mem:$it" }, { text, _ -> "saved:$text" })

            assertTrue(executor.execute(LocalToolCall("list_files", emptyMap())).contains("README.md"))
            assertTrue(
                executor.execute(LocalToolCall("read_file", mapOf("path" to "README.md")))
                    .contains("Halo ShellVerse"),
            )
            assertTrue(
                executor.execute(LocalToolCall("search_text", mapOf("query" to "halo")))
                    .contains("src/Main.kt:1"),
            )
            assertEquals(
                "Path is outside the project.",
                executor.execute(LocalToolCall("read_file", mapOf("path" to "../secret.txt"))),
            )
            assertEquals(
                "saved:ingat ini",
                executor.execute(LocalToolCall("memory_save", mapOf("text" to "ingat ini"))),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
