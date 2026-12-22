package com.example.todotimer.reminder

import android.content.Context

/**
 * Remembers which routine runs the user has already been alerted about or has swiped away.
 *
 * App state is re-synced on every app open, edit, and widget update, so without this each sync
 * would alert again for the same run. Run ids only ever increase, so the latest id is enough.
 */
class RoutineAlertLog(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun alertFor(runId: Long): RoutineAlert = RoutineAlert.decide(
        runId = runId,
        lastAlertedRunId = preferences.getLong(KEY_LAST_ALERTED, NO_RUN),
        lastDismissedRunId = preferences.getLong(KEY_LAST_DISMISSED, NO_RUN),
    )

    fun markAlerted(runId: Long) = record(KEY_LAST_ALERTED, runId)

    fun markDismissed(runId: Long) = record(KEY_LAST_DISMISSED, runId)

    /** Run ids start over with a restored database: keep its runs silent and alert for new ones. */
    fun reset(latestRunId: Long) {
        preferences.edit().clear().putLong(KEY_LAST_ALERTED, latestRunId).apply()
    }

    private fun record(key: String, runId: Long) {
        if (runId <= preferences.getLong(key, NO_RUN)) return
        preferences.edit().putLong(key, runId).apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "routine_alerts"
        const val KEY_LAST_ALERTED = "last_alerted_run_id"
        const val KEY_LAST_DISMISSED = "last_dismissed_run_id"
        const val NO_RUN = -1L
    }
}

enum class RoutineAlert {
    /** First time this run is shown: make a sound. */
    ALERT,

    /** Already announced: keep it visible without a sound. */
    SILENT,

    /** Swiped away by the user: do not bring it back. */
    HIDDEN;

    companion object {
        fun decide(runId: Long, lastAlertedRunId: Long, lastDismissedRunId: Long): RoutineAlert =
            when {
                runId <= lastDismissedRunId -> HIDDEN
                runId <= lastAlertedRunId -> SILENT
                else -> ALERT
            }
    }
}
