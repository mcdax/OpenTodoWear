package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Stepper
import androidx.wear.compose.material3.StepperDefaults
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.launch

private enum class Choice { ACCENT, DAILY, WEEKLY, DISPLAY, BEHAVIOUR, SIGN_OUT }

/** Values to choose from under "Times and privacy". WorkManager runs nothing more often than every 15 minutes. */
private enum class Pick(val label: Int, val values: List<Int>) {
    UNDO(R.string.undo_time, listOf(4, 7, 15, 30)),
    PUT_OFF(R.string.put_off_by, listOf(10, 15, 30, 60, 120)),
    SYNC(R.string.sync_every, listOf(15, 30, 60, 180)),
}

@Composable
internal fun SettingsScreen(session: Session, repo: Repository, state: AppState, list: TransformingLazyColumnState) {
    val settings by session.settings.flow.collectAsState()
    var choice by rememberSaveable { mutableStateOf<Choice?>(null) }
    val account = session.account
    val permission = rememberReminderPermission(repo)

    val title = stringResource(R.string.settings)
    val accent = stringResource(R.string.accent)
    val daily = stringResource(R.string.daily_goal)
    val weekly = stringResource(R.string.weekly_goal)
    val background = stringResource(R.string.background_sync)
    val backgroundWhy = stringResource(R.string.background_sync_why, settings.syncMinutes)
    val syncNow = stringResource(R.string.sync_now)
    val syncState = when (syncStatus(state)) {
        SyncStatus.SYNCING -> stringResource(R.string.syncing)
        SyncStatus.SIGNED_OUT -> stringResource(R.string.sign_in_again_why)
        SyncStatus.LOCKED -> stringResource(R.string.locked)
        SyncStatus.PENDING -> androidx.compose.ui.res.pluralStringResource(R.plurals.changes_pending, state.pending, state.pending)
        SyncStatus.OFFLINE -> stringResource(R.string.offline)
        SyncStatus.SERVER -> stringResource(R.string.server_problem)
        SyncStatus.LOADING -> stringResource(R.string.loading)
        SyncStatus.CURRENT -> stringResource(R.string.up_to_date)
    }
    val display = stringResource(R.string.display_options)
    val behaviour = stringResource(R.string.behaviour)
    val signOut = stringResource(R.string.sign_out)
    val accentName = accentName(settings.accent)

    Page(list) {
        title(title)
        button(display, icon = R.drawable.ic_tune) { choice = Choice.DISPLAY }
        button(behaviour, icon = R.drawable.ic_timer) { choice = Choice.BEHAVIOUR }
        button(accent, icon = R.drawable.ic_palette, iconColor = settings.accent.color, value = accentName) { choice = Choice.ACCENT }
        button(daily, icon = R.drawable.ic_goal, trailing = settings.dailyGoal.toString()) { choice = Choice.DAILY }
        button(weekly, icon = R.drawable.ic_goal, trailing = settings.weeklyGoal.toString()) { choice = Choice.WEEKLY }
        entry("background") { modifier, transformation ->
            SwitchButton(
                checked = settings.backgroundSync,
                onCheckedChange = { on -> session.setBackgroundSync(on) },
                modifier = modifier,
                transformation = transformation,
                secondaryLabel = { Text(backgroundWhy) },
            ) { Text(background) }
        }
        button(syncNow, icon = R.drawable.ic_sync, value = syncState, enabled = !state.syncing) { repo.launch { repo.sync(full = true) } }
        button(signOut, icon = R.drawable.ic_logout, value = account?.email, colors = { dangerColors() }) { choice = Choice.SIGN_OUT }
        note(listOfNotNull(account?.server?.host, "OpenTodoWear ${BuildConfig.VERSION_NAME}").joinToString("\n"), "about")
    }

    Dialog(visible = choice == Choice.DISPLAY, onDismissRequest = { choice = null }) {
        val options = listOf(
            DisplayOption(R.string.start_today, settings.startToday) { s, on -> s.copy(startToday = on) },
            DisplayOption(R.string.compact_menu, settings.compactMenu) { s, on -> s.copy(compactMenu = on) },
            DisplayOption(R.string.compact_task, settings.compactTask) { s, on -> s.copy(compactTask = on) },
            DisplayOption(R.string.tile_times, settings.tileTimes) { s, on -> s.copy(tileTimes = on) },
            DisplayOption(R.string.tile_add_today, settings.tileAddToday) { s, on -> s.copy(tileAddToday = on) },
            DisplayOption(R.string.shortcut_speech, settings.shortcutSpeech) { s, on -> s.copy(shortcutSpeech = on) },
        )
        Page {
            title(display)
            options.forEach { option ->
                entry(option.label) { modifier, transformation ->
                    SwitchButton(
                        checked = option.checked,
                        onCheckedChange = { on ->
                            session.settings.update { option.change(it, on) }
                            Surfaces.update(session.context)
                        },
                        modifier = modifier,
                        transformation = transformation,
                    ) { Text(stringResource(option.label)) }
                }
            }
        }
    }

    var pick by rememberSaveable { mutableStateOf<Pick?>(null) }
    val valueOf = { p: Pick ->
        when (p) {
            Pick.UNDO -> settings.undoSeconds
            Pick.PUT_OFF -> settings.putOffMinutes
            Pick.SYNC -> settings.syncMinutes
        }
    }
    Dialog(visible = choice == Choice.BEHAVIOUR, onDismissRequest = { choice = null }) {
        val allow = stringResource(R.string.allow_notifications)
        val allowWhy = stringResource(R.string.allow_notifications_why)
        val rows = Pick.entries.map { Triple(it, stringResource(it.label), pickText(it, valueOf(it))) }
        Page {
            title(behaviour)
            entry("reminders") { modifier, transformation ->
                SwitchButton(
                    checked = settings.reminders,
                    onCheckedChange = { on ->
                        session.setReminders(on)
                        if (on) permission.ask()
                    },
                    modifier = modifier,
                    transformation = transformation,
                ) { Text(stringResource(R.string.reminders_on_watch)) }
            }
            if (settings.reminders && !permission.given) button(allow, icon = R.drawable.ic_bell, value = allowWhy, onClick = permission.allow)
            rows.forEach { (p, label, value) -> button(label, value = value) { pick = p } }
            entry("title in notification") { modifier, transformation ->
                SwitchButton(
                    checked = settings.titleInNotification,
                    onCheckedChange = session::setTitleInNotification,
                    modifier = modifier,
                    transformation = transformation,
                ) { Text(stringResource(R.string.title_in_notification)) }
            }
        }
    }
    // Kept while the dialog fades out.
    var shownPick by remember { mutableStateOf(Pick.UNDO) }
    pick?.let { shownPick = it }
    Dialog(visible = pick != null, onDismissRequest = { pick = null }) {
        val label = stringResource(shownPick.label)
        val names = shownPick.values.map { it to pickText(shownPick, it) }
        Page {
            title(label)
            names.forEach { (n, name) ->
                button(name, selected = n == valueOf(shownPick)) {
                    when (shownPick) {
                        Pick.UNDO -> session.settings.update { it.copy(undoSeconds = n) }
                        Pick.PUT_OFF -> session.settings.update { it.copy(putOffMinutes = n) }
                        Pick.SYNC -> session.setBackgroundSync(settings.backgroundSync, n)
                    }
                    pick = null
                }
            }
        }
    }

    Dialog(visible = choice == Choice.ACCENT, onDismissRequest = { choice = null }) {
        val names = Accent.entries.map { it to accentName(it) }
        Page {
            title(accent)
            names.forEach { (a, name) ->
                button(name, icon = R.drawable.ic_palette, iconColor = a.color, selected = a == settings.accent) {
                    session.settings.update { it.copy(accent = a) }
                    choice = null
                }
            }
        }
    }
    GoalDialog(choice == Choice.DAILY, { choice = null }, daily, settings.dailyGoal, 1..50) { n -> session.settings.update { it.copy(dailyGoal = n) } }
    GoalDialog(choice == Choice.WEEKLY, { choice = null }, weekly, settings.weeklyGoal, 1..200) { n -> session.settings.update { it.copy(weeklyGoal = n) } }
    AlertDialog(
        visible = choice == Choice.SIGN_OUT,
        onDismissRequest = { choice = null },
        title = { Text(stringResource(R.string.sign_out_question), textAlign = TextAlign.Center) },
        text = if (state.pending == 0) null else {
            { Text(androidx.compose.ui.res.pluralStringResource(R.plurals.sign_out_pending, state.pending, state.pending), textAlign = TextAlign.Center) }
        },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = { choice = null; session.scope.launch { session.signOut() } }) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = { choice = null }) },
    )
}

@Composable
private fun pickText(pick: Pick, value: Int) = stringResource(if (pick == Pick.UNDO) R.string.n_seconds else R.string.n_minutes, value)

private data class DisplayOption(val label: Int, val checked: Boolean, val change: (Settings, Boolean) -> Settings)

@Composable
private fun accentName(accent: Accent) = stringResource(
    when (accent) {
        Accent.RED -> R.string.red
        Accent.ORANGE -> R.string.orange
        Accent.GREEN -> R.string.green
        Accent.BLUE -> R.string.blue
        Accent.PURPLE -> R.string.purple
    }
)

@Composable
private fun GoalDialog(visible: Boolean, onDismiss: () -> Unit, title: String, value: Int, range: IntRange, onValue: (Int) -> Unit) {
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        Stepper(
            value = value,
            onValueChange = onValue,
            valueProgression = range,
            decreaseIcon = { Icon(painterResource(R.drawable.ic_remove), stringResource(R.string.less)) },
            increaseIcon = { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.more_of)) },
        ) {
            androidx.compose.foundation.layout.Column(horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally) {
                Text(value.toString(), style = MaterialTheme.typography.numeralMedium)
                Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
