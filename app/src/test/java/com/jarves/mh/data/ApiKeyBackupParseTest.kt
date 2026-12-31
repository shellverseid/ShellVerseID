package com.jarves.mh.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ApiKeyBackupParseTest {
    @Test
    fun validBackupParsesWithActiveKey() {
        val backup = JSONObject().put(
            "CUSTOM@abc",
            JSONArray()
                .put(JSONObject().put("id", "1").put("name", "One").put("secret", "sk-1"))
                .put(JSONObject().put("id", "2").put("name", "Two").put("secret", "sk-2").put("active", true)),
        )
        val parsed = parseApiKeyBackup(backup)
        assertEquals(2, parsed.getValue("CUSTOM@abc").size)
        assertEquals("2", parsed.getValue("CUSTOM@abc").first { it.isActive }.id)
    }

    @Test
    fun emptyBackupIsValidNoKeys() {
        assertTrue(parseApiKeyBackup(JSONObject()).isEmpty())
    }

    @Test
    fun damagedBackupThrowsInsteadOfClearing() {
        for (backup in listOf(
            JSONObject().put("CUSTOM", "not-an-array"),
            JSONObject().put("CUSTOM", JSONArray().put("not-an-object")),
            JSONObject().put("CUSTOM", JSONArray().put(JSONObject().put("id", "1").put("secret", ""))),
            JSONObject().put("CUSTOM", JSONArray()),
        )) {
            try {
                parseApiKeyBackup(backup)
                fail("expected damaged backup to throw: $backup")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun duplicateIdsAreMadeUnique() {
        val backup = JSONObject().put(
            "CUSTOM",
            JSONArray()
                .put(JSONObject().put("id", "same").put("secret", "sk-1"))
                .put(JSONObject().put("id", "same").put("secret", "sk-2")),
        )
        val ids = parseApiKeyBackup(backup).getValue("CUSTOM").map { it.id }
        assertEquals(2, ids.distinct().size)
    }
}
