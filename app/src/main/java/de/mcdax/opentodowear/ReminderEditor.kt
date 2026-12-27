package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.DatePicker
import androidx.wear.compose.material3.Dialog
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.TimePicker
import java.time.Instant

/*
 * The reminders of a task, for a new task and an existing one alike.
 */

/** What can be chosen without the date and time pickers, in minutes from the date or the deadline. */
private val BEFORE_DATE = listOf(0, -10, -30, -60, -1440)
private val BEFORE_DEADLINE = listOf(0, -1440)

/**
 * The quick choices for one reminder of [task]: only what is still to come at [now] (of the server), be it on a later
 * date of a repeating task, and is not set by one of the [others]. [current], the reminder to be changed, is always among
 * them if it depends on a date.
 */
internal fun reminderChoices(task: Task, current: Reminder?, others: List<Reminder>, now: Long, clock: Clock): List<Reminder> {
    fun Reminder.same(other: Reminder) = kind == other.kind && offset == other.offset
    val quick = BEFORE_DATE.map { Reminder(kind = RELATIVE, offset = it) } + BEFORE_DEADLINE.map { Reminder(kind = DEADLINE, offset = it) }
    val open = quick.filter { r ->
        val at = r.dueAt(task, clock.zone)
        at != null && (at > now || r.kind == RELATIVE && task.recurrence != null) && others.none { it.same(r) }
    }
    return if (current == null || current.kind !in setOf(RELATIVE, DEADLINE) || open.any { it.same(current) }) open
    else listOf(Reminder(kind = current.kind, offset = current.offset ?: 0)) + open
}

/**
 * All reminders of [task], to add, change and delete them. Without any, the choices for the first one open right away.
 * [reminders]: with ids, which [onChange] (null: a new one) and [onDelete] are called with.
 */
@Composable
internal fun RemindersDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
    repo: Repository,
    clock: Clock,
    task: Task,
    reminders: List<Reminder>,
    onChange: (id: String?, new: Reminder) -> Unit,
    onDelete: (id: String) -> Unit,
) {
    val texts = rememberTexts()
    val context = LocalContext.current
    val permission = rememberReminderPermission(repo)
    // The reminder being changed; "" is a new one.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    // A fixed time is chosen in two steps.
    var picking by rememberSaveable { mutableStateOf(false) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }
    var passed by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val empty = reminders.isEmpty()
    val open = editing ?: "".takeIf { visible && empty }

    fun close() {
        editing = null
        passed = false
        if (empty) onDismiss()
    }

    fun choose(new: Reminder) {
        onChange(open?.ifEmpty { null }, new)
        permission.ask()
        editing = null
        passed = false
        // The first one is all most tasks need.
        if (reminders.size <= 1) onDismiss()
    }

    val title = stringResource(R.string.reminders)
    val add = stringResource(R.string.add_reminder)
    val off = stringResource(R.string.reminders_off)
    val allow = stringResource(R.string.allow_notifications)
    val allowWhy = stringResource(R.string.allow_notifications_why)
    val placeWhy = stringResource(R.string.reminder_place_why)
    /** Why the watch will not remind, if so. */
    fun PageScope.obstacle(on: Boolean) {
        if (!on) note(off) else if (!permission.given) button(allow, icon = R.drawable.ic_bell, value = allowWhy, onClick = permission.allow)
    }
    Dialog(visible = visible && !empty, onDismissRequest = onDismiss) {
        val on = remember { SettingsStore.get(context).flow.value.reminders }
        Page {
            title(title)
            obstacle(on)
            for (r in reminders) {
                button(
                    texts.reminder(r, task), key = r.id, icon = if (r.kind == DEADLINE) R.drawable.ic_deadline else R.drawable.ic_bell,
                    value = if (r.atPlace) placeWhy else r.at(task, clock)?.let { texts.moment(it, clock) },
                ) { editing = r.id }
            }
            button(add, icon = R.drawable.ic_add) { editing = "" }
        }
    }

    val current = reminders.firstOrNull { it.id == open }
    val change = stringResource(R.string.change_reminder)
    val fixed = stringResource(R.string.reminder_fixed)
    val pick = stringResource(R.string.pick_date_time)
    val tooLate = stringResource(R.string.reminder_passed)
    val delete = stringResource(R.string.delete)
    val error = MaterialTheme.colorScheme.error
    Dialog(visible = visible && open != null, onDismissRequest = ::close) {
        // What was open stays while the page slides away.
        val shown = remember { current }
        val on = remember { SettingsStore.get(context).flow.value.reminders }
        val list = rememberTransformingLazyColumnState()
        // Asked from further down, the answer would otherwise appear out of sight.
        LaunchedEffect(passed) { if (passed) list.animateScrollToItem(0) }
        Page(list) {
            title(if (shown == null) add else change)
            if (empty) obstacle(on)
            if (passed) note(tooLate, "passed", error, live = true)
            if (shown?.atPlace == true) note(placeWhy) else {
                val now = repo.serverNow()
                for (r in reminderChoices(task, shown, reminders.filter { it.id != shown?.id }, now, clock)) {
                    button(
                        texts.reminder(r, task), key = "${r.kind} ${r.offset}", icon = if (r.kind == DEADLINE) R.drawable.ic_deadline else R.drawable.ic_bell,
                        value = r.at(task, clock)?.takeIf { it > now }?.let { texts.moment(it, clock) },
                        selected = if (shown == null) null else r.kind == shown.kind && r.offset == shown.offset,
                    ) { choose(r) }
                }
                val at = shown?.takeIf { it.kind == ABSOLUTE }?.at(task, clock)
                button(fixed, icon = R.drawable.ic_edit, value = at?.let { texts.moment(it, clock) } ?: pick, selected = if (shown == null) null else at != null) {
                    passed = false
                    picking = true
                }
            }
            if (shown != null) button(delete, icon = R.drawable.ic_delete, colors = { dangerColors() }) { deleting = true }
        }
    }
    DeleteDialog(visible && deleting, { deleting = false }, stringResource(R.string.delete_reminder), current?.let { texts.reminder(it, task) }.orEmpty()) {
        current?.let { onDelete(it.id) }
        editing = null
        if (reminders.size <= 1) onDismiss()
    }

    Dialog(visible = visible && picking, onDismissRequest = { picking = false; day = null }) {
        val before = remember { current?.takeIf { it.kind == ABSOLUTE }?.at(task, clock)?.let { Instant.ofEpochMilli(it).atZone(clock.zone).toLocalDateTime() } }
        val today = clock.now.toLocalDate()
        val chosen = parseDate(day)
        if (chosen == null) {
            DatePicker(
                initialDate = maxOf(before?.toLocalDate() ?: today, today),
                onDatePicked = { day = it.toString() },
                minValidDate = today,
            )
        } else {
            TimePicker(initialTime = before?.toLocalTime() ?: repo.now().now.toLocalTime(), onTimePicked = { time ->
                val at = chosen.atTime(time).atZone(clock.zone).toInstant().toEpochMilli()
                picking = false
                day = null
                if (at > repo.serverNow()) choose(Reminder(kind = ABSOLUTE, fireAt = at)) else passed = true
            })
        }
    }
}

/** When it goes off next: put off, that is not what the date of the task says. */
private fun Reminder.at(task: Task, clock: Clock): Long? = fireAt ?: dueAt(task, clock.zone)

/** The value of the row that leads to the [reminders] of [task]; null without any. */
internal fun Texts.reminders(reminders: List<Reminder>, task: Task, clock: Clock): String? = when (reminders.size) {
    0 -> null
    1 -> reminders.single().let { r -> r.at(task, clock)?.takeIf { r.kind == ABSOLUTE }?.let { moment(it, clock) } ?: reminder(r, task) }
    else -> reminders.size.toString()
}
