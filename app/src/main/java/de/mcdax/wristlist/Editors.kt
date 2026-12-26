package de.mcdax.wristlist

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.DatePicker
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/*
 * Full-screen choices for one field of a task, for a new task and an existing one alike.
 */

/** A chosen date. [recurrence]: null leaves a repetition as it is. */
internal data class DateChoice(val due: Due?, val recurrence: String? = null)

/** Changes the date of a task; "No date" also ends its repetition, which needs one. */
internal fun Task.dated(choice: DateChoice): Task =
    copy(due = choice.due, recurrence = if (choice.due == null) null else choice.recurrence ?: recurrence)

/** Another day at the same time. */
internal fun Due?.on(day: LocalDate): Due = this?.copy(date = day.toString()) ?: Due(day.toString())

@Composable
internal fun DateDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    repo: Repository,
    today: LocalDate,
    task: Task,
    deadline: Boolean,
    onSkip: (() -> Unit)? = null,
    onChoice: (DateChoice) -> Unit,
) {
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        var picking by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf<Int?>(null) }
        var reading by remember { mutableStateOf<Job?>(null) }
        val scope = rememberCoroutineScope()
        val current = if (deadline) parseDate(task.deadline) else parseDate(task.due?.date)
        val due = task.due.takeUnless { deadline }

        fun choose(choice: DateChoice) {
            onChoice(choice)
            onDismiss()
        }

        fun read(line: String) {
            problem = null
            reading = scope.launch {
                try {
                    val fields = repo.parse(line).fields
                    if (fields.due == null) problem = R.string.no_date_found else choose(DateChoice(fields.due, fields.recurrence))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Date not read", e)
                    problem = R.string.needs_connection
                } finally {
                    reading = null
                }
            }
        }

        val input = rememberTextInput(::read)
        val title = stringResource(if (deadline) R.string.deadline else R.string.date)
        val speak = stringResource(R.string.speak)
        val type = stringResource(R.string.type)
        val todayText = stringResource(R.string.today)
        val tomorrow = stringResource(R.string.tomorrow)
        val nextWeek = stringResource(R.string.next_week)
        val pick = stringResource(R.string.pick_date)
        val none = stringResource(if (deadline) R.string.no_deadline else R.string.no_date)
        val postpone = stringResource(R.string.postpone)
        val postponeWhy = stringResource(R.string.postpone_why)
        val example = stringResource(if (deadline) R.string.deadline_example else R.string.date_example)
        val message = problem?.let { stringResource(it) } ?: if (reading != null) stringResource(R.string.reading) else null
        val error = MaterialTheme.colorScheme.error
        if (picking) {
            DatePicker(
                initialDate = current ?: today,
                onDatePicked = { choose(DateChoice(due.on(it))) },
                minValidDate = minOf(today, current ?: today),
            )
            return@Dialog
        }
        Page {
            title(title)
            if (message != null) note(message, "message", error.takeIf { problem != null })
            if (onSkip != null) button(postpone, icon = R.drawable.ic_next, value = postponeWhy) { onSkip(); onDismiss() }
            input.speak?.let { s -> button(speak, icon = R.drawable.ic_mic, value = example) { s(example) } }
            // With speech, typing moves to the end: on a small watch the quick choices should show without scrolling.
            if (input.speak == null) button(type, icon = R.drawable.ic_keyboard, value = example) { input.type(example) }
            button(todayText, icon = R.drawable.ic_today, iconColor = TodayColor) { choose(DateChoice(due.on(today))) }
            button(tomorrow, icon = R.drawable.ic_next) { choose(DateChoice(due.on(today.plusDays(1)))) }
            button(nextWeek, icon = R.drawable.ic_upcoming) {
                choose(DateChoice(due.on(today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)))))
            }
            button(pick, icon = R.drawable.ic_edit) { picking = true }
            if (input.speak != null) button(type, icon = R.drawable.ic_keyboard) { input.type(example) }
            if (current != null) button(none, icon = R.drawable.ic_clear) { choose(DateChoice(null)) }
        }
    }
}

@Composable
internal fun PriorityDialog(visible: Boolean, onDismiss: () -> Unit, current: Int, onChoice: (Int) -> Unit) {
    val texts = rememberTexts()
    val title = stringResource(R.string.priority)
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        Page {
            title(title)
            for (p in 1..NO_PRIORITY) {
                button(
                    texts.priority(p), icon = R.drawable.ic_flag, iconColor = priorityColor(p),
                    trailing = if (p == current) "✓" else null,
                    colors = { if (p == current) ButtonDefaults.filledVariantButtonColors() else ButtonDefaults.filledTonalButtonColors() },
                ) { onChoice(p); onDismiss() }
            }
        }
    }
}

@Composable
internal fun ProjectDialog(visible: Boolean, onDismiss: () -> Unit, data: Snapshot, current: String?, onChoice: (String?) -> Unit) {
    val title = stringResource(R.string.project)
    val inbox = stringResource(R.string.inbox)
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        Page {
            title(title)
            button(inbox, key = "none", icon = R.drawable.ic_inbox, trailing = if (current == null) "✓" else null) { onChoice(null); onDismiss() }
            projectTree(data.projects).forEach { (project, _) ->
                button(
                    project.name, key = project.id, icon = R.drawable.ic_project, iconColor = listColor(project.color),
                    trailing = if (project.id == current) "✓" else null,
                ) { onChoice(project.id); onDismiss() }
            }
        }
    }
}
