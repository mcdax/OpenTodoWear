package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.material3.ButtonDefaults
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.ZoneId

private enum class Part { LINE, NAME, DESCRIPTION, LABELS, DATE, DEADLINE, PRIORITY, PROJECT, REMINDERS }

/**
 * Adds a task in two steps: say or type it, then check what was understood and change it if needed. Without a
 * connection the line is kept as it is and read when it is sent.
 */
@Composable
internal fun AddScreen(repo: Repository, state: AppState, ref: ListRef, parentId: String?, testLine: String?, dictate: Boolean, onDone: () -> Unit) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val data = state.data
    var line by rememberSaveable { mutableStateOf(testLine) }
    // JSON, so that the draft survives the input screen and the watch falling asleep.
    var saved by rememberSaveable { mutableStateOf<String?>(null) }
    var offline by rememberSaveable { mutableStateOf(false) }
    var part by rememberSaveable { mutableStateOf<Part?>(null) }
    val draft = remember(saved) { saved?.let { AppJson.decodeFromString<Draft>(it) } }
    val defaults = remember(ref, parentId) {
        val parent = data.tasks.firstOrNull { it.id == parentId?.let(repo::currentId) }
        if (parent != null) Task(id = "", parentId = parent.id, projectId = parent.projectId, sectionId = parent.sectionId)
        else defaultsFor(ref, clock.today)
    }

    fun change(change: (Draft) -> Draft) {
        draft?.let { saved = AppJson.encodeToString(Draft.serializer(), change(it)) }
    }

    LaunchedEffect(line) {
        val text = line ?: return@LaunchedEffect
        if (saved != null || offline) return@LaunchedEffect
        try {
            saved = AppJson.encodeToString(Draft.serializer(), draft(text, repo.parse(text), defaults, ZoneId.systemDefault()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Line not read", e)
            offline = true
        }
    }

    val input = rememberTextInput { line = it; saved = null; offline = false }

    val reminderWarning = stringResource(R.string.reminder_text_only)
    val title = stringResource(if (parentId != null) R.string.add_subtask else R.string.add_task)
    var offeredSpeech by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    // Only once the account is read: before that nobody knows whether it is locked.
    LaunchedEffect(dictate, state.loaded) {
        if (!dictate || !state.loaded || offeredSpeech) return@LaunchedEffect
        // Once per tap, even if it leads nowhere: the microphone must not open later by itself.
        offeredSpeech = true
        // A watch face may still have the shortcut from before it was switched off.
        val wanted = SettingsStore.get(context).flow.value.shortcutSpeech
        if (wanted && line == null && !state.halted && state.problem != Problem.SIGNED_OUT) input.speak?.invoke(title)
    }
    val save = stringResource(R.string.save)
    val speak = stringResource(R.string.speak)
    val type = stringResource(R.string.type)
    val example = exampleText(R.string.task_example, state.data.encrypted)
    val name = stringResource(R.string.name)
    val none = stringResource(R.string.none)
    val noDate = stringResource(R.string.no_date)
    val date = stringResource(R.string.date)
    val deadlineTitle = stringResource(R.string.deadline)
    val priority = stringResource(R.string.priority)
    val project = stringResource(R.string.project)
    val labels = stringResource(R.string.labels)
    val description = stringResource(R.string.description)
    val remindersTitle = stringResource(R.string.reminders)
    val inbox = stringResource(R.string.inbox)
    val reading = stringResource(R.string.reading)
    val offlineText = stringResource(if (state.halted) R.string.save_locked else R.string.offline)
    val offlineNote = stringResource(if (state.halted) R.string.add_locked else R.string.add_offline)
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
        if (saving) return
        saving = true
        scope.launch {
            if (repo.saved(block)) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                onDone()
            } else saving = false
        }
    }

    // First on both pages and of the same height: it must not move away from the finger when the answer arrives.
    val large = largeText()
    fun PageScope.saveButton(key: String, value: String?, add: suspend () -> Unit) =
        button(save, key, R.drawable.ic_check, value = value.takeUnless { large }, colors = { ButtonDefaults.buttonColors() }, enabled = !saving) { finish(add) }

    // The answer may arrive while the line is being changed.
    if (draft == null || part == Part.LINE) {
        Page {
            title(title)
            // Not everybody wants to wait for the server; the line is complete either way.
            if (offline) saveButton("save", offlineText) { repo.addLine(text, defaults) }
            button(text, key = "line", icon = R.drawable.ic_edit) { part = Part.LINE }
            if (offline) note(offlineNote, "state", live = true) else if (draft == null) note(reading, "state", live = true)
        }
        TextDialog(part == Part.LINE, { part = null }, title, text, required = true) { t ->
            if (t != text) {
                line = t
                saved = null
                offline = false
            }
        }
        return
    }

    val task = draft.task
    val names = task.labels.mapNotNull { id -> data.labels.firstOrNull { it.id == id }?.name } + draft.newLabels
    // Labels that are created with the task have their name instead of an id.
    val choices = data.labels + draft.newLabels.map { Label(it, it) }
    val dateText = task.due?.moment(clock.zone)?.let { texts.moment(it, clock.today) }
    val dates = listOfNotNull(dateText ?: none, repeats.takeIf { task.recurrence != null }).joinToString(" · ")
    // The account's own reminder is only set when the task is saved; what is shown has the place in the list as its id.
    val reminders = (if (draft.chosen || draft.reminders.isNotEmpty()) draft.reminders else listOfNotNull(data.prefs.defaultReminder(task.due)))
        .filter { it.dueAt(task, clock.zone) != null }.mapIndexed { i, r -> r.copy(id = i.toString()) }

    fun remind(new: List<Reminder>) = change { d -> d.copy(reminders = new.map { it.copy(id = "") }, chosen = true) }
    Page {
        title(title)
        if (draft.reminderAsText) note(reminderWarning, "reminder", live = true)
        saveButton("save", dateText ?: noDate) { repo.add(task, draft.newLabels, draft.reminders, draft.chosen) }
        button(task.title, key = "name", icon = R.drawable.ic_edit) { part = Part.NAME }
        button(
            date, icon = if (task.recurrence != null) R.drawable.ic_repeat else R.drawable.ic_today,
            iconColor = task.due?.moment(clock.zone)?.let { dateColor(it, clock) },
            value = dates,
        ) { part = Part.DATE }
        button(remindersTitle, icon = R.drawable.ic_bell, value = texts.reminders(reminders, task, clock) ?: none) { part = Part.REMINDERS }
        button(deadlineTitle, icon = R.drawable.ic_deadline, value = parseDate(task.deadline)?.let { texts.day(it, clock.today) } ?: none) { part = Part.DEADLINE }
        button(priority, icon = R.drawable.ic_flag, iconColor = priorityColor(task.priority), value = texts.priority(task.priority)) { part = Part.PRIORITY }
        if (parentId == null) {
            val p = data.projects.firstOrNull { it.id == task.projectId }
            button(project, icon = if (p == null) R.drawable.ic_inbox else R.drawable.ic_project, iconColor = if (p == null) InboxColor else listColor(p.color), value = p?.name ?: inbox) {
                part = Part.PROJECT
            }
        }
        if (choices.isNotEmpty()) button(labels, icon = R.drawable.ic_label, value = names.joinToString(", ").ifEmpty { none }) { part = Part.LABELS }
        button(description, icon = R.drawable.ic_notes, value = task.description.ifBlank { none }) { part = Part.DESCRIPTION }
        // Again at the end, for whoever has gone through all of it.
        saveButton("save at the end", null) { repo.add(task, draft.newLabels, draft.reminders, draft.chosen) }
    }

    TextDialog(part == Part.NAME, { part = null }, name, task.title, required = true) { t -> change { it.copy(task = it.task.copy(title = t)) } }
    TextDialog(part == Part.DESCRIPTION, { part = null }, description, task.description, required = false) { t ->
        change { it.copy(task = it.task.copy(description = t)) }
    }
    LabelsDialog(part == Part.LABELS, { part = null }, choices, task.labels + draft.newLabels) { added, removed ->
        change { d ->
            val gone = removed.toSet()
            d.copy(task = d.task.copy(labels = d.task.labels - gone + added), newLabels = d.newLabels - gone)
        }
    }
    RemindersDialog(
        part == Part.REMINDERS, { part = null }, repo, clock, task, reminders,
        onChange = { id, new -> remind(if (id == null) reminders + new else reminders.map { if (it.id == id) new else it }) },
        onDelete = { id -> remind(reminders.filter { it.id != id }) },
    )
    DateDialog(part == Part.DATE, { part = null }, repo, clock, task, deadline = false) { c -> change { it.copy(task = it.task.dated(c)) } }
    DateDialog(part == Part.DEADLINE, { part = null }, repo, clock, task, deadline = true) { c ->
        change { it.copy(task = it.task.copy(deadline = c.due?.date)) }
    }
    PriorityDialog(part == Part.PRIORITY, { part = null }, task.priority) { p -> change { it.copy(task = it.task.copy(priority = p)) } }
    ProjectDialog(part == Part.PROJECT, { part = null }, data.projects, task.projectId) { id ->
        change { it.copy(task = it.task.copy(projectId = id, sectionId = null)) }
    }
}
