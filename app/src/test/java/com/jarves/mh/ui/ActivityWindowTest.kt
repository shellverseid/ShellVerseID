package com.jarves.mh.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ActivityWindowTest {
    @Test
    fun `short turns keep every step`() {
        assertEquals(listOf(1, 2, 3), activityWindow(listOf(1, 2, 3)))
    }

    @Test
    fun `long turns render the latest window`() {
        assertEquals((9..40).toList(), activityWindow((1..40).toList()))
    }
}
