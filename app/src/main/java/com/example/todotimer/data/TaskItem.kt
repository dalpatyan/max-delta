package com.example.todotimer.data

data class TaskItem(
    val id: Long,
    val objectiveId: Long,
    val parentTaskId: Long?,
    val title: String,
    val note: String = "",
    val reminderAt: Long?,
    val isDone: Boolean,
    val createdAt: Long,
    val completedAt: Long?,
    val trackedMillis: Long,
    val timerStartedAt: Long?,
    val timerRoutineRunId: Long? = null,
    val longTimerRemindedAt: Long? = null,
    val reminderNotifiedAt: Long? = null,
    val updatedAt: Long = createdAt,
) {
    val isSubtask: Boolean get() = parentTaskId != null
    val isTimerRunning: Boolean get() = timerStartedAt != null
}
