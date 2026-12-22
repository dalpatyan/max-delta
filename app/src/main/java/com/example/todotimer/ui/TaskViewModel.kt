package com.example.todotimer.ui

import android.app.Application
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.todotimer.data.Objective
import com.example.todotimer.data.ReusableTask
import com.example.todotimer.data.Routine
import com.example.todotimer.data.RoutineFrequency
import com.example.todotimer.data.RoutineProgress
import com.example.todotimer.data.TaskItem
import com.example.todotimer.data.TimeEntry
import com.example.todotimer.di.AppGraph
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream
import java.time.DayOfWeek

class TaskViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AppGraph.repository(application)
    val objectives: StateFlow<List<Objective>> = repository.objectives
    val tasks: StateFlow<List<TaskItem>> = repository.tasks
    val timeEntries: StateFlow<List<TimeEntry>> = repository.timeEntries
    val reusableTasks: StateFlow<List<ReusableTask>> = repository.reusableTasks
    val routines: StateFlow<List<Routine>> = repository.routines
    val routineProgress: StateFlow<RoutineProgress?> = repository.routineProgress
    val readyRoutineProgress: StateFlow<RoutineProgress?> = repository.readyRoutineProgress
    private val _backupBusy = MutableStateFlow(false)
    val backupBusy: StateFlow<Boolean> = _backupBusy.asStateFlow()

    // Kept here rather than in the UI, which is rebuilt if the phone rotates while the user is
    // still choosing a file.
    var pendingBackupPassword: String? = null
    var pendingAnalyticsCsv: String? = null

    fun saveTask(
        id: Long?,
        objectiveId: Long,
        parentTaskId: Long?,
        title: String,
        note: String,
        reminderAt: Long?,
        routineIds: Set<Long> = emptySet(),
    ) {
        viewModelScope.launch {
            repository.saveTask(
                id = id,
                objectiveId = objectiveId,
                parentTaskId = parentTaskId,
                title = title,
                note = note,
                reminderAt = reminderAt,
                routineIds = routineIds,
            )
        }
    }

    fun saveObjective(id: Long?, title: String, tags: List<String>) {
        viewModelScope.launch { repository.saveObjective(id, title, tags) }
    }

    fun setDone(item: TaskItem, done: Boolean) {
        viewModelScope.launch { repository.setDone(item.id, done) }
    }

    fun toggleTimer(item: TaskItem) {
        viewModelScope.launch {
            if (item.isTimerRunning) repository.stopTimer(item.id)
            else repository.startTimer(item.id)
        }
    }

    fun delete(item: TaskItem) {
        viewModelScope.launch { repository.delete(item.id) }
    }

    fun deleteObjective(objective: Objective) {
        viewModelScope.launch { repository.deleteObjective(objective.id) }
    }

    fun saveReusableTask(item: TaskItem) {
        viewModelScope.launch { repository.saveReusableTask(item.id) }
    }

    fun useReusableTask(reusableTask: ReusableTask, objective: Objective) {
        viewModelScope.launch { repository.useReusableTask(reusableTask.id, objective.id) }
    }

    fun deleteReusableTask(reusableTask: ReusableTask) {
        viewModelScope.launch { repository.deleteReusableTask(reusableTask.id) }
    }

    fun saveRoutine(
        id: Long?,
        name: String,
        frequency: RoutineFrequency,
        nextRunAt: Long,
        customDays: Set<DayOfWeek>,
        taskIds: List<Long>,
    ) {
        viewModelScope.launch {
            repository.saveRoutine(id, name, frequency, nextRunAt, customDays, taskIds)
        }
    }

    fun updateRunningTimerStart(item: TaskItem, startedAt: Long) {
        viewModelScope.launch { repository.updateRunningTimerStart(item.id, startedAt) }
    }

    fun saveTimeEntry(
        id: Long?,
        taskId: Long,
        startedAt: Long,
        endedAt: Long,
    ) {
        viewModelScope.launch {
            repository.saveTimeEntry(id, taskId, startedAt, endedAt)
        }
    }

    fun deleteTimeEntry(entry: TimeEntry) {
        viewModelScope.launch { repository.deleteTimeEntry(entry) }
    }

    fun setRoutineEnabled(routine: Routine, enabled: Boolean) {
        viewModelScope.launch { repository.setRoutineEnabled(routine.id, enabled) }
    }

    fun startRoutine(progress: RoutineProgress) {
        viewModelScope.launch { repository.startRoutine(progress.runId) }
    }

    fun saveAnalyticsCsv(uri: Uri) {
        val csv = pendingAnalyticsCsv
        pendingAnalyticsCsv = null
        val result = runCatching {
            checkNotNull(csv) { "The export was lost" }
            openForWriting(uri).bufferedWriter(Charsets.UTF_8).use { it.write(csv) }
        }
        toast(if (result.isSuccess) "Analytics CSV saved" else "Could not save analytics CSV")
    }

    fun exportBackup(uri: Uri) = runBackup("Encrypted backup saved", "Backup failed") { password ->
        openForWriting(uri).use { repository.exportBackup(it, password) }
    }

    fun restoreBackup(uri: Uri) =
        runBackup("Backup restored successfully", "Restore failed") { password ->
            val input = getApplication<Application>().contentResolver.openInputStream(uri)
                ?: error("Unable to open the selected file.")
            input.use { repository.restoreBackup(it, password) }
        }

    private fun runBackup(
        success: String,
        failure: String,
        action: suspend (CharArray) -> Unit,
    ) {
        val password = pendingBackupPassword?.toCharArray()
        pendingBackupPassword = null
        if (password == null) {
            // Android closed the app while the file picker was open. Say so, or an empty file
            // could be mistaken for a backup.
            toast("$failure: the app was closed while you chose a file. Please try again.")
            return
        }
        _backupBusy.value = true
        viewModelScope.launch {
            // Leaving the screen must not stop a backup halfway through.
            val result = withContext(NonCancellable) { runCatching { action(password) } }
            password.fill('\u0000')
            _backupBusy.value = false
            toast(
                result.fold(
                    onSuccess = { success },
                    onFailure = { error -> "$failure: ${error.message ?: "unknown error"}" },
                ),
            )
        }
    }

    /** "wt" also truncates. Plain "w" can leave the end of a longer old file behind. */
    private fun openForWriting(uri: Uri): OutputStream =
        getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
            ?: error("Unable to open the selected file.")

    private fun toast(message: String) {
        Toast.makeText(getApplication(), message, Toast.LENGTH_LONG).show()
    }

    fun refresh() {
        viewModelScope.launch { repository.refresh() }
    }
}
