package de.mcdax.wristlist

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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

private enum class Choice { ACCENT, DAILY, WEEKLY, SIGN_OUT }

@Composable
internal fun SettingsScreen(session: Session, repo: Repository, state: AppState, list: TransformingLazyColumnState) {
    val settings by session.settings.flow.collectAsState()
    var choice by rememberSaveable { mutableStateOf<Choice?>(null) }
    val account = session.account

    val title = stringResource(R.string.settings)
    val accent = stringResource(R.string.accent)
    val daily = stringResource(R.string.daily_goal)
    val weekly = stringResource(R.string.weekly_goal)
    val background = stringResource(R.string.background_sync)
    val backgroundWhy = stringResource(R.string.background_sync_why)
    val syncNow = stringResource(R.string.sync_now)
    val syncState = when {
        state.syncing -> stringResource(R.string.syncing)
        state.problem == Problem.SIGNED_OUT -> stringResource(R.string.sign_in_again_why)
        state.problem != null -> stringResource(R.string.offline)
        else -> stringResource(R.string.up_to_date)
    }
    val signOut = stringResource(R.string.sign_out)
    val accentName = accentName(settings.accent)

    Page(list) {
        title(title)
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
        button(signOut, icon = R.drawable.ic_logout, value = account?.email) { choice = Choice.SIGN_OUT }
        note(listOfNotNull(account?.server?.host, "Wristlist ${BuildConfig.VERSION_NAME}").joinToString("\n"), "about")
    }

    Dialog(visible = choice == Choice.ACCENT, onDismissRequest = { choice = null }) {
        val names = Accent.entries.map { it to accentName(it) }
        Page {
            title(accent)
            names.forEach { (a, name) ->
                button(name, icon = R.drawable.ic_palette, iconColor = a.color, trailing = if (a == settings.accent) "✓" else null) {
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
