package de.mcdax.opentodowear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

/**
 * Syncing while the app is closed: every half hour or as set, with a connection, once more for changes left over when the
 * app is closed, and a redraw of tiles and complications when the day changes.
 */
object BackgroundSync {
    private const val PERIODIC = "sync"
    private const val SEND = "send"
    private const val NEW_DAY = "day"
    internal const val KEY_NEW_DAY = "newDay"
    internal const val KEY_SEND = "send"

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    suspend fun schedule(context: Context) {
        val work = WorkManager.getInstance(context)
        val settings = SettingsStore.get(context).flow.value
        if (settings.backgroundSync) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(settings.syncMinutes.toLong(), TimeUnit.MINUTES).setConstraints(online).build()
            work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        } else {
            work.cancelUniqueWork(PERIODIC)
        }
        scheduleNewDay(context)
    }

    /** One run shortly after the account's day starts: "Today" shows other tasks then, connection or not. */
    suspend fun scheduleNewDay(context: Context) {
        val repo = Session.get(context).repository() ?: return
        repo.load()
        val wait = untilNewDay(ZonedDateTime.now(ZoneId.systemDefault()), repo.state.value.data.prefs.dayStart)
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(wait.toMillis(), TimeUnit.MILLISECONDS)
            .setInputData(androidx.work.workDataOf(KEY_NEW_DAY to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NEW_DAY, ExistingWorkPolicy.REPLACE, request)
    }

    /** Sends what is still waiting as soon as there is a connection, [wait] ms from now at the earliest. */
    fun sendLater(context: Context, wait: Long) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
            .setInputData(androidx.work.workDataOf(KEY_SEND to true))
            .setInitialDelay(wait + 500, TimeUnit.MILLISECONDS).build()
        WorkManager.getInstance(context).enqueueUniqueWork(SEND, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancel(context: Context) {
        val work = WorkManager.getInstance(context)
        listOf(PERIODIC, SEND, NEW_DAY).forEach(work::cancelUniqueWork)
    }
}

/** Time until one minute after the next day start. */
internal fun untilNewDay(now: ZonedDateTime, dayStart: String): Duration {
    val start = parseTime(dayStart) ?: LocalTime.MIDNIGHT
    val today = now.toLocalDate().atTime(start).atZone(now.zone)
    val next = if (today > now) today else now.toLocalDate().plusDays(1).atTime(start).atZone(now.zone)
    return Duration.between(now, next).plusMinutes(1)
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = Session.get(applicationContext).repository() ?: return Result.success()
        repo.load()
        if (inputData.getBoolean(BackgroundSync.KEY_NEW_DAY, false)) {
            Surfaces.update(applicationContext)
            BackgroundSync.scheduleNewDay(applicationContext)
            return Result.success()
        }
        repo.sync()
        // The periodic run comes back by itself. Unsent changes must not depend on it, it may be switched off: tried
        // again, less and less often, until they are gone or only the user can help. That includes what can still be
        // undone: the time for it may have been longer when it was changed than it is now.
        val again = inputData.getBoolean(BackgroundSync.KEY_SEND, false) && repo.state.value.canSendLater
        return if (again) Result.retry() else Result.success()
    }
}

/**
 * An update of the app or a changed clock moves the start of the next day; the alarms of timer and reminders are gone after a restart,
 * and may be exact from the moment that is allowed.
 */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in ACTIONS) return
        val session = Session.get(context)
        val pending = goAsync()
        session.scope.launch {
            try {
                val repo = session.repository() ?: return@launch
                repo.load()
                repo.settleZone()
                // How far the clock is from the server's has changed with it, or what 9 o'clock means.
                if (intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED) repo.syncSoon()
                FocusAlarm.update(context, repo)
                ReminderAlarm.update(context, repo)
                BackgroundSync.schedule(context)
                Surfaces.update(context)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        val ACTIONS = setOf(
            Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED,
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED",
        )
    }
}
