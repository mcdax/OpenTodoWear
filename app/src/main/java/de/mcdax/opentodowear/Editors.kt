package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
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

/** The fields [dated] changes: a repetition that stays is not sent, it may have been changed elsewhere. */
internal val DateChoice.fields: Set<Field>
    get() = if (due == null || recurrence != null) setOf(Field.DUE, Field.RECURRENCE) else setOf(Field.DUE)

@Composable
internal fun DateDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    repo: Repository,
    clock: Clock,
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
        val list = rememberTransformingLazyColumnState()
        val today = clock.today
        val current = if (deadline) parseDate(task.deadline) else task.due?.moment(clock.zone)?.date
        val due = task.due.takeUnless { deadline }

        /** Another day at the same time. */
        fun at(day: LocalDate) = DateChoice(due?.on(day, clock.zone) ?: Due(day.toString()))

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

        val input = rememberTextInput(onText = ::read)
        val title = stringResource(if (deadline) R.string.deadline else R.string.date)
        val speak = stringResource(R.string.speak)
        val type = stringResource(R.string.type)
        val todayText = stringResource(R.string.today)
        val tomorrow = stringResource(R.string.tomorrow)
        val nextWeek = stringResource(R.string.next_week)
        val pick = stringResource(R.string.pick_date)
        val none = stringResource(
            when {
                deadline -> R.string.no_deadline
                task.recurrence != null -> R.string.no_date_repeating
                else -> R.string.no_date
            }
        )
        val postpone = stringResource(R.string.postpone)
        val postponeWhy = stringResource(R.string.postpone_why)
        val example = stringResource(if (deadline) R.string.deadline_example else R.string.date_example)
        val message = problem?.let { stringResource(it) } ?: if (reading != null) stringResource(R.string.reading) else null
        val error = MaterialTheme.colorScheme.error
        if (picking) {
            DatePicker(
                initialDate = current ?: today,
                onDatePicked = { choose(at(it)) },
                minValidDate = minOf(today, current ?: today),
            )
            return@Dialog
        }
        // Asked from further down, the answer would otherwise appear out of sight.
        LaunchedEffect(message) { if (message != null) list.animateScrollToItem(0) }
        Page(list) {
            title(title)
            if (message != null) note(message, "message", error.takeIf { problem != null }, live = true)
            if (onSkip != null) button(postpone, icon = R.drawable.ic_next, value = postponeWhy) { onSkip(); onDismiss() }
            val s = input.speak
            if (s == null) button(type, icon = R.drawable.ic_keyboard, value = example) { input.type(example) }
            // One row for both: on a small watch the quick choices should show without scrolling.
            else pair("input", Action(speak, R.drawable.ic_mic) { s(example) }, Action(type, R.drawable.ic_keyboard) { input.type(example) })
            fun PageScope.todayButton() = button(todayText, icon = R.drawable.ic_today, iconColor = TodayColor) { choose(at(today)) }
            // What is due today already is opened to move it away.
            if (current != today) todayButton()
            button(tomorrow, icon = R.drawable.ic_next) { choose(at(today.plusDays(1))) }
            button(nextWeek, icon = R.drawable.ic_upcoming) { choose(at(today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)))) }
            if (current == today) todayButton()
            button(pick, icon = R.drawable.ic_edit) { picking = true }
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
                    selected = p == current,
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
            button(inbox, key = "none", icon = R.drawable.ic_inbox, selected = current == null) { onChoice(null); onDismiss() }
            projectTree(data.projects).forEach { (project, _) ->
                button(
                    project.name, key = project.id, icon = R.drawable.ic_project, iconColor = listColor(project.color),
                    selected = project.id == current,
                ) { onChoice(project.id); onDismiss() }
            }
        }
    }
}
