package de.mcdax.opentodowear

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import kotlinx.coroutines.launch

/**
 * The timer outside the app: the watch face shows that a session is under way, and an alarm says when a phase is
 * over. Only for sessions this watch had the last word on; the others are the business of the device they are on.
 * There is no service: the clock runs by itself, only its end needs the app.
 */
internal object FocusAlarm {
    private const val RUNNING = "focus"
    private const val OVER = "focus_over"
    private const val RUNNING_ID = 1
    private const val OVER_ID = 2

    /** Everything [update] depends on. */
    fun content(repo: Repository): Any {
        val data = repo.state.value.data
        return listOf(data.focusRun, data.prefs.focus, data.serverOffset, repo.focusView()?.own, repo.focusView()?.task?.title)
    }

    /** False if the watch cannot tell the user when time is up. */
    fun canNotify(context: Context): Boolean {
        createChannels(context)
        val manager = NotificationManagerCompat.from(context)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(OVER)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Brings alarm and notification in line with the session as it is now. */
    fun update(context: Context, repo: Repository) {
        val view = repo.focusView()?.takeIf { it.own }
        val alarms = context.getSystemService(AlarmManager::class.java)
        val end = view?.run?.plannedEnd
        if (end == null) alarms.cancel(alarm(context)) else setAlarm(context, alarms, end - repo.state.value.data.serverOffset)
        val manager = NotificationManagerCompat.from(context)
        if (view == null || !view.run.active) manager.cancel(RUNNING_ID) else show(context, RUNNING_ID, running(context, repo, view))
        // Answered, here or elsewhere.
        if (view == null || view.run.ended == null || view.run.ended.kind == EndKind.COMPLETE) manager.cancel(OVER_ID)
        else renew(context, manager, view, repo.serverNow())
    }

    /** The task's name may have to go from a notification that is already there: switched off, or the account is locked. */
    private fun renew(context: Context, manager: NotificationManagerCompat, view: FocusView, now: Long) {
        val shown = manager.activeNotifications.firstOrNull { it.id == OVER_ID }?.notification ?: return
        val text = shown.extras.getCharSequence(NotificationCompat.EXTRA_TEXT)?.toString()
        if (text != overText(context, view)) show(context, OVER_ID, over(context, view, now).setSilent(true).build())
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
        NotificationManagerCompat.from(context).run { cancel(RUNNING_ID); cancel(OVER_ID) }
    }

    /** As an alarm clock: the system may put off everything else by minutes while the watch lies still. */
    private fun setAlarm(context: Context, alarms: AlarmManager, at: Long) = try {
        alarms.setAlarmClock(AlarmManager.AlarmClockInfo(at, screen(context)), alarm(context))
    } catch (e: SecurityException) {
        // Taken away in the system settings (Android 12); better late than never.
        log("No exact alarm", e)
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context))
    }

    private fun alarm(context: Context) = action(context, FocusReceiver.ALARM)

    /** [mark]: see [FocusRun.mark]; without it for whatever session there is. */
    private fun action(context: Context, name: String, mark: String? = null): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, FocusReceiver::class.java).setAction(name).setData(mark?.let { Uri.fromParts("focus", it, null) }),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun screen(context: Context): PendingIntent = PendingIntent.getActivity(
        context, FOCUS_REQUEST, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(MainActivity.EXTRA_FOCUS, ""),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun NotificationCompat.Builder.button(context: Context, @DrawableRes icon: Int, label: String, action: String, run: FocusRun) =
        addAction(NotificationCompat.Action.Builder(icon, label, action(context, action, run.mark)).build())

    /** Left out if the settings say so. */
    private fun title(context: Context, view: FocusView) =
        view.task?.title.takeIf { SettingsStore.get(context).flow.value.titleInNotification }

    private fun running(context: Context, repo: Repository, view: FocusView): Notification {
        val run = view.run
        val builder = NotificationCompat.Builder(context, RUNNING)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(context.getString(phaseName(run)))
            .setContentText(title(context, view))
            .setContentIntent(screen(context))
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
        if (run.running) builder.button(context, R.drawable.ic_pause, context.getString(R.string.focus_hold), FocusReceiver.PAUSE, run)
        else builder.button(context, R.drawable.ic_play, context.getString(R.string.focus_resume), FocusReceiver.RESUME, run)
        // The status counts in the time since the watch was started.
        val now = SystemClock.elapsedRealtime()
        val server = repo.serverNow()
        val left = run.remaining(server)
        val heldAt = if (run.running) -1L else now
        val time = if (left != null) Status.TimerPart(now + left, heldAt) else Status.StopwatchPart(now - run.elapsed(server), heldAt)
        OngoingActivity.Builder(context, RUNNING_ID, builder)
            .setStaticIcon(R.drawable.ic_timer).setTouchIntent(screen(context))
            .setTitle(context.getString(phaseName(run)))
            .setStatus(Status.Builder().addTemplate("#time#").addPart("time", time).build())
            .build().apply(context)
        return builder.build()
    }

    /** Says what has just ended, if anything has: [now] may be long after an alarm that the watch slept through. */
    fun announce(context: Context, view: FocusView, now: Long) {
        val run = view.run
        val end = run.ended ?: return
        if (!view.own || end.kind == EndKind.COMPLETE || now - end.at > LATE_MS) return
        NotificationManagerCompat.from(context).cancel(OVER_ID)
        show(context, OVER_ID, over(context, view, now).build())
    }

    /** What goes on by itself is said too. */
    private fun overText(context: Context, view: FocusView): String? =
        if (view.run.running) context.getString(phaseName(view.run)) else title(context, view)

    private fun over(context: Context, view: FocusView, now: Long): NotificationCompat.Builder {
        val run = view.run
        val work = run.ended?.kind == EndKind.WORK
        val builder = NotificationCompat.Builder(context, OVER)
            .setSmallIcon(R.drawable.ic_timer)
            .setContentTitle(context.getString(if (work) R.string.focus_over else R.string.break_over))
            .setContentText(overText(context, view))
            .setContentIntent(screen(context))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
        if (!run.running && work) builder.button(context, R.drawable.ic_break, context.getString(R.string.take_break), FocusReceiver.BREAK, run)
        if (!run.running && !work && view.task != null) builder.button(context, R.drawable.ic_play, context.getString(R.string.focus_start), FocusReceiver.START, run)
        if (run.canExtend(now)) builder.button(context, R.drawable.ic_add, context.getString(R.string.more_minutes, MORE_MINUTES), FocusReceiver.MORE, run)
        return builder
    }

    private fun show(context: Context, id: Int, notification: Notification) {
        if (!canNotify(context)) return
        try {
            NotificationManagerCompat.from(context).notify(id, notification)
        } catch (e: SecurityException) {
            log("Notification not allowed", e)
        }
    }

    private fun createChannels(context: Context) {
        val running = NotificationChannel(RUNNING, context.getString(R.string.focus), NotificationManager.IMPORTANCE_LOW)
        val over = NotificationChannel(OVER, context.getString(R.string.focus_over_channel), NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
            setSound(null, null)
        }
        NotificationManagerCompat.from(context).createNotificationChannels(listOf(running, over))
    }

    private const val FOCUS_REQUEST = -2
    private const val LATE_MS = 5 * 60_000L
}

/** Minutes that can be added when time is up. */
internal const val MORE_MINUTES = 5

@StringRes
internal fun phaseName(run: FocusRun): Int = when {
    run.phase == FocusPhase.BREAK && run.breakKind == BreakKind.LONG -> R.string.long_break
    run.phase == FocusPhase.BREAK -> R.string.short_break
    else -> R.string.focus
}

/** What a button outside the app does to the session; null: nothing. */
internal fun FocusRun.pressed(action: String, now: Long, prefs: FocusPrefs): FocusRun? = when (action) {
    FocusReceiver.PAUSE -> pause(now)
    FocusReceiver.RESUME -> resume(now)
    FocusReceiver.BREAK -> takeBreak(now, prefs)
    FocusReceiver.MORE -> extend(MORE_MINUTES, now)
    FocusReceiver.START -> if (active) null else startFocus(this, taskId, mode, null, now, prefs)
    else -> null
}

/** Time is up, or a button on one of the notifications. */
class FocusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = Session.get(context)
        val pending = goAsync()
        session.scope.launch {
            try {
                val repo = session.repository() ?: return@launch
                repo.load()
                repo.saved {
                    val action = intent.action.orEmpty()
                    if (action == ALARM) {
                        repo.focusView()?.let { FocusAlarm.announce(context, it, repo.serverNow()) }
                        repo.settleFocus()
                        repo.syncSoon()
                    } else {
                        repo.focusOn(intent.data?.schemeSpecificPart.orEmpty()) { run, now, prefs -> run.pressed(action, now, prefs) }
                    }
                }
                // The next phase may have started by itself, which changes nothing that is stored.
                FocusAlarm.update(context, repo)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ALARM = "alarm"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val BREAK = "break"
        const val MORE = "more"
        const val START = "start"
    }
}
