package com.example.todotimer.reminder

import org.junit.Assert.assertEquals
import org.junit.Test

class RoutineAlertTest {
    @Test
    fun `a run alerts once and then stays silent`() {
        assertEquals(RoutineAlert.ALERT, decide(runId = 5L, lastAlerted = 4L))
        assertEquals(RoutineAlert.SILENT, decide(runId = 5L, lastAlerted = 5L))
    }

    @Test
    fun `a dismissed run stays hidden until the next run`() {
        assertEquals(RoutineAlert.HIDDEN, decide(runId = 5L, lastAlerted = 5L, lastDismissed = 5L))
        assertEquals(RoutineAlert.ALERT, decide(runId = 6L, lastAlerted = 5L, lastDismissed = 5L))
    }

    @Test
    fun `an older run never alerts after a newer one`() {
        assertEquals(RoutineAlert.SILENT, decide(runId = 4L, lastAlerted = 5L))
    }

    private fun decide(
        runId: Long,
        lastAlerted: Long,
        lastDismissed: Long = -1L,
    ) = RoutineAlert.decide(runId, lastAlerted, lastDismissed)
}
