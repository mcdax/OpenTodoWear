package de.mcdax.opentodowear

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/**
 * Reminds of tasks. One alarm is set for the next moment at which a reminder can be due; everything else follows from
 * the lists as they are then, see [rings]. A notification stays until somebody reacts, on whatever device.
 */
internal object ReminderAlarm {
    private const val CHANNEL = "reminder"

    /** Every notification has the id of its reminder as its tag. */
    private const val ID = 3

    /** One change at a time: two at once would both remind of the same. */
    private val lock = Mutex()

    /** An alarm has started the app and wants to sync first; until then nothing reminds. */
    @Volatile var waking: Job? = null

    /** Everything [update] depends on, apart from the time. */
    fun content(repo: Repository): Any {
        val state = repo.state.value
        val rings = repo.rings()
        return listOf(rings.due.map { listOf(it.reminder.id, it.at, it.task.title, it.task.due, it.task.deadline) }, rings.next, state.data.serverOffset, state.halted)
    }

    /** False if the watch cannot remind. */
    fun canNotify(context: Context): Boolean {
        createChannel(context)
        val manager = NotificationManagerCompat.from(context)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** Reminds of what is due, takes back what is not any more and sets the next alarm. */
    suspend fun update(context: Context, repo: Repository) {
        waking?.join()
        lock.withLock { remind(context, repo) }
    }

    /** [update] for the alarm itself: [first] runs before that, and everybody else waits for it. */
    suspend fun wake(context: Context, repo: Repository, first: suspend () -> Unit) = lock.withLock {
        first()
        remind(context, repo)
    }

    private suspend fun remind(context: Context, repo: Repository) {
        // Signed out or somebody else by now.
        if (Session.get(context).repository.value !== repo) return
        val rings = if (SettingsStore.get(context).flow.value.reminders) repo.rings() else Rings()
        val data = repo.state.value.data
        val alarms = context.getSystemService(AlarmManager::class.java)
        if (rings.next == null) alarms.cancel(alarm(context)) else setAlarm(context, alarms, rings.next - data.serverOffset)

        val manager = NotificationManagerCompat.from(context)
        val shown = manager.activeNotifications.filter { it.id == ID }.associateBy({ it.tag }, { it.notification })
        val due = rings.due.takeLast(MAX_SHOWN)
        for (tag in shown.keys - due.mapTo(HashSet()) { it.reminder.id }) manager.cancel(tag, ID)
        val told = ArrayList<Ring>()
        for (ring in due) {
            val new = ring.at > (data.reminded[ring.reminder.id] ?: 0)
            val before = shown[ring.reminder.id]
            val next = build(context, repo, ring, silent = !new)
            // Told already: only put back after a restart, or with another text.
            val shows = (new || before == null || !before.reads(next)) && show(context, ring.reminder.id, next)
            if (new && shows) told += ring
        }
        repo.saved { repo.told(told) }
    }

    suspend fun cancel(context: Context) = lock.withLock {
        context.getSystemService(AlarmManager::class.java).cancel(alarm(context))
        val manager = NotificationManagerCompat.from(context)
        manager.activeNotifications.filter { it.id == ID }.forEach { manager.cancel(it.tag, ID) }
    }

    private fun Notification.reads(other: Notification) = actions.orEmpty().map { "${it.title}" } == other.actions.orEmpty().map { "${it.title}" } && listOf(NotificationCompat.EXTRA_TITLE, NotificationCompat.EXTRA_TEXT).all {
        extras.getCharSequence(it)?.toString() == other.extras.getCharSequence(it)?.toString()
    }

    /** Not as an alarm clock like the [FocusAlarm]: the watch would show the next reminder as the alarm to wake up to. */
    private fun setAlarm(context: Context, alarms: AlarmManager, at: Long) = try {
        alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context))
    } catch (e: SecurityException) {
        // Not allowed, see [ExactAlarms]; better late than never.
        log("No exact alarm", e)
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm(context))
    }

    private fun alarm(context: Context) =
        PendingIntent.getBroadcast(context, 0, Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ALARM), FLAGS)

    private fun Intent.about(ring: Ring) = setData(Uri.fromParts("reminder", ring.reminder.id, null))
        .putExtra(MainActivity.EXTRA_TASK, ring.task.id)
        .putExtra(ReminderReceiver.EXTRA_AT, ring.at)
        .putExtra(ReminderReceiver.EXTRA_DATE, ring.task.due?.date)

    /** [minutes]: what the button says, whatever the settings say by the time it is pressed. */
    private fun action(context: Context, name: String, ring: Ring, minutes: Int): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, ReminderReceiver::class.java).setAction(name).about(ring).putExtra(ReminderReceiver.EXTRA_MINUTES, minutes), FLAGS,
    )

    private fun build(context: Context, repo: Repository, ring: Ring, silent: Boolean): Notification {
        val settings = SettingsStore.get(context).flow.value
        val state = repo.state.value
        val texts = Texts(context)
        // Nothing of an account that is locked, not even by the buttons.
        val locked = state.halted
        val open = !locked && settings.titleInNotification
        val clock = repo.now()
        val date = if (locked) null
        else if (ring.reminder.kind == DEADLINE) parseDate(ring.task.deadline)?.let { "${context.getString(R.string.deadline)}: ${texts.day(it, clock.today)}" }
        else ring.task.due?.moment(ZoneId.systemDefault())?.let { texts.moment(it, clock.today) }
        val screen = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).about(ring)
        fun NotificationCompat.Builder.button(@DrawableRes icon: Int, label: String, name: String) =
            addAction(NotificationCompat.Action.Builder(icon, label, action(context, name, ring, settings.putOffMinutes)).build())
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle(if (open) ring.task.title else context.getString(R.string.reminder))
            .setContentText(date)
            .setContentIntent(PendingIntent.getActivity(context, OPEN_REQUEST, screen, FLAGS))
            .setDeleteIntent(action(context, ReminderReceiver.DISMISS, ring, settings.putOffMinutes))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setWhen(ring.at - state.data.serverOffset).setShowWhen(true)
            .setAutoCancel(true)
            .setSilent(silent)
            .apply {
                if (locked) return@apply
                // Nobody should tick off a task without knowing which.
                if (open) button(R.drawable.ic_check, context.getString(R.string.complete), ReminderReceiver.COMPLETE)
                button(R.drawable.ic_timer, context.getString(R.string.snooze_minutes, settings.putOffMinutes), ReminderReceiver.LATER)
            }
            .build()
    }

    /** False if the watch does not let the app show anything: then nobody has been told. */
    private fun show(context: Context, tag: String, notification: Notification): Boolean {
        if (!canNotify(context)) return false
        return try {
            NotificationManagerCompat.from(context).notify(tag, ID, notification)
            true
        } catch (e: SecurityException) {
            log("Notification not allowed", e)
            false
        }
    }

    private fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.reminders), NotificationManager.IMPORTANCE_HIGH).apply {
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 300, 150, 300)
            setSound(null, null)
        }
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    private const val OPEN_REQUEST = -3

    /** The system itself drops what an app shows beyond a certain number. */
    private const val MAX_SHOWN = 20
}

/** Whether the watch may remind. [ask]: asks for it if the system still lets the app; [allow]: else leads to the system's settings. */
internal class ReminderPermission(val given: Boolean, val ask: () -> Unit, val allow: () -> Unit)

@Composable
internal fun rememberReminderPermission(repo: Repository): ReminderPermission {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var given by remember { mutableStateOf(ReminderAlarm.canNotify(context)) }
    // Whether the settings are to follow if the system does not even ask, as after two refusals.
    var insisting by remember { mutableStateOf(false) }
    fun check() {
        val now = ReminderAlarm.canNotify(context)
        if (now && !given) repo.launch { ReminderAlarm.update(context, repo) }
        given = now
    }
    fun refusedBefore() = activity != null && ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { yes ->
        check()
        if (!yes && insisting && !refusedBefore()) openNotificationSettings(context)
    }
    // It may have been changed in the system's settings.
    LifecycleResumeEffect(Unit) {
        check()
        onPauseOrDispose {}
    }
    fun launch(insist: Boolean) {
        val asks = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        // Whoever refuses for the second time has just been asked and need not see the settings as well.
        insisting = insist && !refusedBefore()
        if (asks) launcher.launch(Manifest.permission.POST_NOTIFICATIONS) else if (insist) openNotificationSettings(context)
    }
    return ReminderPermission(given, ask = { if (!given) launch(insist = false) }, allow = { launch(insist = true) })
}

private fun openNotificationSettings(context: Context) {
    val app = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
    // Not every watch has the first page.
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    for (page in listOf(app, details)) try {
        return context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        log("No settings for notifications", e)
    }
}

/** A reminder may be due, or somebody has reacted to one. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Before anything of the account is read, which would remind at once.
        val waking = if (intent.action == ALARM) Job().also { ReminderAlarm.waking = it } else null
        val session = Session.get(context)
        val pending = goAsync()
        session.scope.launch {
            try {
                val repo = session.repository() ?: return@launch
                repo.load()
                val id = intent.data?.schemeSpecificPart.orEmpty()
                val at = intent.getLongExtra(EXTRA_AT, 0)
                when (intent.action) {
                    ALARM -> {
                        ReminderAlarm.wake(context, repo) {
                            // The task may be done or moved already, but nobody should wait long to find out.
                            val sync = session.scope.launch { repo.sync() }
                            withTimeoutOrNull(SYNC_MS) { sync.join() }
                        }
                        return@launch
                    }
                    COMPLETE -> repo.saved { repo.completeOn(intent.getStringExtra(MainActivity.EXTRA_TASK).orEmpty(), intent.getStringExtra(EXTRA_DATE)) }
                    LATER -> repo.saved { repo.snoozeReminder(id, intent.getIntExtra(EXTRA_MINUTES, SettingsStore.get(context).flow.value.putOffMinutes)) }
                    DISMISS -> repo.saved { repo.dismissReminder(id, at) }
                }
                ReminderAlarm.update(context, repo)
            } finally {
                waking?.complete()
                pending.finish()
            }
        }
    }

    companion object {
        const val ALARM = "alarm"
        const val COMPLETE = "complete"
        const val LATER = "later"
        const val DISMISS = "dismiss"
        const val EXTRA_AT = "at"
        const val EXTRA_DATE = "date"
        const val EXTRA_MINUTES = "minutes"
        private const val SYNC_MS = 4_000L
    }
}
