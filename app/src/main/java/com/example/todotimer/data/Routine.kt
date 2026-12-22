package com.example.todotimer.data

import java.time.Instant
import java.time.DayOfWeek
import java.time.ZoneId

enum class RoutineFrequency(val label: String) {
    DAILY("Daily"),
    WEEKLY("Weekly"),
    MONTHLY("Monthly"),
    CUSTOM("Custom");

    fun alignFirstOccurrence(
        scheduledAt: Long,
        customDays: Set<DayOfWeek> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long {
        if (this != CUSTOM) return scheduledAt
        require(customDays.isNotEmpty()) { "Choose at least one day" }
        val scheduled = Instant.ofEpochMilli(scheduledAt).atZone(zoneId)
        if (scheduled.dayOfWeek in customDays) return scheduledAt
        val daysUntilSelected = (1..6).first { offset ->
            scheduled.plusDays(offset.toLong()).dayOfWeek in customDays
        }
        return scheduled.plusDays(daysUntilSelected.toLong()).toInstant().toEpochMilli()
    }

    fun nextOccurrence(
        scheduledAt: Long,
        customDays: Set<DayOfWeek> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        dayOfMonth: Int? = null,
    ): Long {
        val scheduled = Instant.ofEpochMilli(scheduledAt).atZone(zoneId)
        val next = when (this) {
            DAILY -> scheduled.plusDays(1)
            WEEKLY -> scheduled.plusWeeks(1)
            MONTHLY -> {
                // The intended day is passed in, or the 31st would become the 28th after February.
                val nextMonth = scheduled.plusMonths(1)
                val day = dayOfMonth ?: scheduled.dayOfMonth
                nextMonth.withDayOfMonth(minOf(day, nextMonth.toLocalDate().lengthOfMonth()))
            }
            CUSTOM -> {
                require(customDays.isNotEmpty()) { "Choose at least one day" }
                val daysUntilNext = (1..7).first { offset ->
                    scheduled.plusDays(offset.toLong()).dayOfWeek in customDays
                }
                scheduled.plusDays(daysUntilNext.toLong())
            }
        }
        return next.toInstant().toEpochMilli()
    }

    /** [scheduledAt], moved forward past any occurrences that are already over at [nowMillis]. */
    fun firstOccurrenceAfter(
        nowMillis: Long,
        scheduledAt: Long,
        customDays: Set<DayOfWeek> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        dayOfMonth: Int? = null,
    ): Long {
        var next = scheduledAt
        while (next <= nowMillis) next = nextOccurrence(next, customDays, zoneId, dayOfMonth)
        return next
    }

    companion object {
        /**
         * The day a monthly routine is meant for. Editing one while it sits on a shorter month's
         * last day keeps the original day, unless the user picks another date.
         */
        fun dayOfMonthFor(
            frequency: RoutineFrequency,
            firstRunAt: Long,
            existing: Routine?,
            zoneId: ZoneId = ZoneId.systemDefault(),
        ): Int? {
            if (frequency != MONTHLY) return null
            val date = Instant.ofEpochMilli(firstRunAt).atZone(zoneId).toLocalDate()
            val unchanged = existing?.frequency == MONTHLY &&
                Instant.ofEpochMilli(existing.nextRunAt).atZone(zoneId).toLocalDate() == date
            return existing?.dayOfMonth?.takeIf { unchanged } ?: date.dayOfMonth
        }
    }
}

object RoutineDays {
    fun encode(days: Set<DayOfWeek>): String = days
        .sortedBy { it.value }
        .joinToString(",") { it.value.toString() }

    fun decode(encoded: String?): Set<DayOfWeek> = encoded
        .orEmpty()
        .split(',')
        .mapNotNull { raw -> raw.trim().toIntOrNull() }
        .filter { value -> value in 1..7 }
        .map { value -> DayOfWeek.of(value) }
        .toSet()
}

data class Routine(
    val id: Long,
    val name: String,
    val frequency: RoutineFrequency,
    val nextRunAt: Long,
    val isEnabled: Boolean,
    val taskIds: List<Long>,
    val customDays: Set<DayOfWeek> = emptySet(),
    val dayOfMonth: Int? = null,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun nextOccurrence(
        scheduledAt: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long = frequency.nextOccurrence(scheduledAt, customDays, zoneId, dayOfMonth)

    /** [nextRunAt], moved forward past any occurrences that are already over at [nowMillis]. */
    fun nextRunAfter(
        nowMillis: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long = frequency.firstOccurrenceAfter(nowMillis, nextRunAt, customDays, zoneId, dayOfMonth)
}

data class RoutineProgress(
    val runId: Long,
    val routineId: Long,
    val routineName: String,
    val scheduledAt: Long,
    val startedAt: Long?,
    val currentPosition: Int,
    val taskIds: List<Long>,
) {
    val currentTaskId: Long? get() = taskIds.getOrNull(currentPosition)
    val totalSteps: Int get() = taskIds.size
    val isStarted: Boolean get() = startedAt != null
}

object RoutineOrdering {
    fun move(taskIds: List<Long>, fromIndex: Int, toIndex: Int): List<Long> {
        if (fromIndex !in taskIds.indices || toIndex !in taskIds.indices || fromIndex == toIndex) {
            return taskIds
        }
        return taskIds.toMutableList().apply {
            add(toIndex, removeAt(fromIndex))
        }
    }
}
