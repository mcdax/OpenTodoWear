package de.mcdax.opentodowear

import android.app.AlarmManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect

/**
 * Only an app the user allows it to may ring on the minute, from Android 14 on not before being told so. Without that
 * [ReminderAlarm] and [FocusAlarm] still ring, but whenever it suits the system.
 */
internal object ExactAlarms {
    /** True if alarms may be late and the watch has a page on which to change that. */
    fun canAsk(context: Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        !context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms() &&
        page(context).resolveActivity(context.packageManager) != null

    /** Opens that page. [ScheduleReceiver] hears of the answer. */
    fun ask(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            context.startActivity(page(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            log("No settings for alarms", e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun page(context: Context) = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.fromParts("package", context.packageName, null))
}

/** What the button for it does; null if there is nothing to allow. */
@Composable
internal fun rememberAllowExactAlarms(): (() -> Unit)? {
    val context = LocalContext.current
    var missing by remember { mutableStateOf(ExactAlarms.canAsk(context)) }
    // It may have been changed in the system's settings.
    LifecycleResumeEffect(Unit) {
        missing = ExactAlarms.canAsk(context)
        onPauseOrDispose {}
    }
    return if (missing) ({ ExactAlarms.ask(context) }) else null
}
