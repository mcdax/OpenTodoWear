package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.DatePicker
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimePicker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.LocalDate

/*
 * Full-screen choices for one field of a task, for a new task and an existing one alike.
 */

/** The projects a task may be moved to: the server keeps a shared project's tasks in it, and others out. */
internal fun Snapshot.projectsFor(task: Task): List<Project> =
    if (task.projectId in shared) emptyList() else projects.filter { it.id !in shared }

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
        var pickingTime by rememberSaveable { mutableStateOf(false) }
        var picking by rememberSaveable { mutableStateOf(false) }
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
                    val parsed = fields.due
                    if (parsed == null) problem = R.string.no_date_found
                    else choose(DateChoice(keepTimeOnDateOnly(parsed, due, clock.zone), fields.recurrence))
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
        val pickTime = stringResource(R.string.pick_time)
        val context = LocalContext.current
        val putOff = remember { SettingsStore.get(context).flow.value.putOffMinutes }
        val inMinutes = stringResource(R.string.in_minutes, putOff)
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
        val encrypted = repo.state.collectAsState().value.data.encrypted
        val example = exampleText(if (deadline) R.string.deadline_example else R.string.date_example, encrypted)
        val repeat = stringResource(R.string.repeat)
        val every = exampleText(R.string.repeat_example, encrypted)
        val noTime = stringResource(R.string.remove_time)
        val texts = rememberTexts()
        val message = problem?.let { stringResource(it) } ?: if (reading != null) stringResource(R.string.reading) else null
        val error = MaterialTheme.colorScheme.error
        if (pickingTime) {
            TimePicker(initialTime = due?.moment(clock.zone)?.time ?: repo.now().now.toLocalTime(), onTimePicked = {
                choose(DateChoice(due.at(current ?: repo.now().now.toLocalDate(), it, clock.zone)))
            })
            return@Dialog
        }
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
            val s = input.speak
            if (s == null) button(type, icon = R.drawable.ic_keyboard, value = example) { input.type(example) }
            // One row for both: on a small watch the quick choices should show without scrolling.
            else pair("input", Action(speak, R.drawable.ic_mic) { s(example) }, Action(type, R.drawable.ic_keyboard) { input.type(example) })
            // Says which day it is for: without a date that is today.
            if (!deadline) button(pickTime, icon = R.drawable.ic_timer, value = task.due?.moment(clock.zone)?.let { texts.moment(it, today) } ?: todayText) { pickingTime = true }
            fun PageScope.todayButton() = button(todayText, icon = R.drawable.ic_today, iconColor = TodayColor) { choose(at(today)) }
            // What is due today already is opened to move it away.
            if (current != today) todayButton()
            button(tomorrow, icon = R.drawable.ic_next) { choose(at(today.plusDays(1))) }
            nextWeek(today)?.let { button(nextWeek, icon = R.drawable.ic_upcoming) { choose(at(it)) } }
            if (current == today) todayButton()
            button(pick, icon = R.drawable.ic_edit) { picking = true }
            // Below the quick choices: it is not another date for this one.
            if (onSkip != null) button(postpone, icon = R.drawable.ic_repeat, value = postponeWhy) { onSkip(); onDismiss() }
            if (!deadline) {
                button(inMinutes, icon = R.drawable.ic_timer) { choose(DateChoice(dueIn(putOff, repo.instant()))) }
                button(repeat, icon = R.drawable.ic_repeat, value = every) { if (s != null) s(every) else input.type(every) }
                if (current != null && due?.time != null) button(noTime, icon = R.drawable.ic_clear) { choose(DateChoice(Due(current.toString()))) }
            }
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
                ) { onChoice(p); onDismiss() }
            }
        }
    }
}

@Composable
internal fun ProjectDialog(visible: Boolean, onDismiss: () -> Unit, projects: List<Project>, current: String?, subtask: Boolean = false, onChoice: (String?) -> Unit) {
    val leaves = stringResource(R.string.leaves_parent)
    val title = stringResource(R.string.project)
    val inbox = stringResource(R.string.inbox)
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        Page {
            title(title)
            if (subtask) note(leaves)
            button(inbox, key = "none", icon = R.drawable.ic_inbox, iconColor = InboxColor, selected = current == null) { onChoice(null); onDismiss() }
            projectTree(projects).forEach { (project, _) ->
                button(
                    project.name, key = project.id, icon = R.drawable.ic_project, iconColor = listColor(project.color),
                    selected = project.id == current,
                ) { onChoice(project.id); onDismiss() }
            }
        }
    }
}

/** Asks before [what] is gone for good: only a task can be brought back afterwards. */
@Composable
internal fun DeleteDialog(visible: Boolean, onDismiss: () -> Unit, question: String, what: String, onDelete: () -> Unit) {
    // Kept while the dialog fades out.
    var shown by remember { mutableStateOf(what) }
    if (visible && what.isNotEmpty()) shown = what
    AlertDialog(
        visible = visible,
        onDismissRequest = onDismiss,
        title = { Text(question, textAlign = TextAlign.Center) },
        text = { Text(shown, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = { onDismiss(); onDelete() }) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = onDismiss) },
    )
}

/** Any number of the account's [labels]; [onChoice] gets those that were added and taken away. Going back changes nothing. */
@Composable
internal fun LabelsDialog(visible: Boolean, onDismiss: () -> Unit, labels: List<Label>, current: List<String>, onChoice: (added: List<String>, removed: List<String>) -> Unit) {
    val title = stringResource(R.string.labels)
    val ok = stringResource(R.string.ok)
    var chosen by rememberSaveable(visible) { mutableStateOf(current) }
    // Labels given or taken elsewhere while the page is open are not the user's choice here.
    val before by rememberSaveable(visible) { mutableStateOf(current) }
    fun save() {
        val added = chosen - before.toSet()
        val removed = before - chosen.toSet()
        if (added.isNotEmpty() || removed.isNotEmpty()) onChoice(added, removed)
        onDismiss()
    }
    Dialog(visible = visible, onDismissRequest = onDismiss) {
        val list = rememberTransformingLazyColumnState()
        Page(list, edge = { EdgeAction(ok, R.drawable.ic_check) { save() } }) {
            title(title)
            labels.forEach { label ->
                val on = label.id in chosen
                button(label.name, key = label.id, icon = R.drawable.ic_label, iconColor = listColor(label.color), selected = on) {
                    chosen = if (on) chosen - label.id else chosen + label.id
                }
            }
        }
    }
}
