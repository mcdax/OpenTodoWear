package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Dialog

/**
 * What the watch may not do yet but needs for reminders, all on one page. It comes by itself once, as soon as the app is
 * [ready], and only if something is missing; whoever skips it finds the same buttons in the settings and wherever a
 * reminder is set.
 */
@Composable
internal fun AllowScreen(repo: Repository, settings: SettingsStore, ready: Boolean) {
    val permission = rememberReminderPermission(repo)
    val allowExact = rememberAllowExactAlarms()
    val missing = !permission.given || allowExact != null
    var offered by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(ready) {
        if (!ready || settings.askedToNotify) return@LaunchedEffect
        settings.askedToNotify = true
        offered = missing && settings.flow.value.reminders
    }
    // Else it would be back should something be taken away again.
    LaunchedEffect(missing) { if (!missing) offered = false }
    Dialog(visible = offered && missing, onDismissRequest = { offered = false }) {
        val reminders = stringResource(R.string.reminders)
        val allow = stringResource(R.string.allow_notifications)
        val allowWhy = stringResource(R.string.allow_notifications_why)
        val exact = stringResource(R.string.allow_exact_alarms)
        val exactWhy = stringResource(R.string.allow_exact_alarms_why)
        val later = stringResource(R.string.later)
        Page {
            title(reminders)
            if (!permission.given) button(allow, icon = R.drawable.ic_bell, value = allowWhy, colors = { ButtonDefaults.buttonColors() }, onClick = permission.allow)
            if (allowExact != null) button(exact, icon = R.drawable.ic_timer, value = exactWhy, colors = { ButtonDefaults.buttonColors() }, onClick = allowExact)
            button(later) { offered = false }
        }
    }
}
