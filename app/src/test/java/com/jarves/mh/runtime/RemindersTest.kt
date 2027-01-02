package com.jarves.mh.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemindersTest {
    private fun reminder(repeat: ReminderRepeat, trigger: Long) = Reminder(
        id = "id-1",
        text = "push rilis",
        triggerAtMillis = trigger,
        repeat = repeat,
        projectId = "p1",
        createdAtMillis = 0,
    )

    @Test
    fun nextTriggerSkipsPastOccurrences() {
        val day = 24L * 60 * 60 * 1000
        val daily = reminder(ReminderRepeat.DAILY, trigger = 1_000)
        assertEquals(1_000 + 3 * day, nextTrigger(daily, nowMillis = 1_000 + 2 * day + 5))
        assertNull(nextTrigger(reminder(ReminderRepeat.NONE, 1_000), nowMillis = 2_000))
    }

    @Test
    fun relativeTimeUsesMinutes() {
        assertEquals(1_000_000 + 5 * 60_000L, parseReminderTime("", 5, 1_000_000))
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val original = listOf(reminder(ReminderRepeat.WEEKLY, 123_456))
        val decoded = decodeReminders(encodeReminders(original))
        assertEquals(original, decoded)
        assertTrue(formatReminderTime(123_456).isNotBlank())
    }
}
