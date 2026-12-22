package com.example.todotimer.ui

import java.time.LocalTime
import org.junit.Assert.assertEquals
import org.junit.Test

class TimeLogDialogTest {
    private val time = LocalTime.of(10, 5, 42)

    @Test
    fun `recorded times keep their seconds`() {
        assertEquals(time, initialEditorTime(time, isExisting = true))
    }

    @Test
    fun `new entries start on a whole minute`() {
        assertEquals(LocalTime.of(10, 5), initialEditorTime(time, isExisting = false))
    }
}
