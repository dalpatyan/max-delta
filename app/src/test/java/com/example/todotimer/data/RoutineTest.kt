package com.example.todotimer.data

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class RoutineTest {
    @Test
    fun `tasks can be reordered explicitly`() {
        assertEquals(
            listOf(3L, 1L, 2L),
            RoutineOrdering.move(listOf(1L, 2L, 3L), fromIndex = 2, toIndex = 0),
        )
        assertEquals(
            listOf(1L, 2L, 3L),
            RoutineOrdering.move(listOf(1L, 2L, 3L), fromIndex = 0, toIndex = -1),
        )
    }

    @Test
    fun `monthly frequency keeps local scheduled time`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val scheduled = LocalDateTime.of(2026, 7, 31, 7, 30)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        val next = RoutineFrequency.MONTHLY.nextOccurrence(scheduled, zoneId = zone)

        assertEquals(
            LocalDateTime.of(2026, 8, 31, 7, 30),
            java.time.Instant.ofEpochMilli(next).atZone(zone).toLocalDateTime(),
        )
    }

    @Test
    fun `custom frequency advances to the next selected weekday`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val monday = LocalDateTime.of(2026, 7, 20, 9, 15)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        val next = RoutineFrequency.CUSTOM.nextOccurrence(
            scheduledAt = monday,
            customDays = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY),
            zoneId = zone,
        )

        assertEquals(
            LocalDateTime.of(2026, 7, 22, 9, 15),
            Instant.ofEpochMilli(next).atZone(zone).toLocalDateTime(),
        )
    }

    @Test
    fun `custom frequency aligns first run and round trips selected days`() {
        val zone = ZoneId.of("Asia/Kolkata")
        val tuesday = LocalDateTime.of(2026, 7, 21, 7, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val selected = setOf(DayOfWeek.SUNDAY, DayOfWeek.THURSDAY)

        val aligned = RoutineFrequency.CUSTOM.alignFirstOccurrence(
            scheduledAt = tuesday,
            customDays = selected,
            zoneId = zone,
        )

        assertEquals(
            LocalDateTime.of(2026, 7, 23, 7, 0),
            Instant.ofEpochMilli(aligned).atZone(zone).toLocalDateTime(),
        )
        assertEquals(selected, RoutineDays.decode(RoutineDays.encode(selected)))
    }

    @Test
    fun `resuming skips occurrences missed while paused`() {
        val zone = ZoneId.of("Asia/Kolkata")
        fun at(day: Int, hour: Int) = LocalDateTime.of(2026, 7, day, hour, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val routine = Routine(
            id = 1L,
            name = "Morning",
            frequency = RoutineFrequency.DAILY,
            nextRunAt = at(day = 20, hour = 7),
            isEnabled = false,
            taskIds = listOf(1L),
            createdAt = 0L,
            updatedAt = 0L,
        )

        assertEquals(at(day = 24, hour = 7), routine.nextRunAfter(at(day = 23, hour = 9), zone))
        assertEquals(at(day = 20, hour = 7), routine.nextRunAfter(at(day = 19, hour = 9), zone))
    }

    @Test
    fun `monthly routine on the 31st returns to the 31st after a shorter month`() {
        val zone = ZoneId.of("Asia/Kolkata")
        fun at(month: Int, day: Int) = LocalDateTime.of(2027, month, day, 7, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

        fun next(scheduledAt: Long) =
            RoutineFrequency.MONTHLY.nextOccurrence(scheduledAt, zoneId = zone, dayOfMonth = 31)

        assertEquals(at(2, 28), next(at(1, 31)))
        assertEquals(at(3, 31), next(at(2, 28)))
        assertEquals(at(4, 30), next(at(3, 31)))
    }

    @Test
    fun `editing a monthly routine in a short month keeps its day unless the date changes`() {
        val zone = ZoneId.of("Asia/Kolkata")
        fun at(day: Int, hour: Int) = LocalDateTime.of(2027, 2, day, hour, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()
        val existing = Routine(
            id = 1L,
            name = "Rent",
            frequency = RoutineFrequency.MONTHLY,
            nextRunAt = at(day = 28, hour = 7),
            isEnabled = true,
            taskIds = listOf(1L),
            dayOfMonth = 31,
            createdAt = 0L,
            updatedAt = 0L,
        )
        fun dayFor(firstRunAt: Long, frequency: RoutineFrequency = RoutineFrequency.MONTHLY) =
            RoutineFrequency.dayOfMonthFor(frequency, firstRunAt, existing, zone)

        assertEquals(31, dayFor(at(day = 28, hour = 9)))
        assertEquals(15, dayFor(at(day = 15, hour = 7)))
        assertEquals(null, dayFor(at(day = 28, hour = 7), RoutineFrequency.DAILY))
    }
}
