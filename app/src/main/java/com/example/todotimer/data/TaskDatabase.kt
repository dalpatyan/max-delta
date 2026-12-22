package com.example.todotimer.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.example.todotimer.util.TimeTracking
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.DayOfWeek
import java.util.UUID

class TaskDatabase(context: Context) : SQLiteOpenHelper(
    context,
    DATABASE_NAME,
    null,
    DATABASE_VERSION,
) {
    private val appContext = context.applicationContext

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        createObjectivesTable(db)
        db.execSQL(
            """
            CREATE TABLE $TABLE_TASKS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_OBJECTIVE_ID INTEGER NOT NULL REFERENCES $TABLE_OBJECTIVES($COL_ID) ON DELETE CASCADE,
                $COL_PARENT_ID INTEGER REFERENCES $TABLE_TASKS($COL_ID) ON DELETE CASCADE,
                $COL_TITLE TEXT NOT NULL,
                $COL_NOTE TEXT NOT NULL DEFAULT '',
                $COL_REMINDER_AT INTEGER,
                $COL_IS_DONE INTEGER NOT NULL DEFAULT 0,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_COMPLETED_AT INTEGER,
                $COL_TRACKED_MILLIS INTEGER NOT NULL DEFAULT 0,
                $COL_TIMER_STARTED_AT INTEGER,
                $COL_TIMER_ROUTINE_RUN_ID INTEGER,
                $COL_LONG_TIMER_REMINDED_AT INTEGER,
                $COL_REMINDER_NOTIFIED_AT INTEGER,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        createTaskIndexes(db)
        createReusableTasksTable(db)
        createRoutineTables(db)
        createTimeEntriesTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) migrateTasksIntoObjective(db)
        if (oldVersion < 3) addObjectiveTagsColumnIfMissing(db)
        if (oldVersion < 4) addUpdateTrackingAndTimeEntries(db)
        if (oldVersion < 5) createReusableTasksTable(db)
        if (oldVersion < 6) addRoutinesAndAttribution(db)
        if (oldVersion < 7) addVersionSevenFields(db)
        if (oldVersion < 8) addVersionEightFields(db)
    }

    fun exportEncryptedBackup(output: OutputStream, password: CharArray) {
        EncryptedBackupCodec.encrypt(ByteArrayInputStream(readSnapshot()), output, password)
    }

    /**
     * Copies a consistent database file while it stays open, because closing it would crash any
     * screen or widget that is reading. The transaction keeps writers out during the copy.
     */
    private fun readSnapshot(): ByteArray {
        val db = writableDatabase
        db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
            check(cursor.moveToFirst() && cursor.getInt(0) == 0) { "The database is busy." }
        }
        db.beginTransactionNonExclusive()
        try {
            return appContext.getDatabasePath(DATABASE_NAME).readBytes()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Authenticates and validates the replacement before touching the live database. If opening or
     * migrating the restored database fails, the previous database is moved back into place.
     */
    fun restoreEncryptedBackup(input: InputStream, password: CharArray) {
        val databaseFile = appContext.getDatabasePath(DATABASE_NAME)
        val databaseDirectory = requireNotNull(databaseFile.parentFile) {
            "The database directory is unavailable."
        }.apply { mkdirs() }
        val restoreFile = File(
            databaseDirectory,
            "$DATABASE_NAME.restore-${UUID.randomUUID()}.tmp",
        )
        val rollbackFile = File(
            databaseDirectory,
            "$DATABASE_NAME.rollback-${UUID.randomUUID()}.tmp",
        )
        var restored = false

        try {
            restoreFile.outputStream().use { output ->
                EncryptedBackupCodec.decrypt(input, output, password)
            }
            validateDatabaseFile(restoreFile)

            // SQLiteOpenHelper opens under this same lock, so nothing can reopen a half-swapped file.
            synchronized(this) {
                close()
                deleteSidecars(databaseFile)
                if (databaseFile.exists()) {
                    moveReplacing(databaseFile, rollbackFile)
                }
                moveReplacing(restoreFile, databaseFile)

                try {
                    val restoredDatabase = writableDatabase
                    checkDatabaseIntegrity(restoredDatabase)
                    restored = true
                } catch (error: Throwable) {
                    close()
                    databaseFile.delete()
                    deleteSidecars(databaseFile)
                    if (rollbackFile.exists()) {
                        moveReplacing(rollbackFile, databaseFile)
                        writableDatabase
                    }
                    throw error
                }
            }
        } finally {
            restoreFile.delete()
            if (restored) rollbackFile.delete()
        }
    }

    private fun validateDatabaseFile(file: File) {
        val database = try {
            SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY,
            )
        } catch (error: Throwable) {
            throw BackupException("The backup does not contain a valid Max Delta database.", error)
        }
        database.use { candidate ->
            val version = candidate.version
            if (version !in 1..DATABASE_VERSION) {
                throw BackupException(
                    if (version > DATABASE_VERSION) {
                        "This backup was created by a newer version of Max Delta."
                    } else {
                        "The backup does not contain a supported Max Delta database."
                    },
                )
            }
            val hasTasks = DatabaseUtils.longForQuery(
                candidate,
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
                arrayOf(TABLE_TASKS),
            ) == 1L
            if (!hasTasks) {
                throw BackupException("The backup does not contain Max Delta tasks.")
            }
            checkDatabaseIntegrity(candidate)
        }
    }

    private fun checkDatabaseIntegrity(database: SQLiteDatabase) {
        val result = database.rawQuery("PRAGMA integrity_check", null).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        if (result != "ok") {
            throw BackupException("The backup database is damaged.")
        }
    }

    private fun moveReplacing(source: File, destination: File) {
        try {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                destination.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun deleteSidecars(databaseFile: File) {
        File(databaseFile.path + "-wal").delete()
        File(databaseFile.path + "-shm").delete()
        File(databaseFile.path + "-journal").delete()
    }

    fun getObjectives(): List<Objective> = readableDatabase.query(
        TABLE_OBJECTIVES,
        OBJECTIVE_COLUMNS,
        null,
        null,
        null,
        null,
        "$COL_CREATED_AT DESC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    Objective(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                        title = cursor.getString(cursor.getColumnIndexOrThrow(COL_TITLE)),
                        tags = ObjectiveTags.decode(
                            cursor.getString(cursor.getColumnIndexOrThrow(COL_TAGS)),
                        ),
                        createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_CREATED_AT)),
                        updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_UPDATED_AT)),
                    ),
                )
            }
        }
    }

    fun insertObjective(title: String, tags: List<String>, nowMillis: Long): Long {
        val values = ContentValues().apply {
            put(COL_TITLE, title)
            put(COL_TAGS, ObjectiveTags.encode(tags))
            put(COL_CREATED_AT, nowMillis)
            put(COL_UPDATED_AT, nowMillis)
        }
        return writableDatabase.insertOrThrow(TABLE_OBJECTIVES, null, values)
    }

    fun updateObjective(id: Long, title: String, tags: List<String>, nowMillis: Long) {
        val values = ContentValues().apply {
            put(COL_TITLE, title)
            put(COL_TAGS, ObjectiveTags.encode(tags))
            put(COL_UPDATED_AT, nowMillis)
        }
        writableDatabase.update(TABLE_OBJECTIVES, values, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun getTaskIdsForObjective(objectiveId: Long): List<Long> = readableDatabase.query(
        TABLE_TASKS,
        arrayOf(COL_ID),
        "$COL_OBJECTIVE_ID = ?",
        arrayOf(objectiveId.toString()),
        null,
        null,
        null,
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    fun deleteObjective(id: Long, nowMillis: Long) = keepingRunProgress(nowMillis) { db ->
        db.delete(TABLE_OBJECTIVES, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun getAll(): List<TaskItem> = readableDatabase.query(
        TABLE_TASKS,
        TASK_COLUMNS,
        null,
        null,
        null,
        null,
        "$COL_IS_DONE ASC, $COL_CREATED_AT DESC",
    ).use { cursor -> cursor.readTasks() }

    fun getTimeEntries(): List<TimeEntry> = readableDatabase.query(
        TABLE_TIME_ENTRIES,
        TIME_ENTRY_COLUMNS,
        null,
        null,
        null,
        null,
        "$COL_ENTRY_STARTED_AT ASC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    TimeEntry(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                        taskId = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ENTRY_TASK_ID)),
                        startedAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ENTRY_STARTED_AT)),
                        endedAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ENTRY_ENDED_AT)),
                        routineId = cursor.getNullableLong(COL_ENTRY_ROUTINE_ID),
                        routineRunId = cursor.getNullableLong(COL_ENTRY_ROUTINE_RUN_ID),
                    ),
                )
            }
        }
    }

    fun saveTimeEntry(
        id: Long?,
        taskId: Long,
        startedAt: Long,
        endedAt: Long,
        nowMillis: Long,
    ): Long {
        require(endedAt > startedAt) { "End time must be after start time" }
        val db = writableDatabase
        db.beginTransaction()
        try {
            require(findById(db, taskId) != null) { "Task not found" }
            val values = ContentValues().apply {
                put(COL_ENTRY_TASK_ID, taskId)
                put(COL_ENTRY_STARTED_AT, startedAt)
                put(COL_ENTRY_ENDED_AT, endedAt)
            }
            val savedId = if (id == null) {
                db.insertOrThrow(TABLE_TIME_ENTRIES, null, values)
            } else {
                val updated = db.update(
                    TABLE_TIME_ENTRIES,
                    values,
                    "$COL_ID = ? AND $COL_ENTRY_TASK_ID = ?",
                    arrayOf(id.toString(), taskId.toString()),
                )
                require(updated == 1) { "Time entry not found" }
                id
            }
            refreshTrackedMillis(db, taskId, nowMillis)
            db.setTransactionSuccessful()
            return savedId
        } finally {
            db.endTransaction()
        }
    }

    fun deleteTimeEntry(id: Long, taskId: Long, nowMillis: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                TABLE_TIME_ENTRIES,
                "$COL_ID = ? AND $COL_ENTRY_TASK_ID = ?",
                arrayOf(id.toString(), taskId.toString()),
            )
            refreshTrackedMillis(db, taskId, nowMillis)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun updateRunningTimerStart(taskId: Long, startedAt: Long, nowMillis: Long): TaskItem? {
        require(startedAt <= nowMillis) { "Start time cannot be in the future" }
        val db = writableDatabase
        val current = findById(db, taskId) ?: return null
        if (!current.isTimerRunning) return null
        db.update(
            TABLE_TASKS,
            ContentValues().apply {
                put(COL_TIMER_STARTED_AT, startedAt)
                putNull(COL_LONG_TIMER_REMINDED_AT)
                put(COL_UPDATED_AT, nowMillis)
            },
            "$COL_ID = ?",
            arrayOf(taskId.toString()),
        )
        return findById(db, taskId)
    }

    fun claimLongTimerReminder(
        taskId: Long,
        expectedStartedAt: Long,
        nowMillis: Long,
    ): TaskItem? {
        val db = writableDatabase
        val current = findById(db, taskId) ?: return null
        if (
            current.timerStartedAt != expectedStartedAt ||
            current.longTimerRemindedAt != null ||
            current.isDone
        ) {
            return null
        }
        db.update(
            TABLE_TASKS,
            ContentValues().apply {
                put(COL_LONG_TIMER_REMINDED_AT, nowMillis)
                put(COL_UPDATED_AT, nowMillis)
            },
            "$COL_ID = ?",
            arrayOf(taskId.toString()),
        )
        return findById(db, taskId)
    }

    /** Returns the task if its reminder is due and has not been shown yet, and marks it as shown. */
    fun claimReminder(taskId: Long, nowMillis: Long): TaskItem? {
        val db = writableDatabase
        val current = findById(db, taskId) ?: return null
        val reminderAt = current.reminderAt ?: return null
        if (current.isDone || current.reminderNotifiedAt != null || reminderAt > nowMillis) return null
        db.update(
            TABLE_TASKS,
            ContentValues().apply { put(COL_REMINDER_NOTIFIED_AT, nowMillis) },
            "$COL_ID = ?",
            arrayOf(taskId.toString()),
        )
        return findById(db, taskId)
    }

    fun getReusableTasks(): List<ReusableTask> = readableDatabase.query(
        TABLE_REUSABLE_TASKS,
        REUSABLE_TASK_COLUMNS,
        null,
        null,
        null,
        null,
        "$COL_CREATED_AT DESC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    ReusableTask(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                        title = cursor.getString(cursor.getColumnIndexOrThrow(COL_TITLE)),
                        subtaskTitles = ReusableTaskCodec.decode(
                            cursor.getString(cursor.getColumnIndexOrThrow(COL_TEMPLATE_SUBTASKS)),
                        ),
                        createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_CREATED_AT)),
                    ),
                )
            }
        }
    }

    fun saveReusableTask(taskId: Long, nowMillis: Long): Long {
        val task = findById(taskId) ?: error("Task not found")
        require(task.parentTaskId == null) { "Only top-level tasks can become reusable" }
        val subtaskTitles = readableDatabase.query(
            TABLE_TASKS,
            arrayOf(COL_TITLE),
            "$COL_PARENT_ID = ?",
            arrayOf(taskId.toString()),
            null,
            null,
            "$COL_CREATED_AT ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        val values = ContentValues().apply {
            put(COL_TITLE, task.title)
            put(COL_TEMPLATE_SUBTASKS, ReusableTaskCodec.encode(subtaskTitles))
            put(COL_CREATED_AT, nowMillis)
        }
        return writableDatabase.insertOrThrow(TABLE_REUSABLE_TASKS, null, values)
    }

    fun instantiateReusableTask(
        reusableTaskId: Long,
        objectiveId: Long,
        nowMillis: Long,
    ): List<Long> {
        val reusableTask = readableDatabase.query(
            TABLE_REUSABLE_TASKS,
            REUSABLE_TASK_COLUMNS,
            "$COL_ID = ?",
            arrayOf(reusableTaskId.toString()),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) return emptyList()
            ReusableTask(
                id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                title = cursor.getString(cursor.getColumnIndexOrThrow(COL_TITLE)),
                subtaskTitles = ReusableTaskCodec.decode(
                    cursor.getString(cursor.getColumnIndexOrThrow(COL_TEMPLATE_SUBTASKS)),
                ),
                createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COL_CREATED_AT)),
            )
        }
        val db = writableDatabase
        val insertedIds = mutableListOf<Long>()
        db.beginTransaction()
        try {
            val parentId = insertTask(
                db = db,
                objectiveId = objectiveId,
                title = reusableTask.title,
                note = "",
                parentTaskId = null,
                reminderAt = null,
                nowMillis = nowMillis,
            )
            insertedIds += parentId
            reusableTask.subtaskTitles.forEachIndexed { index, title ->
                insertedIds += insertTask(
                    db = db,
                    objectiveId = objectiveId,
                    title = title,
                    note = "",
                    parentTaskId = parentId,
                    reminderAt = null,
                    nowMillis = nowMillis + index + 1L,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return insertedIds
    }

    fun deleteReusableTask(id: Long) {
        writableDatabase.delete(TABLE_REUSABLE_TASKS, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun getRoutines(): List<Routine> = readableDatabase.query(
        TABLE_ROUTINES,
        ROUTINE_COLUMNS,
        null,
        null,
        null,
        null,
        "$COL_ROUTINE_ENABLED DESC, $COL_ROUTINE_NEXT_RUN_AT ASC",
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(cursor.readRoutine(readableDatabase))
            }
        }
    }

    fun saveRoutine(
        id: Long?,
        name: String,
        frequency: RoutineFrequency,
        nextRunAt: Long,
        customDays: Set<DayOfWeek>,
        dayOfMonth: Int?,
        taskIds: List<Long>,
        nowMillis: Long,
    ): Long {
        require(taskIds.isNotEmpty()) { "A routine needs at least one task" }
        return keepingRunProgress(nowMillis) { db ->
            val values = ContentValues().apply {
                put(COL_ROUTINE_NAME, name)
                put(COL_ROUTINE_FREQUENCY, frequency.name)
                put(COL_ROUTINE_NEXT_RUN_AT, nextRunAt)
                put(COL_ROUTINE_CUSTOM_DAYS, RoutineDays.encode(customDays))
                put(COL_ROUTINE_DAY_OF_MONTH, dayOfMonth)
                put(COL_UPDATED_AT, nowMillis)
                if (id == null) {
                    put(COL_ROUTINE_ENABLED, 1)
                    put(COL_CREATED_AT, nowMillis)
                }
            }
            val routineId = if (id == null) {
                db.insertOrThrow(TABLE_ROUTINES, null, values)
            } else {
                db.update(TABLE_ROUTINES, values, "$COL_ID = ?", arrayOf(id.toString()))
                id
            }
            db.delete(TABLE_ROUTINE_STEPS, "$COL_STEP_ROUTINE_ID = ?", arrayOf(routineId.toString()))
            taskIds.distinct().forEachIndexed { position, taskId ->
                db.insertOrThrow(
                    TABLE_ROUTINE_STEPS,
                    null,
                    ContentValues().apply {
                        put(COL_STEP_ROUTINE_ID, routineId)
                        put(COL_STEP_TASK_ID, taskId)
                        put(COL_STEP_POSITION, position)
                    },
                )
            }
            routineId
        }
    }

    /**
     * Runs [change] in a transaction. A run stores its progress as an index into the routine's
     * steps, so when [change] adds, removes, or reorders steps, this keeps unfinished runs on the
     * same task, or finishes them if no open step is left.
     */
    private fun <T> keepingRunProgress(nowMillis: Long, change: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val runsBefore = openRunIds(db).mapNotNull { routineProgress(db, it) }
            val result = change(db)
            runsBefore.forEach { run ->
                val taskIds = routineTaskIds(db, run.routineId)
                if (taskIds == run.taskIds) return@forEach
                val candidates = run.taskIds.drop(run.currentPosition) + taskIds
                val nextTaskId = candidates.firstOrNull { taskId ->
                    taskId in taskIds && findById(db, taskId)?.isDone == false
                }
                moveRunTo(db, run.runId, nextTaskId?.let(taskIds::indexOf), nowMillis)
            }
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    /** Moves a run to the step at [position], or finishes it when there is no step left. */
    private fun moveRunTo(db: SQLiteDatabase, runId: Long, position: Int?, nowMillis: Long) {
        db.update(
            TABLE_ROUTINE_RUNS,
            ContentValues().apply {
                if (position == null) put(COL_RUN_COMPLETED_AT, nowMillis)
                else put(COL_RUN_CURRENT_POSITION, position)
            },
            "$COL_ID = ?",
            arrayOf(runId.toString()),
        )
    }

    private fun openRunIds(db: SQLiteDatabase): List<Long> = db.rawQuery(
        "SELECT rr.$COL_ID FROM $TABLE_ROUTINE_RUNS rr " +
            "WHERE rr.$COL_RUN_COMPLETED_AT IS NULL AND $RUN_IS_LATEST_FOR_ROUTINE",
        null,
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    fun getLatestRoutineRunId(): Long = DatabaseUtils.longForQuery(
        readableDatabase,
        "SELECT COALESCE(MAX($COL_ID), 0) FROM $TABLE_ROUTINE_RUNS",
        null,
    )

    fun appendTaskToRoutines(
        taskId: Long,
        routineIds: Set<Long>,
        nowMillis: Long,
    ) {
        if (routineIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            routineIds.forEach { routineId ->
                val position = DatabaseUtils.longForQuery(
                    db,
                    "SELECT COALESCE(MAX($COL_STEP_POSITION) + 1, 0) " +
                        "FROM $TABLE_ROUTINE_STEPS WHERE $COL_STEP_ROUTINE_ID = ?",
                    arrayOf(routineId.toString()),
                )
                val inserted = db.insertWithOnConflict(
                    TABLE_ROUTINE_STEPS,
                    null,
                    ContentValues().apply {
                        put(COL_STEP_ROUTINE_ID, routineId)
                        put(COL_STEP_TASK_ID, taskId)
                        put(COL_STEP_POSITION, position)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (inserted >= 0L) {
                    db.update(
                        TABLE_ROUTINES,
                        ContentValues().apply { put(COL_UPDATED_AT, nowMillis) },
                        "$COL_ID = ?",
                        arrayOf(routineId.toString()),
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setRoutineEnabled(id: Long, enabled: Boolean, nowMillis: Long) {
        val db = writableDatabase
        val routine = findRoutineById(db, id) ?: return
        db.update(
            TABLE_ROUTINES,
            ContentValues().apply {
                put(COL_ROUTINE_ENABLED, if (enabled) 1 else 0)
                // Occurrences missed while paused must not fire the moment it is resumed.
                if (enabled) put(COL_ROUTINE_NEXT_RUN_AT, routine.nextRunAfter(nowMillis))
                put(COL_UPDATED_AT, nowMillis)
            },
            "$COL_ID = ?",
            arrayOf(id.toString()),
        )
    }

    fun activateRoutine(
        routineId: Long,
        scheduledAt: Long,
        nowMillis: Long,
    ): RoutineProgress? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val routine = findRoutineById(db, routineId) ?: return null
            if (!routine.isEnabled || routine.taskIds.isEmpty()) return null

            val runValues = ContentValues().apply {
                put(COL_RUN_ROUTINE_ID, routineId)
                put(COL_RUN_SCHEDULED_AT, scheduledAt)
                put(COL_RUN_CURRENT_POSITION, 0)
            }
            val insertedRunId = db.insertWithOnConflict(
                TABLE_ROUTINE_RUNS,
                null,
                runValues,
                SQLiteDatabase.CONFLICT_IGNORE,
            )
            val runId = if (insertedRunId >= 0L) insertedRunId else {
                DatabaseUtils.longForQuery(
                    db,
                    "SELECT $COL_ID FROM $TABLE_ROUTINE_RUNS " +
                        "WHERE $COL_RUN_ROUTINE_ID = ? AND $COL_RUN_SCHEDULED_AT = ?",
                    arrayOf(routineId.toString(), scheduledAt.toString()),
                )
            }
            if (insertedRunId >= 0L) {
                routine.taskIds.forEach { taskId ->
                    val task = findById(db, taskId) ?: return@forEach
                    recordRunningSession(db, task, nowMillis)
                    db.update(
                        TABLE_TASKS,
                        ContentValues().apply {
                            put(
                                COL_TRACKED_MILLIS,
                                TimeTracking.totalAt(
                                    task.trackedMillis,
                                    task.timerStartedAt,
                                    nowMillis,
                                ),
                            )
                            if (task.isDone) skipPastReminder(task, nowMillis)
                            put(COL_IS_DONE, 0)
                            putNull(COL_COMPLETED_AT)
                            putNull(COL_TIMER_STARTED_AT)
                            putNull(COL_TIMER_ROUTINE_RUN_ID)
                            putNull(COL_LONG_TIMER_REMINDED_AT)
                            put(COL_UPDATED_AT, nowMillis)
                        },
                        "$COL_ID = ?",
                        arrayOf(taskId.toString()),
                    )
                }
            }
            // Always move on, even if this occurrence already ran. A time left in the past would
            // make its alarm fire again immediately, over and over.
            db.update(
                TABLE_ROUTINES,
                ContentValues().apply {
                    put(
                        COL_ROUTINE_NEXT_RUN_AT,
                        routine.nextRunAfter(maxOf(nowMillis, scheduledAt)),
                    )
                    put(COL_UPDATED_AT, nowMillis)
                },
                "$COL_ID = ?",
                arrayOf(routineId.toString()),
            )
            db.setTransactionSuccessful()
            return routineProgress(db, runId)
        } finally {
            db.endTransaction()
        }
    }

    fun getActiveRoutineProgress(): RoutineProgress? = readableDatabase.rawQuery(
        """
        SELECT rr.$COL_ID
        FROM $TABLE_ROUTINE_RUNS rr
        WHERE rr.$COL_RUN_COMPLETED_AT IS NULL
          AND $RUN_IS_LATEST_FOR_ROUTINE
        ORDER BY CASE
                     WHEN rr.$COL_ID = (
                         SELECT $COL_TIMER_ROUTINE_RUN_ID FROM $TABLE_TASKS
                         WHERE $COL_TIMER_STARTED_AT IS NOT NULL LIMIT 1
                     ) THEN 0
                     WHEN rr.$COL_RUN_STARTED_AT IS NOT NULL THEN 1
                     ELSE 2
                 END,
                 rr.$COL_RUN_SCHEDULED_AT DESC
        LIMIT 1
        """.trimIndent(),
        null,
    ).use { cursor ->
        if (cursor.moveToFirst()) routineProgress(readableDatabase, cursor.getLong(0)) else null
    }

    fun getReadyRoutineProgress(): RoutineProgress? = readableDatabase.rawQuery(
        """
        SELECT rr.$COL_ID
        FROM $TABLE_ROUTINE_RUNS rr
        INNER JOIN $TABLE_ROUTINES r ON r.$COL_ID = rr.$COL_RUN_ROUTINE_ID
        WHERE rr.$COL_RUN_COMPLETED_AT IS NULL
          AND rr.$COL_RUN_STARTED_AT IS NULL
          AND r.$COL_ROUTINE_ENABLED = 1
          AND $RUN_IS_LATEST_FOR_ROUTINE
        ORDER BY rr.$COL_ID DESC
        LIMIT 1
        """.trimIndent(),
        null,
    ).use { cursor ->
        if (cursor.moveToFirst()) routineProgress(readableDatabase, cursor.getLong(0)) else null
    }

    fun startRoutineRun(runId: Long, nowMillis: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val progress = routineProgress(db, runId) ?: return
            val taskId = progress.currentTaskId ?: return
            db.execSQL(
                "UPDATE $TABLE_ROUTINE_RUNS SET $COL_RUN_STARTED_AT = " +
                    "COALESCE($COL_RUN_STARTED_AT, ?) WHERE $COL_ID = ?",
                arrayOf(nowMillis, runId),
            )
            startTimer(db, taskId, nowMillis, runId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun advanceActiveRoutinesForTasks(taskIds: Collection<Long>, nowMillis: Long) {
        if (taskIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            openRunIds(db).forEach { runId ->
                val progress = routineProgress(db, runId) ?: return@forEach
                val currentTaskId = progress.currentTaskId ?: return@forEach
                if (currentTaskId !in taskIds) return@forEach
                val nextPosition = progress.taskIds.indices.firstOrNull { position ->
                    position > progress.currentPosition &&
                        findById(db, progress.taskIds[position])?.isDone == false
                }
                moveRunTo(db, runId, nextPosition, nowMillis)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getPendingTaskCount(): Int = DatabaseUtils.longForQuery(
        readableDatabase,
        "SELECT COUNT(*) FROM $TABLE_TASKS WHERE $COL_IS_DONE = 0",
        null,
    ).toInt()

    fun getPendingTaskSummaries(limit: Int): List<PendingTaskSummary> = readableDatabase.rawQuery(
        """
        SELECT t.$COL_ID, t.$COL_TITLE, o.$COL_TITLE AS objective_title,
               t.$COL_PARENT_ID, t.$COL_REMINDER_AT
        FROM $TABLE_TASKS t
        INNER JOIN $TABLE_OBJECTIVES o ON o.$COL_ID = t.$COL_OBJECTIVE_ID
        WHERE t.$COL_IS_DONE = 0
        ORDER BY CASE
                     WHEN t.$COL_TIMER_STARTED_AT IS NOT NULL THEN 0
                     WHEN t.$COL_REMINDER_AT IS NOT NULL THEN 1
                     ELSE 2
                 END,
                 t.$COL_REMINDER_AT ASC,
                 t.$COL_UPDATED_AT DESC
        LIMIT ?
        """.trimIndent(),
        arrayOf(limit.toString()),
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    PendingTaskSummary(
                        id = cursor.getLong(0),
                        title = cursor.getString(1),
                        objectiveTitle = cursor.getString(2),
                        isSubtask = !cursor.isNull(3),
                        reminderAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                    ),
                )
            }
        }
    }

    fun findById(id: Long): TaskItem? = findById(readableDatabase, id)

    fun insert(
        objectiveId: Long,
        title: String,
        note: String,
        parentTaskId: Long?,
        reminderAt: Long?,
        nowMillis: Long,
    ): Long = insertTask(
        db = writableDatabase,
        objectiveId = objectiveId,
        title = title,
        note = note,
        parentTaskId = parentTaskId,
        reminderAt = reminderAt,
        nowMillis = nowMillis,
    )

    private fun insertTask(
        db: SQLiteDatabase,
        objectiveId: Long,
        title: String,
        note: String,
        parentTaskId: Long?,
        reminderAt: Long?,
        nowMillis: Long,
    ): Long {
        val values = ContentValues().apply {
            put(COL_OBJECTIVE_ID, objectiveId)
            put(COL_TITLE, title)
            put(COL_NOTE, note)
            putNullableLong(COL_PARENT_ID, parentTaskId)
            putNullableLong(COL_REMINDER_AT, reminderAt)
            put(COL_CREATED_AT, nowMillis)
            put(COL_UPDATED_AT, nowMillis)
        }
        return db.insertOrThrow(TABLE_TASKS, null, values)
    }

    fun update(id: Long, title: String, note: String, reminderAt: Long?, nowMillis: Long) {
        val db = writableDatabase
        val current = findById(db, id) ?: return
        val values = ContentValues().apply {
            put(COL_TITLE, title)
            put(COL_NOTE, note)
            putNullableLong(COL_REMINDER_AT, reminderAt)
            if (reminderAt != current.reminderAt) putNull(COL_REMINDER_NOTIFIED_AT)
            put(COL_UPDATED_AT, nowMillis)
        }
        db.update(TABLE_TASKS, values, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun setDone(id: Long, done: Boolean, nowMillis: Long): List<Long> {
        val db = writableDatabase
        val affectedIds = mutableListOf<Long>()
        db.beginTransaction()
        try {
            val target = findById(db, id) ?: return emptyList()
            affectedIds += id
            if (done && target.parentTaskId == null) {
                db.query(
                    TABLE_TASKS,
                    arrayOf(COL_ID),
                    "$COL_PARENT_ID = ?",
                    arrayOf(id.toString()),
                    null,
                    null,
                    null,
                ).use { cursor ->
                    while (cursor.moveToNext()) affectedIds += cursor.getLong(0)
                }
            }

            affectedIds.forEach { affectedId ->
                val current = findById(db, affectedId) ?: return@forEach
                val values = ContentValues().apply {
                    put(COL_IS_DONE, if (done) 1 else 0)
                    if (done) {
                        recordRunningSession(db, current, nowMillis)
                        put(
                            COL_TRACKED_MILLIS,
                            TimeTracking.totalAt(
                                current.trackedMillis,
                                current.timerStartedAt,
                                nowMillis,
                            ),
                        )
                        putNull(COL_TIMER_STARTED_AT)
                        putNull(COL_TIMER_ROUTINE_RUN_ID)
                        putNull(COL_LONG_TIMER_REMINDED_AT)
                        put(COL_COMPLETED_AT, nowMillis)
                    } else {
                        if (current.isDone) skipPastReminder(current, nowMillis)
                        putNull(COL_COMPLETED_AT)
                    }
                    put(COL_UPDATED_AT, nowMillis)
                }
                db.update(TABLE_TASKS, values, "$COL_ID = ?", arrayOf(affectedId.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return affectedIds
    }

    fun startTimer(id: Long, nowMillis: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val routineRunId = resolveRoutineRunForTask(db, id, nowMillis)
            startTimer(db, id, nowMillis, routineRunId)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun startTimer(
        db: SQLiteDatabase,
        id: Long,
        nowMillis: Long,
        routineRunId: Long?,
    ) {
        db.query(
            TABLE_TASKS,
            TASK_COLUMNS,
            "$COL_TIMER_STARTED_AT IS NOT NULL",
            null,
            null,
            null,
            null,
        ).use { cursor ->
            cursor.readTasks().forEach { runningTask ->
                recordRunningSession(db, runningTask, nowMillis)
                val values = ContentValues().apply {
                    put(
                        COL_TRACKED_MILLIS,
                        TimeTracking.totalAt(
                            runningTask.trackedMillis,
                            runningTask.timerStartedAt,
                            nowMillis,
                        ),
                    )
                    putNull(COL_TIMER_STARTED_AT)
                    putNull(COL_TIMER_ROUTINE_RUN_ID)
                    putNull(COL_LONG_TIMER_REMINDED_AT)
                    put(COL_UPDATED_AT, nowMillis)
                }
                db.update(TABLE_TASKS, values, "$COL_ID = ?", arrayOf(runningTask.id.toString()))
            }
        }

        val target = findById(db, id)
        if (target != null && !target.isDone) {
            val values = ContentValues().apply {
                put(COL_TIMER_STARTED_AT, nowMillis)
                putNullableLong(COL_TIMER_ROUTINE_RUN_ID, routineRunId)
                putNull(COL_LONG_TIMER_REMINDED_AT)
                put(COL_UPDATED_AT, nowMillis)
            }
            db.update(TABLE_TASKS, values, "$COL_ID = ?", arrayOf(id.toString()))
        }
    }

    fun stopTimer(id: Long, nowMillis: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val current = findById(db, id) ?: return
            if (current.timerStartedAt == null) return
            recordRunningSession(db, current, nowMillis)
            val values = ContentValues().apply {
                put(
                    COL_TRACKED_MILLIS,
                    TimeTracking.totalAt(
                        current.trackedMillis,
                        current.timerStartedAt,
                        nowMillis,
                    ),
                )
                putNull(COL_TIMER_STARTED_AT)
                putNull(COL_TIMER_ROUTINE_RUN_ID)
                putNull(COL_LONG_TIMER_REMINDED_AT)
                put(COL_UPDATED_AT, nowMillis)
            }
            db.update(TABLE_TASKS, values, "$COL_ID = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getItemAndChildIds(id: Long): List<Long> {
        val ids = mutableListOf(id)
        readableDatabase.query(
            TABLE_TASKS,
            arrayOf(COL_ID),
            "$COL_PARENT_ID = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { cursor -> while (cursor.moveToNext()) ids += cursor.getLong(0) }
        return ids
    }

    fun delete(id: Long, nowMillis: Long) = keepingRunProgress(nowMillis) { db ->
        db.delete(TABLE_TASKS, "$COL_ID = ?", arrayOf(id.toString()))
    }

    /** A reminder that came due while the task was done must not go off when the task reopens. */
    private fun ContentValues.skipPastReminder(task: TaskItem, nowMillis: Long) {
        val reminderAt = task.reminderAt ?: return
        if (task.reminderNotifiedAt == null && reminderAt <= nowMillis) {
            put(COL_REMINDER_NOTIFIED_AT, nowMillis)
        }
    }

    private fun recordRunningSession(db: SQLiteDatabase, task: TaskItem, nowMillis: Long) {
        val startedAt = task.timerStartedAt ?: return
        val endedAt = nowMillis.coerceAtLeast(startedAt)
        if (endedAt <= startedAt) return
        val values = ContentValues().apply {
            put(COL_ENTRY_TASK_ID, task.id)
            put(COL_ENTRY_STARTED_AT, startedAt)
            put(COL_ENTRY_ENDED_AT, endedAt)
            task.timerRoutineRunId?.let { runId ->
                put(COL_ENTRY_ROUTINE_RUN_ID, runId)
                routineIdForRun(db, runId)?.let { put(COL_ENTRY_ROUTINE_ID, it) }
            }
        }
        db.insertOrThrow(TABLE_TIME_ENTRIES, null, values)
    }

    private fun refreshTrackedMillis(db: SQLiteDatabase, taskId: Long, nowMillis: Long) {
        val trackedMillis = DatabaseUtils.longForQuery(
            db,
            "SELECT COALESCE(SUM($COL_ENTRY_ENDED_AT - $COL_ENTRY_STARTED_AT), 0) " +
                "FROM $TABLE_TIME_ENTRIES WHERE $COL_ENTRY_TASK_ID = ?",
            arrayOf(taskId.toString()),
        )
        db.update(
            TABLE_TASKS,
            ContentValues().apply {
                put(COL_TRACKED_MILLIS, trackedMillis)
                put(COL_UPDATED_AT, nowMillis)
            },
            "$COL_ID = ?",
            arrayOf(taskId.toString()),
        )
    }

    private fun findById(db: SQLiteDatabase, id: Long): TaskItem? = db.query(
        TABLE_TASKS,
        TASK_COLUMNS,
        "$COL_ID = ?",
        arrayOf(id.toString()),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.readTask() else null }

    private fun findRoutineById(db: SQLiteDatabase, id: Long): Routine? = db.query(
        TABLE_ROUTINES,
        ROUTINE_COLUMNS,
        "$COL_ID = ?",
        arrayOf(id.toString()),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.readRoutine(db) else null }

    private fun Cursor.readRoutine(db: SQLiteDatabase): Routine {
        val routineId = getLong(getColumnIndexOrThrow(COL_ID))
        return Routine(
            id = routineId,
            name = getString(getColumnIndexOrThrow(COL_ROUTINE_NAME)),
            frequency = RoutineFrequency.valueOf(
                getString(getColumnIndexOrThrow(COL_ROUTINE_FREQUENCY)),
            ),
            nextRunAt = getLong(getColumnIndexOrThrow(COL_ROUTINE_NEXT_RUN_AT)),
            isEnabled = getInt(getColumnIndexOrThrow(COL_ROUTINE_ENABLED)) == 1,
            taskIds = routineTaskIds(db, routineId),
            customDays = RoutineDays.decode(
                getString(getColumnIndexOrThrow(COL_ROUTINE_CUSTOM_DAYS)),
            ),
            dayOfMonth = getNullableLong(COL_ROUTINE_DAY_OF_MONTH)?.toInt(),
            createdAt = getLong(getColumnIndexOrThrow(COL_CREATED_AT)),
            updatedAt = getLong(getColumnIndexOrThrow(COL_UPDATED_AT)),
        )
    }

    private fun routineTaskIds(db: SQLiteDatabase, routineId: Long): List<Long> = db.query(
        TABLE_ROUTINE_STEPS,
        arrayOf(COL_STEP_TASK_ID),
        "$COL_STEP_ROUTINE_ID = ?",
        arrayOf(routineId.toString()),
        null,
        null,
        "$COL_STEP_POSITION ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getLong(0)) } }

    private fun routineProgress(db: SQLiteDatabase, runId: Long): RoutineProgress? {
        return db.rawQuery(
            """
            SELECT rr.$COL_RUN_ROUTINE_ID,
                   r.$COL_ROUTINE_NAME,
                   rr.$COL_RUN_SCHEDULED_AT,
                   rr.$COL_RUN_STARTED_AT,
                   rr.$COL_RUN_CURRENT_POSITION
            FROM $TABLE_ROUTINE_RUNS rr
            INNER JOIN $TABLE_ROUTINES r ON r.$COL_ID = rr.$COL_RUN_ROUTINE_ID
            WHERE rr.$COL_ID = ? AND rr.$COL_RUN_COMPLETED_AT IS NULL
            LIMIT 1
            """.trimIndent(),
            arrayOf(runId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val routineId = cursor.getLong(0)
            RoutineProgress(
                runId = runId,
                routineId = routineId,
                routineName = cursor.getString(1),
                scheduledAt = cursor.getLong(2),
                startedAt = if (cursor.isNull(3)) null else cursor.getLong(3),
                currentPosition = cursor.getInt(4),
                taskIds = routineTaskIds(db, routineId),
            )
        }
    }

    private fun resolveRoutineRunForTask(
        db: SQLiteDatabase,
        taskId: Long,
        nowMillis: Long,
    ): Long? {
        return db.rawQuery(
            """
            SELECT rr.$COL_ID
            FROM $TABLE_ROUTINE_RUNS rr
            INNER JOIN $TABLE_ROUTINE_STEPS rs
                ON rs.$COL_STEP_ROUTINE_ID = rr.$COL_RUN_ROUTINE_ID
               AND rr.$COL_RUN_CURRENT_POSITION = (
                   SELECT COUNT(*) FROM $TABLE_ROUTINE_STEPS earlier
                   WHERE earlier.$COL_STEP_ROUTINE_ID = rs.$COL_STEP_ROUTINE_ID
                     AND earlier.$COL_STEP_POSITION < rs.$COL_STEP_POSITION
               )
            WHERE rr.$COL_RUN_COMPLETED_AT IS NULL
              AND rs.$COL_STEP_TASK_ID = ?
              AND $RUN_IS_LATEST_FOR_ROUTINE
            ORDER BY CASE WHEN rr.$COL_RUN_STARTED_AT IS NOT NULL THEN 0 ELSE 1 END,
                     rr.$COL_RUN_SCHEDULED_AT DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(taskId.toString()),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            cursor.getLong(0).also { runId ->
                db.execSQL(
                    "UPDATE $TABLE_ROUTINE_RUNS SET $COL_RUN_STARTED_AT = " +
                        "COALESCE($COL_RUN_STARTED_AT, ?) WHERE $COL_ID = ?",
                    arrayOf(nowMillis, runId),
                )
            }
        }
    }

    private fun routineIdForRun(db: SQLiteDatabase, runId: Long): Long? = db.query(
        TABLE_ROUTINE_RUNS,
        arrayOf(COL_RUN_ROUTINE_ID),
        "$COL_ID = ?",
        arrayOf(runId.toString()),
        null,
        null,
        null,
        "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    private fun Cursor.readTasks(): List<TaskItem> = buildList {
        while (moveToNext()) add(readTask())
    }

    private fun Cursor.readTask(): TaskItem = TaskItem(
        id = getLong(getColumnIndexOrThrow(COL_ID)),
        objectiveId = getLong(getColumnIndexOrThrow(COL_OBJECTIVE_ID)),
        parentTaskId = getNullableLong(COL_PARENT_ID),
        title = getString(getColumnIndexOrThrow(COL_TITLE)),
        note = getString(getColumnIndexOrThrow(COL_NOTE)),
        reminderAt = getNullableLong(COL_REMINDER_AT),
        isDone = getInt(getColumnIndexOrThrow(COL_IS_DONE)) == 1,
        createdAt = getLong(getColumnIndexOrThrow(COL_CREATED_AT)),
        completedAt = getNullableLong(COL_COMPLETED_AT),
        trackedMillis = getLong(getColumnIndexOrThrow(COL_TRACKED_MILLIS)),
        timerStartedAt = getNullableLong(COL_TIMER_STARTED_AT),
        timerRoutineRunId = getNullableLong(COL_TIMER_ROUTINE_RUN_ID),
        longTimerRemindedAt = getNullableLong(COL_LONG_TIMER_REMINDED_AT),
        reminderNotifiedAt = getNullableLong(COL_REMINDER_NOTIFIED_AT),
        updatedAt = getLong(getColumnIndexOrThrow(COL_UPDATED_AT)),
    )

    private fun Cursor.getNullableLong(columnName: String): Long? {
        val index = getColumnIndexOrThrow(columnName)
        return if (isNull(index)) null else getLong(index)
    }

    private fun ContentValues.putNullableLong(key: String, value: Long?) {
        if (value == null) putNull(key) else put(key, value)
    }

    private fun createObjectivesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_OBJECTIVES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TITLE TEXT NOT NULL,
                $COL_TAGS TEXT NOT NULL DEFAULT '',
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createTaskIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX index_tasks_objective_id ON $TABLE_TASKS($COL_OBJECTIVE_ID)")
        db.execSQL("CREATE INDEX index_tasks_parent_id ON $TABLE_TASKS($COL_PARENT_ID)")
        db.execSQL("CREATE INDEX index_tasks_reminder_at ON $TABLE_TASKS($COL_REMINDER_AT)")
    }

    private fun createTimeEntriesTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_TIME_ENTRIES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_ENTRY_TASK_ID INTEGER NOT NULL REFERENCES $TABLE_TASKS($COL_ID) ON DELETE CASCADE,
                $COL_ENTRY_STARTED_AT INTEGER NOT NULL,
                $COL_ENTRY_ENDED_AT INTEGER NOT NULL,
                $COL_ENTRY_ROUTINE_ID INTEGER REFERENCES $TABLE_ROUTINES($COL_ID),
                $COL_ENTRY_ROUTINE_RUN_ID INTEGER REFERENCES $TABLE_ROUTINE_RUNS($COL_ID)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_time_entries_task_id " +
                "ON $TABLE_TIME_ENTRIES($COL_ENTRY_TASK_ID)",
        )
    }

    private fun createReusableTasksTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_REUSABLE_TASKS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TITLE TEXT NOT NULL,
                $COL_TEMPLATE_SUBTASKS TEXT NOT NULL DEFAULT '',
                $COL_CREATED_AT INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createRoutineTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_ROUTINES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_ROUTINE_NAME TEXT NOT NULL,
                $COL_ROUTINE_FREQUENCY TEXT NOT NULL,
                $COL_ROUTINE_NEXT_RUN_AT INTEGER NOT NULL,
                $COL_ROUTINE_CUSTOM_DAYS TEXT NOT NULL DEFAULT '',
                $COL_ROUTINE_DAY_OF_MONTH INTEGER,
                $COL_ROUTINE_ENABLED INTEGER NOT NULL DEFAULT 1,
                $COL_CREATED_AT INTEGER NOT NULL,
                $COL_UPDATED_AT INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_ROUTINE_STEPS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_STEP_ROUTINE_ID INTEGER NOT NULL
                    REFERENCES $TABLE_ROUTINES($COL_ID) ON DELETE CASCADE,
                $COL_STEP_TASK_ID INTEGER NOT NULL
                    REFERENCES $TABLE_TASKS($COL_ID) ON DELETE CASCADE,
                $COL_STEP_POSITION INTEGER NOT NULL,
                UNIQUE($COL_STEP_ROUTINE_ID, $COL_STEP_TASK_ID)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_ROUTINE_RUNS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_RUN_ROUTINE_ID INTEGER NOT NULL
                    REFERENCES $TABLE_ROUTINES($COL_ID) ON DELETE CASCADE,
                $COL_RUN_SCHEDULED_AT INTEGER NOT NULL,
                $COL_RUN_STARTED_AT INTEGER,
                $COL_RUN_COMPLETED_AT INTEGER,
                $COL_RUN_CURRENT_POSITION INTEGER NOT NULL DEFAULT 0,
                UNIQUE($COL_RUN_ROUTINE_ID, $COL_RUN_SCHEDULED_AT)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_routine_steps_routine_id " +
                "ON $TABLE_ROUTINE_STEPS($COL_STEP_ROUTINE_ID)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS index_routine_runs_routine_id " +
                "ON $TABLE_ROUTINE_RUNS($COL_RUN_ROUTINE_ID)",
        )
    }

    private fun migrateTasksIntoObjective(db: SQLiteDatabase) {
        createObjectivesTable(db)
        db.execSQL(
            "ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_OBJECTIVE_ID " +
                "INTEGER REFERENCES $TABLE_OBJECTIVES($COL_ID) ON DELETE CASCADE",
        )
        if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM $TABLE_TASKS", null) > 0L) {
            val values = ContentValues().apply {
                put(COL_TITLE, "Imported tasks")
                put(COL_CREATED_AT, System.currentTimeMillis())
                put(COL_UPDATED_AT, System.currentTimeMillis())
            }
            val objectiveId = db.insertOrThrow(TABLE_OBJECTIVES, null, values)
            val taskValues = ContentValues().apply { put(COL_OBJECTIVE_ID, objectiveId) }
            db.update(TABLE_TASKS, taskValues, null, null)
        }
        db.execSQL("CREATE INDEX index_tasks_objective_id ON $TABLE_TASKS($COL_OBJECTIVE_ID)")
    }

    private fun addObjectiveTagsColumnIfMissing(db: SQLiteDatabase) {
        if (!hasColumn(db, TABLE_OBJECTIVES, COL_TAGS)) {
            db.execSQL(
                "ALTER TABLE $TABLE_OBJECTIVES ADD COLUMN $COL_TAGS TEXT NOT NULL DEFAULT ''",
            )
        }
    }

    private fun addUpdateTrackingAndTimeEntries(db: SQLiteDatabase) {
        if (!hasColumn(db, TABLE_OBJECTIVES, COL_UPDATED_AT)) {
            db.execSQL(
                "ALTER TABLE $TABLE_OBJECTIVES ADD COLUMN $COL_UPDATED_AT " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "UPDATE $TABLE_OBJECTIVES SET $COL_UPDATED_AT = $COL_CREATED_AT " +
                    "WHERE $COL_UPDATED_AT = 0",
            )
        }
        if (!hasColumn(db, TABLE_TASKS, COL_UPDATED_AT)) {
            db.execSQL(
                "ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_UPDATED_AT " +
                    "INTEGER NOT NULL DEFAULT 0",
            )
            db.execSQL(
                "UPDATE $TABLE_TASKS SET $COL_UPDATED_AT = " +
                    "COALESCE($COL_COMPLETED_AT, $COL_TIMER_STARTED_AT, $COL_CREATED_AT) " +
                    "WHERE $COL_UPDATED_AT = 0",
            )
        }
        // Time entries reference these tables, and SQLite rejects the insert below without them.
        createRoutineTables(db)
        createTimeEntriesTable(db)
        db.execSQL(
            """
            INSERT INTO $TABLE_TIME_ENTRIES (
                $COL_ENTRY_TASK_ID,
                $COL_ENTRY_STARTED_AT,
                $COL_ENTRY_ENDED_AT
            )
            SELECT $COL_ID,
                   MAX(0, $COL_UPDATED_AT - $COL_TRACKED_MILLIS),
                   $COL_UPDATED_AT
            FROM $TABLE_TASKS
            WHERE $COL_TRACKED_MILLIS > 0
            """.trimIndent(),
        )
    }

    private fun addRoutinesAndAttribution(db: SQLiteDatabase) {
        createRoutineTables(db)
        if (!hasColumn(db, TABLE_TASKS, COL_TIMER_ROUTINE_RUN_ID)) {
            db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_TIMER_ROUTINE_RUN_ID INTEGER")
        }
        if (!hasColumn(db, TABLE_TIME_ENTRIES, COL_ENTRY_ROUTINE_ID)) {
            db.execSQL("ALTER TABLE $TABLE_TIME_ENTRIES ADD COLUMN $COL_ENTRY_ROUTINE_ID INTEGER")
        }
        if (!hasColumn(db, TABLE_TIME_ENTRIES, COL_ENTRY_ROUTINE_RUN_ID)) {
            db.execSQL("ALTER TABLE $TABLE_TIME_ENTRIES ADD COLUMN $COL_ENTRY_ROUTINE_RUN_ID INTEGER")
        }
    }

    private fun addVersionSevenFields(db: SQLiteDatabase) {
        if (!hasColumn(db, TABLE_TASKS, COL_NOTE)) {
            db.execSQL(
                "ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_NOTE TEXT NOT NULL DEFAULT ''",
            )
        }
        if (!hasColumn(db, TABLE_TASKS, COL_LONG_TIMER_REMINDED_AT)) {
            db.execSQL(
                "ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_LONG_TIMER_REMINDED_AT INTEGER",
            )
        }
        if (!hasColumn(db, TABLE_ROUTINES, COL_ROUTINE_CUSTOM_DAYS)) {
            db.execSQL(
                "ALTER TABLE $TABLE_ROUTINES ADD COLUMN $COL_ROUTINE_CUSTOM_DAYS " +
                    "TEXT NOT NULL DEFAULT ''",
            )
        }
    }

    private fun addVersionEightFields(db: SQLiteDatabase) {
        if (!hasColumn(db, TABLE_TASKS, COL_REMINDER_NOTIFIED_AT)) {
            db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN $COL_REMINDER_NOTIFIED_AT INTEGER")
            // Earlier versions kept no record, so treat every past reminder as already shown.
            db.execSQL(
                "UPDATE $TABLE_TASKS SET $COL_REMINDER_NOTIFIED_AT = $COL_REMINDER_AT " +
                    "WHERE $COL_REMINDER_AT <= ?",
                arrayOf(System.currentTimeMillis()),
            )
        }
        if (!hasColumn(db, TABLE_ROUTINES, COL_ROUTINE_DAY_OF_MONTH)) {
            db.execSQL("ALTER TABLE $TABLE_ROUTINES ADD COLUMN $COL_ROUTINE_DAY_OF_MONTH INTEGER")
        }
        db.execSQL(
            "UPDATE $TABLE_ROUTINES SET $COL_ROUTINE_DAY_OF_MONTH = CAST(strftime('%d', " +
                "$COL_ROUTINE_NEXT_RUN_AT / 1000, 'unixepoch', 'localtime') AS INTEGER) " +
                "WHERE $COL_ROUTINE_FREQUENCY = ? AND $COL_ROUTINE_DAY_OF_MONTH IS NULL",
            arrayOf(RoutineFrequency.MONTHLY.name),
        )
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndexOrThrow("name")
            var found = false
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIndex) == column) {
                    found = true
                    break
                }
            }
            found
        }

    private companion object {
        const val DATABASE_NAME = "todo_timer.db"
        const val DATABASE_VERSION = 8
        const val TABLE_OBJECTIVES = "objectives"
        const val TABLE_TASKS = "tasks"
        const val TABLE_TIME_ENTRIES = "time_entries"
        const val TABLE_REUSABLE_TASKS = "reusable_tasks"
        const val TABLE_ROUTINES = "routines"
        const val TABLE_ROUTINE_STEPS = "routine_steps"
        const val TABLE_ROUTINE_RUNS = "routine_runs"
        const val COL_ID = "id"
        const val COL_OBJECTIVE_ID = "objective_id"
        const val COL_PARENT_ID = "parent_id"
        const val COL_TITLE = "title"
        const val COL_NOTE = "note"
        const val COL_TAGS = "tags"
        const val COL_REMINDER_AT = "reminder_at"
        const val COL_IS_DONE = "is_done"
        const val COL_CREATED_AT = "created_at"
        const val COL_COMPLETED_AT = "completed_at"
        const val COL_TRACKED_MILLIS = "tracked_millis"
        const val COL_TIMER_STARTED_AT = "timer_started_at"
        const val COL_TIMER_ROUTINE_RUN_ID = "timer_routine_run_id"
        const val COL_LONG_TIMER_REMINDED_AT = "long_timer_reminded_at"
        const val COL_REMINDER_NOTIFIED_AT = "reminder_notified_at"
        const val COL_UPDATED_AT = "updated_at"
        const val COL_ENTRY_TASK_ID = "task_id"
        const val COL_ENTRY_STARTED_AT = "started_at"
        const val COL_ENTRY_ENDED_AT = "ended_at"
        const val COL_ENTRY_ROUTINE_ID = "routine_id"
        const val COL_ENTRY_ROUTINE_RUN_ID = "routine_run_id"
        const val COL_TEMPLATE_SUBTASKS = "subtasks"
        const val COL_ROUTINE_NAME = "name"
        const val COL_ROUTINE_FREQUENCY = "frequency"
        const val COL_ROUTINE_NEXT_RUN_AT = "next_run_at"
        const val COL_ROUTINE_CUSTOM_DAYS = "custom_days"
        const val COL_ROUTINE_DAY_OF_MONTH = "day_of_month"
        const val COL_ROUTINE_ENABLED = "is_enabled"
        const val COL_STEP_ROUTINE_ID = "routine_id"
        const val COL_STEP_TASK_ID = "task_id"
        const val COL_STEP_POSITION = "position"
        const val COL_RUN_ROUTINE_ID = "routine_id"
        const val COL_RUN_SCHEDULED_AT = "scheduled_at"
        const val COL_RUN_STARTED_AT = "started_at"
        const val COL_RUN_COMPLETED_AT = "completed_at"
        const val COL_RUN_CURRENT_POSITION = "current_position"

        /** Skips unfinished runs (aliased `rr`) that a later run of the same routine replaced. */
        const val RUN_IS_LATEST_FOR_ROUTINE =
            "NOT EXISTS (SELECT 1 FROM $TABLE_ROUTINE_RUNS newer " +
                "WHERE newer.$COL_RUN_ROUTINE_ID = rr.$COL_RUN_ROUTINE_ID " +
                "AND newer.$COL_ID > rr.$COL_ID)"
        val OBJECTIVE_COLUMNS = arrayOf(
            COL_ID,
            COL_TITLE,
            COL_TAGS,
            COL_CREATED_AT,
            COL_UPDATED_AT,
        )
        val TASK_COLUMNS = arrayOf(
            COL_ID,
            COL_OBJECTIVE_ID,
            COL_PARENT_ID,
            COL_TITLE,
            COL_NOTE,
            COL_REMINDER_AT,
            COL_IS_DONE,
            COL_CREATED_AT,
            COL_COMPLETED_AT,
            COL_TRACKED_MILLIS,
            COL_TIMER_STARTED_AT,
            COL_TIMER_ROUTINE_RUN_ID,
            COL_LONG_TIMER_REMINDED_AT,
            COL_REMINDER_NOTIFIED_AT,
            COL_UPDATED_AT,
        )
        val TIME_ENTRY_COLUMNS = arrayOf(
            COL_ID,
            COL_ENTRY_TASK_ID,
            COL_ENTRY_STARTED_AT,
            COL_ENTRY_ENDED_AT,
            COL_ENTRY_ROUTINE_ID,
            COL_ENTRY_ROUTINE_RUN_ID,
        )
        val REUSABLE_TASK_COLUMNS = arrayOf(
            COL_ID,
            COL_TITLE,
            COL_TEMPLATE_SUBTASKS,
            COL_CREATED_AT,
        )
        val ROUTINE_COLUMNS = arrayOf(
            COL_ID,
            COL_ROUTINE_NAME,
            COL_ROUTINE_FREQUENCY,
            COL_ROUTINE_NEXT_RUN_AT,
            COL_ROUTINE_CUSTOM_DAYS,
            COL_ROUTINE_DAY_OF_MONTH,
            COL_ROUTINE_ENABLED,
            COL_CREATED_AT,
            COL_UPDATED_AT,
        )
    }
}
