package de.mcdax.opentodowear

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.NotificationManagerCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

class MainActivity : ComponentActivity() {
    private val open = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        val session = Session.get(this)
        // Until the stored lists are read (a few ms), so that the menu does not flash up empty.
        splash.setKeepOnScreenCondition { !session.ready.value || session.repository.value?.state?.value?.loaded == false }
        if (savedInstanceState == null) read(intent)
        setContent { App(session, open) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        read(intent)
    }

    override fun onStart() {
        super.onStart()
        val session = Session.get(this)
        session.scope.launch {
            val repo = session.repository() ?: return@launch
            repo.syncSoon()
            repo.load()
            // Notifications may have been allowed in the settings of the watch.
            ReminderAlarm.update(applicationContext, repo)
        }
    }

    override fun onStop() {
        super.onStop()
        // Whatever is still waiting (a task ticked off a second ago) is sent even if the app is closed now.
        val session = Session.get(this)
        // It is stopped but comes back at once when the font size or the language changes.
        if (!isChangingConfigurations) AppIcon.show(this, session.settings.flow.value.look.appIcon)
        if ((session.repository.value?.state?.value?.pending ?: 0) > 0) BackgroundSync.sendLater(this, session.undoMs())
    }

    /** Tiles, complications and notifications name the screen to open. */
    private fun read(intent: Intent) {
        if (BuildConfig.DEBUG) DebugExtras.apply(this, intent)
        val kind = ListKind.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_LIST) }
        val ref = ListRef(kind ?: ListKind.INBOX, intent.getStringExtra(EXTRA_ID).orEmpty())
        val task = intent.getStringExtra(EXTRA_TASK)
        val habit = intent.getStringExtra(EXTRA_HABIT)
        open.value = when {
            intent.getStringExtra(EXTRA_ADD) != null ->
                Routes.add(ref, line = if (BuildConfig.DEBUG) intent.getStringExtra("line") else null,
                    dictate = intent.getBooleanExtra(EXTRA_DICTATE, false))
            task != null -> {
                seen(intent)
                Routes.task(task)
            }
            kind != null -> Routes.list(ref)
            intent.getStringExtra(EXTRA_FOCUS) != null -> Routes.FOCUS
            habit != null -> if (habit.isEmpty()) Routes.HABITS else Routes.habit(habit)
            BuildConfig.DEBUG && intent.getStringExtra("route") != null -> intent.getStringExtra("route")
            intent.getBooleanExtra(EXTRA_HOME, false) -> Routes.HOME
            else -> return
        }
    }

    /** Opened from a reminder: that is a reaction to it, on every device. */
    private fun seen(intent: Intent) {
        val reminder = intent.data?.takeIf { it.scheme == "reminder" }?.schemeSpecificPart ?: return
        val session = Session.get(this)
        session.scope.launch {
            val repo = session.repository() ?: return@launch
            repo.saved { repo.dismissReminder(reminder, intent.getLongExtra(ReminderReceiver.EXTRA_AT, 0)) }
        }
    }

    companion object {
        const val EXTRA_LIST = "list"
        const val EXTRA_ID = "id"
        const val EXTRA_ADD = "add"
        const val EXTRA_DICTATE = "dictate"
        const val EXTRA_HOME = "home"
        const val EXTRA_TASK = "task"
        const val EXTRA_FOCUS = "focus"
        /** One habit, or "" for all of them. */
        const val EXTRA_HABIT = "habit"
    }
}

/** Debug build only: the time of day that is shown and that dates are judged by, so that screenshots can be compared. */
internal object FixedTime {
    @Volatile var time: LocalTime? = null

    fun on(millis: Long, zone: ZoneId): Long =
        time?.let { Instant.ofEpochMilli(millis).atZone(zone).with(it).toInstant().toEpochMilli() } ?: millis
}

/** Debug build only: the lists stay as stored and nothing is sent, so that every screenshot starts from the same data. */
internal object SyncOff {
    @Volatile var on = false
}

/** Debug build only: "Sign in on phone" with a relay of the tests, and the address in the code for a test that has no camera. */
internal object DebugRelay {
    @Volatile var relays: List<Relay>? = null

    /** Into a file only the app can read, because the address holds the key; never into the log. */
    fun show(context: Context, url: String?) {
        val file = File(context.filesDir, "phone-code")
        if (url == null) file.delete() else file.writeText(url)
    }
}

/** Debug build only: lets emulator tests sign in and choose settings without typing. */
internal object DebugExtras {
    fun apply(activity: MainActivity, intent: Intent) {
        val session = Session.get(activity)
        intent.getStringExtra("clock")?.let { FixedTime.time = LocalTime.parse(it) }
        if (intent.getStringExtra("nosync") != null) SyncOff.on = true
        intent.getStringExtra("relay")?.let { DebugRelay.relays = RELAYS.take(1).map { real -> Relay(real.id, it, real.page) } }
        // "accentColour=BLUE,corners=ROUND", see Look.stored; the rest as in a new app.
        intent.getStringExtra("look")?.let { text ->
            val choices = text.split(',').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            session.settings.update { it.copy(look = Look.read(choices::get)) }
        }
        // Only the app itself can press a button of its notification without knowing where the system shows it.
        intent.getStringExtra("press")?.let { label ->
            android.util.Log.i(LOG, "debug press: $label")
            NotificationManagerCompat.from(activity).activeNotifications.flatMap { it.notification.actions.orEmpty().asList() }
                .first { it.title.startsWith(label) }.actionIntent.send()
        }
        if (intent.getStringExtra("signout") != null) session.scope.launch { session.signOut() }
        val server = intent.getStringExtra("server") ?: return
        val email = intent.getStringExtra("email") ?: return
        val password = intent.getStringExtra("password") ?: return
        session.scope.launch {
            try {
                val step = signIn(server, email, password, session.accounts::keepSpare)
                if (step is SignInStep.Done) session.start(step.account)
                android.util.Log.i(LOG, "debug sign-in: ${step::class.simpleName}")
            } catch (e: Exception) {
                android.util.Log.w(LOG, "debug sign-in failed", e)
            }
        }
    }
}
