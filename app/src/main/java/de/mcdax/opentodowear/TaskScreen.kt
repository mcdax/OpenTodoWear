package de.mcdax.opentodowear

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.launch

private enum class Editor { DATE, DEADLINE, PRIORITY, REMINDERS, NAME, DESCRIPTION, PROJECT, LABELS, FOCUS_FULL }

/** One task: read it, change it, tick it off, split it, delete it. */
@Composable
internal fun TaskScreen(
    repo: Repository,
    state: AppState,
    id: String,
    list: TransformingLazyColumnState,
    onTask: (String) -> Unit,
    onFocus: (running: Boolean) -> Unit,
    onComments: (String) -> Unit,
    onAddSubtask: (String) -> Unit,
    onGone: () -> Unit,
) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val data = state.data
    val taskId = repo.currentId(id)
    val found = data.tasks.firstOrNull { it.id == taskId }
    // Keeps its content while the screen slides away after the task was done.
    var last by remember { mutableStateOf(found) }
    if (found != null) last = found
    if (state.loaded && found == null) LaunchedEffect(Unit) { onGone() }
    val task = last ?: return
    val habit = data.habit(taskId)
    var editor by rememberSaveable { mutableStateOf<Editor?>(null) }

    val moment = task.due?.moment(clock.zone)
    val dateText = moment?.let { texts.moment(it, clock.today) }
    val deadline = parseDate(task.deadline)
    val project = data.projects.firstOrNull { it.id == task.projectId }
    val labels = task.labels.mapNotNull { l -> data.labels.firstOrNull { it.id == l }?.name }
    val subtasks = remember(data, taskId) { treeRows(descendants(data.tasks, taskId)) }

    val date = stringResource(R.string.date)
    val none = stringResource(R.string.none)
    val deadlineTitle = stringResource(R.string.deadline)
    val priority = stringResource(R.string.priority)
    val subtasksTitle = stringResource(R.string.subtasks)
    val addSubtask = stringResource(R.string.add_subtask)
    val repeats = stringResource(R.string.repeats)
    val complete = stringResource(R.string.complete)
    val inbox = stringResource(R.string.inbox)
    val focused = remember(data, clock, taskId) { data.focusOf(clock.today).any { it.id == taskId } }
    val focus = stringResource(if (focused) R.string.focus_remove else R.string.focus_add)
    val session = remember(data, clock, taskId) { repo.focusView()?.run?.takeIf { it.taskId == taskId && it.active } }
    val timer = stringResource(if (session != null) phaseName(session) else R.string.focus_start)
    val delete = stringResource(if (subtasks.isEmpty()) R.string.delete else R.string.delete_with_subtasks)
    val reminders = remember(data.reminders, taskId) { data.remindersOf(taskId) }
    val remindersTitle = stringResource(R.string.reminders)
    val commentsTitle = stringResource(R.string.comments)
    // Only known once they were opened.
    val comments = if (taskId in data.commentsOf) data.comments.count { it.taskId == taskId } else 0
    val name = stringResource(R.string.name)
    val edit = stringResource(R.string.edit)
    val description = stringResource(R.string.description)
    val projectTitle = stringResource(R.string.project)
    val labelsTitle = stringResource(R.string.labels)
    val projects = remember(data, task) { data.projectsFor(task) }

    // A repeating task comes back with its next date; this screen is about the one just done.
    fun finish(change: suspend () -> Unit) {
        scope.launch {
            if (!repo.saved(change)) return@launch
            haptics.performHapticFeedback(HapticFeedbackType.Confirm)
            onGone()
        }
    }

    Page(list) {
        // What this watch cannot read it must not overwrite either.
        head { modifier ->
            val change = if (task.title == UNREADABLE) Modifier else Modifier.clickable(onClickLabel = edit, role = Role.Button) { editor = Editor.NAME }
            Column(modifier.then(change).padding(start = topTextPadding(), end = topTextPadding(), bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val style = if (largeText()) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium
                if (task.title == UNREADABLE) Text(task.title, style = style, textAlign = TextAlign.Center)
                else EditableText(task.title, style, align = TextAlign.Center)
                val place = listOf(project?.name ?: inbox) + labels
                Text(
                    place.joinToString(" · "), Modifier.padding(top = 2.dp), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (habit?.avoid != true) button(complete, icon = R.drawable.ic_check, colors = { ButtonDefaults.buttonColors() }) { finish { repo.complete(taskId) } }
        button(
            date, icon = if (task.recurrence != null) R.drawable.ic_repeat else R.drawable.ic_today,
            iconColor = moment?.takeIf { habit == null }?.let { dateColor(it, clock) }, // a habit is never late
            value = listOfNotNull(dateText ?: none, repeats.takeIf { task.recurrence != null }).joinToString(" · "),
        ) { editor = Editor.DATE }
        button(remindersTitle, icon = R.drawable.ic_bell, value = texts.reminders(reminders, task, clock) ?: none) { editor = Editor.REMINDERS }
        button(
            deadlineTitle, icon = R.drawable.ic_deadline, iconColor = deadline?.let { deadlineColor(it, clock.today) },
            value = deadline?.let { texts.day(it, clock.today) } ?: none,
        ) { editor = Editor.DEADLINE }
        button(priority, icon = R.drawable.ic_flag, iconColor = priorityColor(task.priority), value = texts.priority(task.priority)) {
            editor = Editor.PRIORITY
        }
        button(commentsTitle, icon = R.drawable.ic_comment, value = comments.takeIf { it > 0 }?.toString()) { onComments(taskId) }
        button(focus, key = "focus", icon = R.drawable.ic_goal, iconColor = TodayColor.takeIf { focused }) {
            scope.launch {
                repo.saved {
                    if (repo.setFocus(taskId, !focused)) haptics.performHapticFeedback(HapticFeedbackType.Confirm) else editor = Editor.FOCUS_FULL
                }
            }
        }
        button(timer, key = "timer", icon = R.drawable.ic_timer, iconColor = TodayColor.takeIf { session != null }) { onFocus(session != null) }
        if (projects.isNotEmpty()) button(
            projectTitle, icon = if (project == null) R.drawable.ic_inbox else R.drawable.ic_project,
            iconColor = if (project == null) InboxColor else listColor(project.color), value = project?.name ?: inbox,
        ) { editor = Editor.PROJECT }
        if (data.labels.isNotEmpty()) button(labelsTitle, icon = R.drawable.ic_label, value = labels.joinToString(", ").ifEmpty { none }) { editor = Editor.LABELS }
        // Of any length, so it comes after what is changed most often.
        val about = plainText(task.description)
        val describe = { editor = Editor.DESCRIPTION }.takeIf { task.description != UNREADABLE }
        if (about.isBlank()) button(description, key = "description", icon = R.drawable.ic_notes, value = none) { describe?.invoke() }
        else card(description, about, "description", clickLabel = edit, onClick = describe)
        if (subtasks.isNotEmpty()) heading(subtasksTitle, "subtasks")
        button(addSubtask, icon = R.drawable.ic_subtask) { onAddSubtask(taskId) }
        subtasks.forEach { row ->
            entry(row.task.id) { modifier, transformation ->
                TaskRow(repo, row, ListRef(ListKind.PROJECT), data, clock, texts, modifier.animateItem(), transformation) { onTask(row.task.id) }
            }
        }
        // Last, where nobody gets by accident; "Undo" brings it back.
        button(delete, icon = R.drawable.ic_delete, colors = { dangerColors() }) { finish { repo.delete(taskId) } }
    }

    DateDialog(
        editor == Editor.DATE, { editor = null }, repo, clock, task, deadline = false,
        onSkip = if (task.canSkip && habit?.canSkip != false) { { finish { repo.skip(taskId) } } } else null,
    ) { choice -> repo.launch { repo.edit(taskId, choice.fields) { it.dated(choice) } } }
    DateDialog(editor == Editor.DEADLINE, { editor = null }, repo, clock, task, deadline = true) { choice ->
        repo.launch { repo.edit(taskId, setOf(Field.DEADLINE)) { it.copy(deadline = choice.due?.date) } }
    }
    AlertDialog(
        visible = editor == Editor.FOCUS_FULL,
        onDismissRequest = { editor = null },
        title = { Text(stringResource(R.string.focus_today), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.focus_full, FOCUS_MAX), textAlign = TextAlign.Center) },
        edgeButton = { AlertDialogDefaults.EdgeButton(onClick = { editor = null }) },
    )
    PriorityDialog(editor == Editor.PRIORITY, { editor = null }, task.priority) { p ->
        repo.launch { repo.edit(taskId, setOf(Field.PRIORITY)) { it.copy(priority = p) } }
    }
    RemindersDialog(
        editor == Editor.REMINDERS, { editor = null }, repo, clock, task, reminders,
        onChange = { id, new -> repo.launch { if (id == null) repo.addReminder(taskId, new) else repo.changeReminder(taskId, id, new) } },
        onDelete = { id -> repo.launch { repo.deleteReminder(id) } },
    )
    TextDialog(editor == Editor.NAME, { editor = null }, name, task.title, required = true) { t ->
        if (t != task.title) repo.launch { repo.edit(taskId, setOf(Field.TITLE)) { it.copy(title = t) } }
    }
    // As it was when the page was opened: it may change elsewhere meanwhile.
    val (before, version) = rememberSaveable(editor == Editor.DESCRIPTION) { arrayListOf(task.description, task.bodyVersion) }
    TextDialog(editor == Editor.DESCRIPTION, { editor = null }, description, before, required = false) { t ->
        if (t != before) repo.launch { repo.describe(taskId, t, before, version) }
    }
    ProjectDialog(editor == Editor.PROJECT, { editor = null }, projects, task.projectId, subtask = data.tasks.any { it.id == task.parentId }) { p -> repo.launch { repo.move(taskId, p) } }
    LabelsDialog(editor == Editor.LABELS, { editor = null }, data.labels, task.labels) { added, removed ->
        repo.launch { repo.edit(taskId, setOf(Field.LABELS)) { it.copy(labels = (it.labels - removed.toSet() + added).distinct()) } }
    }
}
