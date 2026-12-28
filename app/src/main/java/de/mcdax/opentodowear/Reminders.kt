package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/*
 * When the watch reminds of a task. The server keeps the reminders and pushes them to phones and browsers; the watch
 * works out by itself when they are due, so that it also reminds offline. The rules are those of OpenTodo
 * (internal/push and web/src/lib/repeatReminder.ts there).
 */

internal const val REMINDER = "reminder"
internal const val COMMENT = "comment"

// Kinds of reminders.
internal const val RELATIVE = "relative"
internal const val DEADLINE = "deadline"
internal const val ABSOLUTE = "absolute"
private val PLACES = setOf("arrive", "leave")

/** A date without a time reminds in the morning. */
private val MORNING = LocalTime.of(9, 0)

/** The server accepts no offset beyond a year. */
private const val MAX_OFFSET = 525_600
private const val MINUTE_MS = 60_000L
private const val DAY_MS = 24 * 60 * MINUTE_MS

/** How far back dates that nobody has done or skipped are still reminded of. */
private const val MISSED_MS = 400 * DAY_MS

/** Only the phone knows where its owner is. */
internal val Reminder.atPlace get() = kind in PLACES

/** Where the time of this date counts; a day without a time is that of the calendar [here]. */
private fun Due.zone(here: ZoneId): ZoneId =
    tz?.takeIf { parseTime(time) != null }?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: here

/** Like the server: a time that a clock change skips means the moment of the change, one that comes twice the first. */
private fun Due.instant(zone: ZoneId): Long? {
    val day = parseDate(date) ?: return null
    val from = zone(zone)
    val wall = day.atTime(parseTime(time) ?: MORNING)
    val skipped = from.rules.getTransition(wall)?.takeIf { it.isGap }
    return (skipped?.instant ?: wall.atZone(from).toInstant()).toEpochMilli()
}

/** When this reminder of [task] is due for the first time; null if the task has no such date. */
internal fun Reminder.dueAt(task: Task, zone: ZoneId): Long? {
    val from = when (kind) {
        RELATIVE -> task.due?.instant(zone)
        DEADLINE -> task.deadline?.let { Due(it).instant(zone) }
        else -> return fireAt
    }
    return from?.plus((offset ?: 0) * MINUTE_MS)
}

/** When it goes off next: put off, that is not what the date of the task says. */
internal fun Reminder.at(task: Task, clock: Clock): Long? = fireAt ?: dueAt(task, clock.zone)

/** Whether its time has passed and it does not come again by itself: it only reminds if the task gets a later date. */
internal fun Reminder.over(task: Task, clock: Clock): Boolean {
    val at = at(task, clock) ?: return false
    val now = clock.now.atZone(clock.zone).toInstant().toEpochMilli()
    if (at > now) return false
    val set = copy(fireAt = at)
    if (set.again(task, now) != null || set.nextMissed(task, now, clock.zone) != null) return false
    // The next date is only known once the task is done, or its rule not known to the watch.
    return kind != RELATIVE || task.recurrence?.let { Repeats.parse(it)?.afterCompletion ?: true } != true
}

/** Reminders after the dates of [task] have changed: they go with them, and count as new. */
internal fun List<Reminder>.follow(task: Task, fields: Set<Field>, zone: ZoneId): List<Reminder> = map {
    val follows = it.kind == RELATIVE && Field.DUE in fields || it.kind == DEADLINE && Field.DEADLINE in fields
    if (it.taskId == task.id && follows) it.copy(fireAt = it.dueAt(task, zone), dismissedAt = null) else it
}

/** [reminder] of [task] became due at [at] and nobody has reacted yet. */
data class Ring(val reminder: Reminder, val task: Task, val at: Long)

/** [due]: what to remind of now, the latest last. [next]: when to look again, epoch ms of the server. */
data class Rings(val due: List<Ring> = emptyList(), val next: Long? = null)

internal fun Snapshot.rings(now: Long, zone: ZoneId): Rings {
    if (reminders.isEmpty()) return Rings()
    val quiet = quietUntil(now, zone)
    if (quiet != null) return Rings(next = quiet)
    val open = tasks.associateBy { it.id }
    val projects = projects.associateBy { it.id }
    val due = ArrayList<Ring>()
    var next: Long? = null
    for (reminder in reminders) {
        if (reminder.atPlace || reminder.deletedAt != null) continue
        val task = open[reminder.taskId]?.takeIf { reminds(it, open, projects) } ?: continue
        val first = reminder.fireAt ?: continue
        val last = if (first > now) null else listOfNotNull(first, reminder.missed(task, now, zone), reminder.again(task, now)?.first).max()
        // One that was over when it was set has nothing left to tell.
        if (last != null && last > remindersSince && last >= reminder.createdAt && (reminder.dismissedAt ?: 0) < last) due += Ring(reminder, task, last)
        val after = if (first > now) first else listOfNotNull(reminder.nextMissed(task, now, zone), reminder.again(task, now)?.second).minOrNull()
        if (after != null && after < (next ?: Long.MAX_VALUE)) next = after
    }
    return Rings(due.sortedBy { it.at }, next)
}

/** The end of an absence during which nothing should remind, if today is part of one. */
private fun Snapshot.quietUntil(now: Long, zone: ZoneId): Long? {
    val days = prefs.away.removeSuffix(" quiet").takeIf { it != prefs.away }?.split("..") ?: return null
    val from = parseDate(days.first()) ?: return null
    val to = parseDate(days.last()) ?: return null
    val today = clockAt(now, zone, prefs.dayStart).today
    return if (today in from..to) startOfDay(to.plusDays(1), prefs.dayStart, zone) else null
}

/** A task that is done, gone or put away with its parent or project does not remind. */
private fun reminds(task: Task, open: Map<String, Task>, projects: Map<String, Project>): Boolean {
    if (task.habitGraduatedAt != null) return false
    val seen = HashSet<String>()
    var parent = task.parentId
    while (parent != null && seen.add(parent)) parent = (open[parent] ?: return false).parentId
    var project = task.projectId?.let(projects::get)
    while (project != null && seen.add(project.id)) {
        if (project.archived) return false
        project = project.parentId?.let(projects::get)
    }
    return true
}

/** The last and the next time of a reminder that comes again until the task is done. */
private fun Reminder.again(task: Task, now: Long): Pair<Long?, Long>? {
    val step = (repeat?.takeIf { it in 15..1440 } ?: return null) * MINUTE_MS
    val first = fireAt?.takeIf { it <= now } ?: return null
    if (kind == ABSOLUTE && task.recurrence != null) return null
    val passed = (now - first) / step
    return (if (passed > 0) first + passed * step else null) to first + (passed + 1) * step
}

/** A repeating task that was left open reminds again on each of its later dates. */
private class Series(reminder: Reminder, val task: Task, val zone: ZoneId) {
    val offset = (reminder.offset ?: 0) * MINUTE_MS
    val rule = task.recurrence?.let(Repeats::parse)?.takeIf { !it.afterCompletion }
    val first = parseDate(task.due?.date)

    fun at(day: LocalDate): Long? = task.due?.copy(date = day.toString())?.instant(zone)?.plus(offset)

    /** The last date after the task's own that can be due by [now], in the calendar that its dates are from. */
    fun until(now: Long): LocalDate = Instant.ofEpochMilli(now - offset).atZone(task.due?.zone(zone) ?: zone).toLocalDate()
}

private fun Reminder.series(task: Task, now: Long, zone: ZoneId): Series? {
    val first = fireAt ?: return null
    if (kind != RELATIVE || offset == null || first > now || now - first > MISSED_MS) return null
    return Series(this, task, zone).takeIf { it.rule != null && it.first != null }
}

private fun Reminder.missed(task: Task, now: Long, zone: ZoneId): Long? {
    val s = series(task, now, zone) ?: return null
    val day = s.rule!!.latest(s.first!!, s.until(now)) ?: return null
    val at = s.at(day) ?: return null
    // Still to come today: then the one before it is the last.
    val last = if (at > now) s.rule.latest(s.first, day.minusDays(1))?.let(s::at) else at
    return last?.takeIf { it > fireAt!! }
}

private fun Reminder.nextMissed(task: Task, now: Long, zone: ZoneId): Long? {
    val s = series(task, now, zone) ?: return null
    val seen = maxOf(fireAt!!, dismissedAt ?: 0)
    var day = s.rule!!.latest(s.first!!, s.until(now)) ?: s.first
    repeat(3) {
        if (day != s.first) {
            if (s.rule.until != null && day > s.rule.until) return null
            s.at(day)?.takeIf { it > now && it > seen }?.let { return it }
        }
        day = s.rule.after(s.first, day) ?: return null
    }
    return null
}

/**
 * Reminders whose task got another date from somebody else in a shared project, with the moment they are due now. The
 * server moves only those of the one who changed the date. If [new] has another moment already, a device of this
 * account was faster.
 */
internal fun movedByOthers(old: Snapshot, new: Snapshot, zone: ZoneId): List<Pair<String, Long?>> {
    val before = old.tasks.filter { it.projectId in new.shared }.associateBy { it.id }
    if (before.isEmpty()) return emptyList()
    val fired = old.reminders.associate { it.id to it.fireAt }
    val now = new.tasks.associateBy { it.id }
    return new.reminders.mapNotNull { r ->
        val was = before[r.taskId] ?: return@mapNotNull null
        val task = now[r.taskId] ?: return@mapNotNull null
        val changed = r.kind == RELATIVE && was.due != task.due || r.kind == DEADLINE && was.deadline != task.deadline
        if (!changed || r.id !in fired || fired[r.id] != r.fireAt) return@mapNotNull null
        r.dueAt(task, zone).let { at -> (r.id to at).takeIf { at != r.fireAt } }
    }
}

/**
 * Reminders the server has put an hour off, with the moment they are really due. It reckons a date without a time zone
 * with the offset of the day it was set, although a clock change may lie in between.
 */
internal fun Snapshot.offByClockChange(now: Long, zone: ZoneId): List<Pair<String, Long?>> {
    val moment = Instant.ofEpochMilli(now)
    val offsets = setOfNotNull(zone.rules.getOffset(moment), zone.rules.previousTransition(moment)?.offsetBefore)
    val byId = tasks.associateBy { it.id }
    return reminders.mapNotNull { r ->
        val task = byId[r.taskId] ?: return@mapNotNull null
        // One that came too early and was answered stays answered.
        if (r.kind == ABSOLUTE || r.atPlace || (r.fireAt ?: 0) <= now && r.dismissedAt != null) return@mapNotNull null
        // One that is over by the right time has been put off by the user.
        val right = r.dueAt(task, zone)?.takeIf { it > now && it != r.fireAt } ?: return@mapNotNull null
        (r.id to right).takeIf { offsets.any { r.fireAt == r.dueAt(task, it) } }
    }
}

/**
 * Reminders that are still to come at the time of the zone [from], where the watch was before, with the moment they are
 * due in the zone [to]: "9 o'clock" is that of the place one is at. The server does not know when somebody travels.
 */
internal fun Snapshot.leftBehind(now: Long, from: String, to: ZoneId): List<Pair<String, Long?>> {
    if (from == to.id) return emptyList()
    val before = runCatching { ZoneId.of(from) }.getOrNull() ?: return emptyList()
    val byId = tasks.associateBy { it.id }
    return reminders.mapNotNull { r ->
        val task = byId[r.taskId] ?: return@mapNotNull null
        // Put off by the user, or meant as a moment of its own: stays.
        if (r.kind == ABSOLUTE || r.atPlace || (r.fireAt ?: 0) <= now || r.fireAt != r.dueAt(task, before)) return@mapNotNull null
        r.dueAt(task, to).let { at -> (r.id to at).takeIf { at != r.fireAt } }
    }
}

// --- Changes ---

/** A new reminder of a task; [Reminder.kind], [Reminder.offset] and [Reminder.repeat] of [new] count. Returns its id. */
internal fun Stamper.addReminder(task: Task, new: Reminder, zone: ZoneId): String {
    val id = java.util.UUID.randomUUID().toString()
    // The task first, see [Snapshot.with].
    set(REMINDER, id, "task_id", task.id)
    times(id, new.copy(fireAt = new.dueAt(task, zone), dismissedAt = null))
    if (new.repeat != null) set(REMINDER, id, "repeat_minutes", JsonPrimitive(new.repeat))
    set(REMINDER, id, "created_at", JsonPrimitive(ts))
    set(REMINDER, id, "deleted_at", JsonNull)
    return id
}

internal fun Stamper.changeReminder(task: Task, id: String, new: Reminder, zone: ZoneId) {
    val at = new.dueAt(task, zone)
    // Over already: nobody wants to be told now, neither here nor by the server.
    times(id, new.copy(fireAt = at, dismissedAt = ts.takeIf { at != null && at <= it }))
}

private fun Stamper.times(id: String, new: Reminder) {
    set(REMINDER, id, "kind", new.kind)
    set(REMINDER, id, "offset_minutes", JsonPrimitive(new.offset.takeIf { new.kind != ABSOLUTE }))
    ringAt(id, new.fireAt, new.dismissedAt)
}

/** Reminds at [at], whatever happened before. A field is set only once: of two values with one stamp the server keeps the first. */
internal fun Stamper.ringAt(id: String, at: Long?, dismissedAt: Long? = null) {
    set(REMINDER, id, "fire_at", JsonPrimitive(at))
    set(REMINDER, id, "delivered_at", JsonNull)
    set(REMINDER, id, "dismissed_at", JsonPrimitive(dismissedAt))
}

/** The offset the account wants a new task with [due] to remind at. */
internal fun AccountPrefs.defaultReminder(due: Due?): Reminder? {
    if (due == null) return null
    val offset = (if (due.time != null) reminderTimed else reminderDated).toIntOrNull()?.takeIf { it in -MAX_OFFSET..MAX_OFFSET }
    return offset?.let { Reminder(kind = RELATIVE, offset = it) }
}

/** A reminder that was part of a typed line; null if the watch cannot tell what is meant. */
internal fun spokenReminder(json: JsonElement, zone: ZoneId): Reminder? {
    val o = json as? JsonObject ?: return null
    return when (o.text("kind")) {
        RELATIVE -> o.text("offset_minutes")?.toIntOrNull()?.takeIf { it in -MAX_OFFSET..MAX_OFFSET }?.let { Reminder(kind = RELATIVE, offset = it) }
        ABSOLUTE -> {
            val day = parseDate(o.text("date")) ?: return null
            val time = parseTime(o.text("time")) ?: return null
            Reminder(kind = ABSOLUTE, fireAt = day.atTime(time).atZone(zone).toInstant().toEpochMilli())
        }
        else -> null
    }
}

/** Those of a task, the next one first. */
internal fun Snapshot.remindersOf(taskId: String): List<Reminder> =
    reminders.filter { it.taskId == taskId }.sortedWith(compareBy(nullsLast<Long>()) { r: Reminder -> r.fireAt }.thenBy { it.createdAt })
