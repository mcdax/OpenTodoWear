package de.mcdax.wristlist

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.ButtonDefaults
import kotlinx.coroutines.CancellationException

private enum class Part { DATE, DEADLINE, PRIORITY, PROJECT }

/**
 * Adds a task in two steps: say or type it, then check what was understood and change it if needed. Without a
 * connection the line is kept as it is and read when it is sent.
 */
@Composable
internal fun AddScreen(repo: Repository, state: AppState, ref: ListRef, parentId: String?, testLine: String?, onDone: () -> Unit) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val haptics = LocalHapticFeedback.current
    val data = state.data
    var line by rememberSaveable { mutableStateOf(testLine) }
    // JSON, so that the draft survives the input screen and the watch falling asleep.
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    var offline by rememberSaveable { mutableStateOf(false) }
    var part by rememberSaveable { mutableStateOf<Part?>(null) }
    val draft = remember(saved) { saved?.let { AppJson.decodeFromString<Draft>(it) } }
    val defaults = remember(ref, parentId) {
        val parent = data.tasks.firstOrNull { it.id == parentId }
        if (parent != null) Task(id = "", parentId = parentId, projectId = parent.projectId, sectionId = parent.sectionId)
        else defaultsFor(ref, clock.today)
    }

    fun change(change: (Draft) -> Draft) {
        draft?.let { saved = AppJson.encodeToString(Draft.serializer(), change(it)) }
    }

    LaunchedEffect(line) {
        val text = line ?: return@LaunchedEffect
        if (saved != null || offline) return@LaunchedEffect
        try {
            saved = AppJson.encodeToString(Draft.serializer(), draft(text, repo.parse(text), defaults))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Line not read", e)
            offline = true
        }
    }

    val input = rememberTextInput { line = it; saved = null; offline = false }
    val renamed = rememberTextInput { text -> change { it.copy(task = it.task.copy(title = text)) } }
    val described = rememberTextInput { text -> change { it.copy(task = it.task.copy(description = text)) } }

    val title = stringResource(if (parentId != null) R.string.add_subtask else R.string.add_task)
    val save = stringResource(R.string.save)
    val speak = stringResource(R.string.speak)
    val type = stringResource(R.string.type)
    val example = stringResource(R.string.task_example)
    val name = stringResource(R.string.name)
    val none = stringResource(R.string.none)
    val date = stringResource(R.string.date)
    val deadlineTitle = stringResource(R.string.deadline)
    val priority = stringResource(R.string.priority)
    val project = stringResource(R.string.project)
    val labels = stringResource(R.string.labels)
    val description = stringResource(R.string.description)
    val inbox = stringResource(R.string.inbox)
    val reading = stringResource(R.string.reading)
    val offlineNote = stringResource(R.string.add_offline)
    val repeats = stringResource(R.string.repeats)

    val text = line
    if (text == null) {
        Page {
            title(title)
            input.speak?.let { s -> button(speak, icon = R.drawable.ic_mic, colors = { ButtonDefaults.buttonColors() }) { s(title) } }
            button(
                type, icon = R.drawable.ic_keyboard,
                colors = { if (input.speak == null) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors() },
            ) { input.type(title) }
            note(example)
        }
        return
    }

    fun finish(block: suspend () -> Unit) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        repo.launch(block)
        onDone()
    }

    if (draft == null) {
        Page(edge = {
            // Not everybody wants to wait for the server; the line is complete either way.
            EdgeAction(save, R.drawable.ic_check, enabled = offline) { finish { repo.addLine(text, defaults) } }
        }) {
            title(title)
            button(text, key = "line", icon = R.drawable.ic_edit) { input.type(title) }
            note(if (offline) offlineNote else reading, "state")
        }
        return
    }

    val task = draft.task
    Page(edge = { EdgeAction(save, R.drawable.ic_check) { finish { repo.add(task, draft.newLabels) } } }) {
        title(title)
        button(task.title, key = "name", icon = R.drawable.ic_edit) { renamed.type(name) }
        button(
            date, icon = if (task.recurrence != null) R.drawable.ic_repeat else R.drawable.ic_today, iconColor = TodayColor.takeIf { task.due != null },
            value = listOfNotNull(task.due?.moment(clock.zone)?.let { texts.moment(it, clock.today) } ?: none, repeats.takeIf { task.recurrence != null })
                .joinToString(" · "),
        ) { part = Part.DATE }
        button(priority, icon = R.drawable.ic_flag, iconColor = priorityColor(task.priority), value = texts.priority(task.priority)) { part = Part.PRIORITY }
        if (parentId == null) {
            val p = data.projects.firstOrNull { it.id == task.projectId }
            button(project, icon = if (p == null) R.drawable.ic_inbox else R.drawable.ic_project, iconColor = p?.let { listColor(it.color) }, value = p?.name ?: inbox) {
                part = Part.PROJECT
            }
        }
        val names = task.labels.mapNotNull { id -> data.labels.firstOrNull { it.id == id }?.name } + draft.newLabels
        if (names.isNotEmpty()) {
            button(labels, icon = R.drawable.ic_label, value = names.joinToString(", "), trailing = "✕") {
                change { it.copy(task = it.task.copy(labels = emptyList()), newLabels = emptyList()) }
            }
        }
        button(deadlineTitle, icon = R.drawable.ic_deadline, value = parseDate(task.deadline)?.let { texts.day(it, clock.today) } ?: none) { part = Part.DEADLINE }
        button(description, icon = R.drawable.ic_notes, value = task.description.ifBlank { none }) { described.type(description) }
    }

    DateDialog(part == Part.DATE, { part = null }, repo, clock.today, task, deadline = false) { c -> change { it.copy(task = it.task.dated(c)) } }
    DateDialog(part == Part.DEADLINE, { part = null }, repo, clock.today, task, deadline = true) { c ->
        change { it.copy(task = it.task.copy(deadline = c.due?.date)) }
    }
    PriorityDialog(part == Part.PRIORITY, { part = null }, task.priority) { p -> change { it.copy(task = it.task.copy(priority = p)) } }
    ProjectDialog(part == Part.PROJECT, { part = null }, data, task.projectId) { id ->
        change { it.copy(task = it.task.copy(projectId = id, sectionId = null)) }
    }
}
