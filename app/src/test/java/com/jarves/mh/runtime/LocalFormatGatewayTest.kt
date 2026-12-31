package com.jarves.mh.runtime

import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import java.net.Socket
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFormatGatewayTest {

    /** Sends a bodyless request and returns the HTTP status line. */
    private fun status(headers: List<String>): String {
        val gateway = LocalFormatGateway(
            ProviderProfile(ProviderKind.CUSTOM, "https://provider.invalid/v1", "test-model", true),
            apiKey = KEY,
        ).start()
        try {
            val port = gateway.url.substringAfterLast(':').toInt()
            return Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 5_000
                val request = "POST /v1/messages HTTP/1.1\r\nHost: 127.0.0.1\r\n" +
                    headers.joinToString("") { "$it\r\n" } + "\r\n"
                socket.getOutputStream().apply { write(request.toByteArray()); flush() }
                socket.getInputStream().bufferedReader().readLine().orEmpty()
            }
        } finally {
            gateway.close()
        }
    }

    @Test
    fun rejectsRequestWithoutCredentials() {
        assertTrue(status(listOf("Content-Length: 0")).contains("401"))
    }

    @Test
    fun rejectsRequestWithWrongCredentials() {
        assertTrue(status(listOf("x-api-key: wrong-key", "Content-Length: 0")).contains("401"))
    }

    @Test
    fun rejectsOversizedRequestBeforeAllocating() {
        assertTrue(status(listOf("x-api-key: $KEY", "Content-Length: 2000000000")).contains("413"))
    }

    @Test
    fun responsesConversionKeepsToolsAndToolResults() {
        val gateway = LocalFormatGateway(
            ProviderProfile(
                ProviderKind.CUSTOM,
                "https://provider.invalid/v1",
                "test-model",
                true,
                dshApi = "openai-responses",
            ),
            apiKey = KEY,
        )
        try {
            val request = gateway.toResponses(
                JSONObject()
                    .put("model", "claude-sonnet-4-6")
                    .put("max_tokens", 123)
                    .put("system", "Be brief")
                    .put(
                        "messages",
                        JSONArray()
                            .put(JSONObject().put("role", "user").put("content", "hi"))
                            .put(
                                JSONObject().put("role", "assistant").put(
                                    "content",
                                    JSONArray().put(
                                        JSONObject().put("type", "tool_use").put("id", "call-1")
                                            .put("name", "read_file")
                                            .put("input", JSONObject().put("path", "a.txt")),
                                    ),
                                ),
                            )
                            .put(
                                JSONObject().put("role", "user").put(
                                    "content",
                                    JSONArray().put(
                                        JSONObject().put("type", "tool_result")
                                            .put("tool_use_id", "call-1").put("content", "contents"),
                                    ),
                                ),
                            ),
                    )
                    .put(
                        "tools",
                        JSONArray().put(
                            JSONObject().put("name", "read_file").put("description", "Read")
                                .put("input_schema", JSONObject().put("type", "object")),
                        ),
                    ),
            )
            assertEquals("test-model", request.getString("model"))
            assertEquals(123, request.getInt("max_output_tokens"))
            assertEquals("Be brief", request.getString("instructions"))
            val input = request.getJSONArray("input")
            assertEquals("function_call", input.getJSONObject(1).getString("type"))
            assertEquals("function_call_output", input.getJSONObject(2).getString("type"))
            assertEquals("contents", input.getJSONObject(2).getString("output"))
            assertEquals("read_file", request.getJSONArray("tools").getJSONObject(0).getString("name"))

            val response = gateway.fromResponses(
                JSONObject()
                    .put("id", "resp-1")
                    .put(
                        "output",
                        JSONArray()
                            .put(
                                JSONObject().put("type", "message").put(
                                    "content",
                                    JSONArray().put(
                                        JSONObject().put("type", "output_text").put("text", "done"),
                                    ),
                                ),
                            )
                            .put(
                                JSONObject().put("type", "function_call").put("call_id", "call-2")
                                    .put("name", "write_file").put("arguments", "{\"path\":\"b.txt\"}"),
                            ),
                    )
                    .put("usage", JSONObject().put("input_tokens", 10).put("output_tokens", 4)),
                "claude-sonnet-4-6",
            )
            assertEquals("tool_use", response.getString("stop_reason"))
            assertEquals("done", response.getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals("write_file", response.getJSONArray("content").getJSONObject(1).getString("name"))
            assertEquals(10, response.getJSONObject("usage").getInt("input_tokens"))
        } finally {
            gateway.close()
        }
    }

    private companion object {
        const val KEY = "test-provider-key"
    }
}
