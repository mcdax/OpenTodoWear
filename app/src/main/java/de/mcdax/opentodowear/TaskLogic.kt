package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonPrimitive
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/*
 * Which task belongs in which list, computed on the watch so that every list also works offline. The rules are
 * those of OpenTodo's own apps (docs/today-and-upcoming.md there). Saved filters are the exception: the server
 * evaluates them, the watch only remembers the result; for encrypted accounts Filter.kt does it.
 */

internal const val SOMEDAY = "someday"
internal const val NO_PRIORITY = 4

internal fun parseDate(text: String?): LocalDate? = text?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
internal fun parseTime(text: String?): LocalTime? = text?.let { runCatching { LocalTime.parse(it) }.getOrNull() }

/** The day that counts as today: before the account's day start it is still the day before. */
internal fun logicalToday(now: LocalDateTime, dayStart: String): LocalDate {
    val start = parseTime(dayStart) ?: LocalTime.MIDNIGHT
    return if (now.toLocalTime() < start) now.toLocalDate().minusDays(1) else now.toLocalDate()
}

/** First instant of the logical day [today]. */
internal fun startOfDay(today: LocalDate, dayStart: String, zone: ZoneId): Long =
    today.atTime(parseTime(dayStart) ?: LocalTime.MIDNIGHT).atZone(zone).toInstant().toEpochMilli()

internal fun startOfWeek(today: LocalDate, weekStart: String, locale: Locale): LocalDate {
    val first = when (weekStart) {
        "mon" -> DayOfWeek.MONDAY
        "sun" -> DayOfWeek.SUNDAY
        "sat" -> DayOfWeek.SATURDAY
        else -> WeekFields.of(locale).firstDayOfWeek
    }
    return today.with(TemporalAdjusters.previousOrSame(first))
}

/** When a task is planned, on the watch's own clock. */
data class Moment(val date: LocalDate, val time: LocalTime?) : Comparable<Moment> {
    /** Tasks without a time come after those with one on the same day. */
    override fun compareTo(other: Moment): Int =
        compareValuesBy(this, other, { it.date }, { it.time ?: LocalTime.MAX })
}

/** A time with a zone ("9:00 in New York") is an instant; without one it means the same wall time everywhere. */
internal fun Due.moment(zone: ZoneId): Moment? {
    val day = parseDate(date) ?: return null
    val at = parseTime(time) ?: return Moment(day, null)
    val from = tz?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: return Moment(day, at)
    val here = ZonedDateTime.of(day, at, from).withZoneSameInstant(zone)
    return Moment(here.toLocalDate(), here.toLocalTime())
}

/** This date on another [day] of the watch's calendar; its time stays the same instant of the day in its own zone. */
internal fun Due.on(day: LocalDate, zone: ZoneId): Due = moment(zone)?.time?.let { at(day, it, zone) } ?: copy(date = day.toString())

/** [day] and [time] as read off the watch. An appointment fixed to a time zone stays in it, so it moves for nobody else. */
internal fun Due?.at(day: LocalDate, time: LocalTime, zone: ZoneId): Due {
    val tz = this?.takeIf { it.time != null }?.tz
    val from = tz?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: return Due(day.toString(), time.toString(), tz)
    val there = ZonedDateTime.of(day, time, zone).withZoneSameInstant(from)
    return Due(there.toLocalDate().toString(), there.toLocalTime().toString(), tz)
}

/**
 * A series whose dates are fixed by its rule. One "after completion" has no next date before it is done, so none of
 * its dates can be skipped.
 */
internal val Task.canSkip: Boolean
    get() = recurrence != null && due != null && !recurrence.contains("after completion", ignoreCase = true)

/** The moment lists are computed for. [now] decides about start times, [today] about everything else. */
data class Clock(val today: LocalDate, val now: LocalDateTime, val zone: ZoneId)

internal fun clockAt(millis: Long, zone: ZoneId, dayStart: String): Clock {
    val now = Instant.ofEpochMilli(millis).atZone(zone).toLocalDateTime()
    return Clock(logicalToday(now, dayStart), now, zone)
}

private fun Task.planned(clock: Clock): Moment? = due?.moment(clock.zone)

/** Deferred: starts on a later day, or later today. */
internal fun Task.deferred(clock: Clock): Boolean {
    val day = parseDate(start) ?: return false
    if (day > clock.today) return true
    val time = parseTime(startTime) ?: return false
    return day.atTime(time) > clock.now
}

private val listOrder = compareBy<Task>({ it.position }, { it.id })

/** One line of a list: a heading or a task. */
sealed interface Row {
    data class Header(val title: Title) : Row

    /** [depth]: how far it is indented below its parent; [parent]: name of a parent that is not in the list. */
    data class Item(val task: Task, val depth: Int = 0, val parent: String? = null) : Row
}

/** Headings; the UI turns them into words. */
sealed interface Title {
    data object Focus : Title
    data object Overdue : Title
    data object Today : Title
    data object Evening : Title
    data object Waiting : Title
    data class Day(val date: LocalDate) : Title
    data class Text(val text: String) : Title
}

internal val List<Row>.tasks: List<Task> get() = mapNotNull { (it as? Row.Item)?.task }

/** Parent first, then its sub-tasks, each level in the user's order; a task whose parent is missing is a root. */
internal fun treeRows(tasks: List<Task>): List<Row.Item> {
    val ids = tasks.mapTo(HashSet()) { it.id }
    val children = tasks.sortedWith(listOrder).groupBy { t -> t.parentId?.takeIf { it in ids && it != t.id } }
    val rows = ArrayList<Row.Item>(tasks.size)
    val seen = HashSet<String>()
    fun add(task: Task, depth: Int) {
        if (!seen.add(task.id)) return
        rows += Row.Item(task, depth)
        children[task.id]?.forEach { add(it, depth + 1) }
    }
    children[null]?.forEach { add(it, 0) }
    // Two tasks that are each other's parent have no root; better shown flat than lost.
    tasks.sortedWith(listOrder).forEach { add(it, 0) }
    return rows
}

/** Everything below [id], nearest first. */
internal fun descendants(tasks: List<Task>, id: String): List<Task> {
    val children = tasks.groupBy { it.parentId }
    val found = LinkedHashMap<String, Task>()
    var level = listOf(id)
    while (level.isNotEmpty()) {
        level = level.flatMap { children[it].orEmpty() }.filter { it.id != id && found.put(it.id, it) == null }.map { it.id }
    }
    return found.values.toList()
}

/** Rows of a list that shows tasks one by one: a sub-task names its parent instead of being indented. */
private fun flatRows(tasks: List<Task>, names: Map<String, String>): List<Row.Item> =
    tasks.map { Row.Item(it, parent = it.parentId?.let(names::get)) }

private fun MutableList<Row>.group(title: Title, items: List<Row.Item>) {
    if (items.isEmpty()) return
    add(Row.Header(title))
    addAll(items)
}

/**
 * Today: today's [focus] first, whatever its dates, then overdue tasks, then today's by time, then This Evening, then
 * those that wait for another task. [me]: tasks assigned to somebody else are left out, and so are the [habits], which have
 * a page of their own.
 */
internal fun todayRows(tasks: List<Task>, clock: Clock, me: String, focus: List<Task> = emptyList(), habits: Set<String> = emptySet()): List<Row> {
    val chosen = focus.mapTo(HashSet()) { it.id }
    val open = tasks.mapTo(HashSet()) { it.id }
    val names = tasks.associate { it.id to it.title }
    val today = clock.today
    val order = compareBy<Task, Moment?>(nullsLast()) { it.planned(clock) }.thenBy { it.priority }.then(listOrder)

    val early = ArrayList<Task>()
    val now = ArrayList<Task>()
    val evening = ArrayList<Task>()
    val waiting = ArrayList<Task>()
    for (t in tasks) {
        if (t.id in chosen || t.id in habits || t.assigneeId != null && me.isNotEmpty() && t.assigneeId != me) continue
        val planned = t.planned(clock)?.date
        val deadline = parseDate(t.deadline)
        val started = parseDate(t.start)?.let { it <= today && !t.deferred(clock) } == true
        val due = (planned != null && planned <= today) || (deadline != null && deadline <= today)
        if (!due && !(started && planned == null)) continue
        when {
            t.blockedBy.any { it in open } -> waiting += t
            // Planned for today wins over a deadline that has passed.
            planned != null && planned < today -> early += t
            deadline != null && deadline < today && planned != today -> early += t
            t.evening -> evening += t
            else -> now += t
        }
    }
    return buildList {
        group(Title.Focus, flatRows(focus, names))
        group(Title.Overdue, flatRows(early.sortedWith(order), names))
        val current = flatRows(now.sortedWith(order), names)
        // A heading only where there is something to tell apart.
        if (isEmpty()) addAll(current) else group(Title.Today, current)
        group(Title.Evening, flatRows(evening.sortedWith(order), names))
        group(Title.Waiting, flatRows(waiting.sortedWith(order), names))
    }
}

/** Everything with a date after today, by day; a task with only a deadline stands at the end of that day. */
internal fun upcomingRows(tasks: List<Task>, clock: Clock, me: String): List<Row> {
    val names = tasks.associate { it.id to it.title }
    val days = java.util.TreeMap<LocalDate, MutableList<Task>>()
    for (t in tasks) {
        if (t.start == SOMEDAY) continue
        if (t.assigneeId != null && me.isNotEmpty() && t.assigneeId != me) continue
        val day = t.planned(clock)?.date
            ?: parseDate(t.start)?.takeIf { it > clock.today }
            ?: parseDate(t.deadline)
            ?: continue
        if (day > clock.today) days.getOrPut(day) { ArrayList() } += t
    }
    val order = compareBy<Task, Moment?>(nullsLast()) { it.planned(clock) }.thenBy { it.priority }.then(listOrder)
    return buildList {
        for ((day, list) in days) group(Title.Day(day), flatRows(list.sortedWith(order), names))
    }
}

/** Not sorted yet: no project and no date. A deadline alone does not count as sorted; sub-tasks follow their parent. */
internal fun inboxRows(tasks: List<Task>): List<Row> {
    val roots = tasks.filter { it.projectId == null && it.parentId == null && it.due == null && it.start == null && it.sector == null }
    return treeRows(roots.flatMap { listOf(it) + descendants(tasks, it.id) }.distinctBy { it.id })
}

/** A project's tasks: first those without a section, then section by section. */
internal fun projectRows(tasks: List<Task>, sections: List<Section>, projectId: String): List<Row> {
    val rows = treeRows(tasks.filter { it.projectId == projectId })
    val known = sections.filter { it.projectId == projectId && it.archivedAt == null }.sortedBy { it.position }
    val ids = known.mapTo(HashSet()) { it.id }
    // A sub-task stays below its parent, whatever section it names itself.
    var section: String? = null
    val bySection = rows.groupBy { row ->
        if (row.depth == 0) section = row.task.sectionId?.takeIf { it in ids }
        section
    }
    return buildList {
        addAll(bySection[null].orEmpty())
        for (s in known) group(Title.Text(s.name), bySection[s.id].orEmpty())
    }
}

internal fun labelRows(tasks: List<Task>, labelId: String): List<Row> {
    val names = tasks.associate { it.id to it.title }
    return flatRows(tasks.filter { labelId in it.labels }.sortedWith(listOrder), names)
}

/** Priority 1 and 2, sooner ones first. */
internal fun importantRows(tasks: List<Task>, clock: Clock, me: String): List<Row> {
    val names = tasks.associate { it.id to it.title }
    val order = compareBy<Task> { it.priority }.thenBy(nullsLast()) { it.planned(clock) }.then(listOrder)
    return flatRows(tasks.filter { it.priority <= 2 && (it.assigneeId == null || me.isEmpty() || it.assigneeId == me) }.sortedWith(order), names)
}

/** The tasks of a saved filter in the server's order, as far as they are still open on the watch. */
internal fun viewRows(tasks: List<Task>, ids: List<String>): List<Row> {
    val byId = tasks.associateBy { it.id }
    val names = tasks.associate { it.id to it.title }
    return flatRows(ids.mapNotNull(byId::get), names)
}

/** "Next week" is its Monday; null on a Sunday, when that is tomorrow. */
internal fun nextWeek(today: LocalDate): LocalDate? =
    today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).takeIf { it != today.plusDays(1) }

/** Dated before today, or a time that has passed today. */
internal fun overdue(moment: Moment, clock: Clock): Boolean =
    moment.date < clock.today ||
        (moment.date == clock.now.toLocalDate() && moment.time != null && moment.time < clock.now.toLocalTime())

/** Too late in the sense of "Today", where a plan for today counts more than a deadline that has passed. */
internal fun Task.late(clock: Clock): Boolean {
    // A habit that was missed simply goes on.
    if (habit) return false
    val planned = planned(clock)
    if (planned != null && overdue(planned, clock)) return true
    val deadline = parseDate(deadline) ?: return false
    return deadline < clock.today && planned?.date != clock.today
}

/** Projects in tree order with their depth, archived ones and everything below them left out. */
internal fun projectTree(projects: List<Project>): List<Pair<Project, Int>> {
    val archived = projects.filter { it.archived }.mapTo(HashSet()) { it.id }
    val live = projects.filterNot { it.archived }
    val ids = live.mapTo(HashSet()) { it.id }
    val children = live.sortedWith(compareBy({ it.position }, { it.id }))
        .groupBy { p -> p.parentId?.takeIf { it in ids || it in archived } }
    val out = ArrayList<Pair<Project, Int>>()
    val seen = HashSet<String>()
    fun add(p: Project, depth: Int) {
        if (!seen.add(p.id)) return
        out += p to depth
        children[p.id]?.forEach { add(it, depth + 1) }
    }
    children[null]?.forEach { add(it, 0) }
    return out
}

/** What a menu entry or a list stands for. */
@kotlinx.serialization.Serializable
data class ListRef(val kind: ListKind, val id: String = "")

@kotlinx.serialization.Serializable
enum class ListKind { TODAY, INBOX, UPCOMING, PROJECT, LABEL, VIEW, IMPORTANT }

/** The favourites in the user's order, then filters pinned in the sidebar; entries that no longer exist are dropped. */
internal fun favourites(s: Snapshot): List<ListRef> {
    val chosen = s.prefs.favourites.split(',').mapNotNull { entry ->
        val id = entry.substringAfter(':', "").trim()
        when (entry.substringBefore(':').trim()) {
            "project" -> ListRef(ListKind.PROJECT, id).takeIf { s.projects.any { it.id == id && !it.archived } }
            "label" -> ListRef(ListKind.LABEL, id).takeIf { s.labels.any { it.id == id } }
            "view" -> ListRef(ListKind.VIEW, id).takeIf { s.views.any { it.id == id && it.kind != DASHBOARD } }
            else -> null
        }
    }
    val pinned = s.views.filter { it.pinned && it.kind != DASHBOARD }.sortedBy { it.position }.map { ListRef(ListKind.VIEW, it.id) }
    return (chosen + pinned).distinct()
}

internal const val DASHBOARD = "dashboard"

/** Tasks on a tile. */
internal const val TILE_TASKS = 2

/** What the tiles and complications show. */
data class Progress(
    val doneToday: Int,
    val leftToday: Int,
    val overdue: Int,
    val doneWeek: Int,
    /** The first of those left today, as many as a tile can show. */
    val upNext: List<Task>,
) {
    val next get() = upNext.firstOrNull()
    val totalToday get() = doneToday + leftToday
}

internal fun progress(s: Snapshot, clock: Clock, locale: Locale): Progress {
    val rows = todayRows(s.tasks, clock, s.userId, s.focusOf(clock.today), s.habitIds)
    val left = rows.tasks
    val early = rows.dropWhile { it != Row.Header(Title.Overdue) }.drop(1).takeWhile { it is Row.Item }.size
    val day = startOfDay(clock.today, s.prefs.dayStart, clock.zone)
    val week = startOfDay(startOfWeek(clock.today, s.prefs.weekStart, locale), s.prefs.dayStart, clock.zone)
    val habits = s.habitIds
    return Progress(
        // Of today's tasks; the habits are counted by themselves.
        doneToday = s.done.count { it.at >= day && it.series !in habits },
        leftToday = left.size,
        overdue = early,
        doneWeek = s.done.count { it.at >= week },
        upNext = left.take(TILE_TASKS),
    )
}

/** Lays what was done on the watch over the server's last answer, so a load does not bring back a ticked-off task. */
internal fun overlay(base: Snapshot, ops: List<Op>, zone: ZoneId = ZoneId.systemDefault()): Snapshot {
    if (ops.isEmpty()) return base
    var log = base
    var tasks = base.tasks
    val done = base.done.toMutableList()
    var habits = base.habits
    for (op in ops) when (op) {
        is Op.Create -> if (tasks.none { it.id == op.tempId }) tasks = tasks + op.task.copy(id = op.tempId)
        is Op.AddLine -> if (tasks.none { it.id == op.tempId }) tasks = tasks + op.task.copy(id = op.tempId, title = op.line)
        is Op.Patch -> {
            tasks = tasks.map { if (it.id == op.taskId) it.with(op.fields, op.task) else it }
            // As the server does it.
            val task = tasks.firstOrNull { it.id == op.taskId }
            if (task != null) log = log.copy(reminders = log.reminders.follow(task, op.fields, zone))
        }
        is Op.Complete -> {
            val task = tasks.firstOrNull { it.id == op.taskId } ?: continue
            // The server may already have moved a repeating task on; then this date is done.
            if (op.date != null && task.due?.date != op.date) continue
            tasks = tasks.filterNot { it.id == op.taskId }
            done += Done(op.opId, op.at)
        }
        // Its next date is only known once the server has answered.
        is Op.Skip -> tasks = tasks.filterNot { it.id == op.taskId && it.due?.date == op.date }
        is Op.Log -> {
            val habit = habits.firstOrNull { it.id == op.taskId }?.takeIf { op.date >= it.day } ?: continue
            val new = habit.logged(op)
            habits = habits.map { if (it.id == op.taskId) new else it }
            val from = parseDate(op.date)?.let { startOfDay(it, base.prefs.dayStart, zone) } ?: Long.MAX_VALUE
            done.removeAll { it.series == op.taskId && (it.day == op.date || it.at >= from) }
            if (new.avoid) continue
            if (new.isKept) done += Done(op.opId, op.at, series = op.taskId, day = op.date, state = new.state)
            tasks = if (new.state.isNotEmpty()) tasks.filterNot { it.id == op.taskId && it.due != null && it.due.date <= op.date }
            else tasks.map { if (it.id == op.taskId && it.due != null && it.due.date > op.date) it.copy(due = it.due.copy(date = op.date)) else it }
        }
        is Op.Delete -> tasks = tasks.filterNot { it.id == op.taskId }
        is Op.Write -> log = op.changes.fold(log, Snapshot::with)
    }
    return log.copy(tasks = tasks, done = done, habits = habits)
}

internal fun Task.with(fields: Set<Field>, from: Task): Task {
    var t = this
    if (Field.DUE in fields) t = t.copy(due = from.due)
    if (Field.RECURRENCE in fields) t = t.copy(recurrence = from.recurrence)
    if (Field.DEADLINE in fields) t = t.copy(deadline = from.deadline)
    if (Field.PRIORITY in fields) t = t.copy(priority = from.priority)
    if (Field.TITLE in fields) t = t.copy(title = from.title)
    // With the version it was written for: that of the text on the server is another one if that has changed since.
    if (Field.DESCRIPTION in fields) t = t.copy(description = from.description, bodyVersion = from.bodyVersion)
    if (Field.LABELS in fields) t = t.copy(labels = from.labels)
    if (Field.PROJECT in fields) t = t.copy(projectId = from.projectId, sectionId = from.sectionId, parentId = from.parentId)
    return t
}

/**
 * [mine] and [theirs] both come from [before]: puts together what was changed in either, line by line. Where both have
 * changed the same place, theirs comes first and then mine, so that nothing that somebody wrote gets lost.
 */
internal fun mergeText(before: String, mine: String, theirs: String): String {
    if (theirs == before || theirs == mine) return mine
    if (mine == before) return theirs
    val (old, own, other) = listOf(before, mine, theirs).map { if (it.isEmpty()) emptyList() else it.lines() }
    val inOwn = sameLines(old, own)
    val inOther = sameLines(old, other)
    val merged = ArrayList<String>()
    var (i, j, k) = listOf(0, 0, 0)
    // From one line that is still in both to the next; the end counts as one.
    for (next in old.indices.filter { inOwn[it] >= 0 && inOther[it] >= 0 } + old.size) {
        val was = old.subList(i, next)
        val a = own.subList(j, inOwn.getOrElse(next) { own.size })
        val b = other.subList(k, inOther.getOrElse(next) { other.size })
        merged += when {
            a == was || a == b -> b
            b == was -> a
            // Line by line where the lines were only changed.
            was.size == a.size && was.size == b.size -> was.indices.flatMap { n ->
                when {
                    a[n] == was[n] || a[n] == b[n] -> listOf(b[n])
                    b[n] == was[n] -> listOf(a[n])
                    else -> listOf(b[n], a[n])
                }
            }
            was.isEmpty() -> together(b, a)
            // Only added to on one side: that goes next to what became of the lines on the other.
            b.take(was.size) == was -> a + b.drop(was.size)
            a.take(was.size) == was -> b + a.drop(was.size)
            b.takeLast(was.size) == was -> b.dropLast(was.size) + a
            a.takeLast(was.size) == was -> a.dropLast(was.size) + b
            else -> together(b, a)
        }
        if (next == old.size) break
        merged += old[next]
        i = next + 1
        j = inOwn[next] + 1
        k = inOther[next] + 1
    }
    return merged.joinToString("\n")
}

/** One after the other, but what both start with only once. */
private fun together(first: List<String>, second: List<String>): List<String> =
    first + second.drop(first.zip(second).takeWhile { (x, y) -> x == y }.size)

/** A comparison of more lines than this times this would take the watch too long and too much memory. */
private const val MAX_COMPARED = 1_000L * 1_000

/**
 * Where each line of [old] is in [new], -1 if it is gone: as many as possible, in the same order. If too much in the
 * middle is different to compare it all, lines that are there only once divide it into smaller parts.
 */
private fun sameLines(old: List<String>, new: List<String>): IntArray {
    val start = old.zip(new).takeWhile { (x, y) -> x == y }.size
    val rest = minOf(old.size, new.size) - start
    val end = old.takeLast(rest).asReversed().zip(new.takeLast(rest).asReversed()).takeWhile { (x, y) -> x == y }.size
    val middle = old.subList(start, old.size - end)
    val other = new.subList(start, new.size - end)
    val found = if (middle.size.toLong() * other.size > MAX_COMPARED) divide(middle, other) else compare(middle, other)
    return IntArray(old.size) {
        when {
            it < start -> it
            it >= old.size - end -> it - old.size + new.size
            else -> found[it - start].let { at -> if (at < 0) at else at + start }
        }
    }
}

/** [sameLines] of the parts between the lines that both have exactly once; without any, everything counts as gone. */
private fun divide(old: List<String>, new: List<String>): IntArray {
    fun List<String>.single() = withIndex().groupBy({ it.value }, { it.index }).filterValues { it.size == 1 }.mapValues { it.value.single() }
    val there = new.single()
    val anchors = ascending(old.single().mapNotNull { (line, i) -> there[line]?.let { i to it } }.sortedBy { it.first })
    val found = IntArray(old.size) { -1 }
    if (anchors.isEmpty()) return found
    var i = 0
    var j = 0
    for ((atOld, atNew) in anchors + (old.size to new.size)) {
        sameLines(old.subList(i, atOld), new.subList(j, atNew)).forEachIndexed { n, at -> if (at >= 0) found[i + n] = j + at }
        if (atOld < old.size) found[atOld] = atNew
        i = atOld + 1
        j = atNew + 1
    }
    return found
}

/** As many of [pairs], sorted by the first number, as possible, so that the second one rises too. */
private fun ascending(pairs: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
    // Where the best row of each length ends, and what comes before each pair in its row.
    val ends = ArrayList<Int>()
    val before = IntArray(pairs.size) { -1 }
    for ((n, pair) in pairs.withIndex()) {
        val at = ends.binarySearch { pairs[it].second.compareTo(pair.second) }.inv()
        if (at > 0) before[n] = ends[at - 1]
        if (at == ends.size) ends += n else ends[at] = n
    }
    return generateSequence(ends.lastOrNull()) { before[it].takeIf { b -> b >= 0 } }.map(pairs::get).toList().asReversed()
}

private fun compare(old: List<String>, new: List<String>): IntArray {
    val common = Array(old.size + 1) { IntArray(new.size + 1) }
    for (i in old.indices.reversed()) for (j in new.indices.reversed()) {
        common[i][j] = if (old[i] == new[j]) common[i + 1][j + 1] + 1 else maxOf(common[i + 1][j], common[i][j + 1])
    }
    val found = IntArray(old.size) { -1 }
    var i = 0
    var j = 0
    while (i < old.size && j < new.size) when {
        old[i] == new[j] -> found[i++] = j++
        common[i + 1][j] >= common[i][j + 1] -> i++
        else -> j++
    }
    return found
}

/** After the server has given a new task its id: later changes on the watch must name that id. */
internal fun replaceId(ops: List<Op>, temp: String, real: String): List<Op> = ops.map { op ->
    fun Task.fixed() = if (parentId == temp) copy(parentId = real) else this
    when (op) {
        is Op.Create -> op.copy(task = op.task.fixed())
        is Op.AddLine -> op.copy(task = op.task.fixed())
        is Op.Patch -> op.copy(taskId = if (op.taskId == temp) real else op.taskId, task = op.task.fixed())
        is Op.Complete -> if (op.taskId == temp) op.copy(taskId = real) else op
        is Op.Skip -> if (op.taskId == temp) op.copy(taskId = real) else op
        is Op.Log -> if (op.taskId == temp) op.copy(taskId = real) else op
        is Op.Delete -> if (op.taskId == temp) op.copy(taskId = real) else op
        // Inside a text as well, such as the list of today's focus; a provisional id is like no other text.
        is Op.Write -> op.copy(changes = op.changes.map { c -> if (c.names(temp)) c.copy(value = JsonPrimitive(c.text.replace(temp, real))) else c })
    }
}

private val SyncOp.text get() = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
private fun SyncOp.names(id: String) = id in text

/**
 * Splits the queue at [refused]: what goes with it because it builds on it (changes to a task it would have created,
 * and its sub-tasks), and what stays.
 */
internal fun split(ops: List<Op>, refused: Op): Pair<List<Op>, List<Op>> {
    val gone = HashSet<String>()
    // The queue is in the order things were done, so what builds on a change always comes after it.
    return ops.partition { op ->
        val drop = op.opId == refused.opId || when (op) {
            is Op.Create -> op.task.parentId in gone
            is Op.AddLine -> op.task.parentId in gone
            is Op.Patch -> op.taskId in gone
            is Op.Complete -> op.taskId in gone
            is Op.Skip -> op.taskId in gone
            is Op.Log -> op.taskId in gone
            is Op.Delete -> op.taskId in gone
            is Op.Write -> gone.any { id -> op.changes.any { it.names(id) || it.entityId == id } }
        }
        if (drop && op is Op.Create) gone += op.tempId
        if (drop && op is Op.AddLine) gone += op.tempId
        // A comment or reminder that would have been created; what changes it later only names its own id.
        if (drop && op is Op.Write) op.changes.filter { it.field == "task_id" }.mapTo(gone) { it.entityId }
        drop
    }
}

/**
 * Fills in which date of [made] was ticked off, for changes made before the server had read the task and its
 * repetition was known. Dates set in between count.
 */
internal fun withDates(ops: List<Op>, made: Task): List<Op> {
    var due = made.due
    var rule = made.recurrence
    return ops.map { op ->
        if (op is Op.Patch && op.taskId == made.id) {
            if (Field.DUE in op.fields) due = op.task.due
            if (Field.RECURRENCE in op.fields) rule = op.task.recurrence
        }
        if (op is Op.Complete && op.taskId == made.id && op.date == null && rule != null) op.copy(date = due?.date) else op
    }
}

/** A description without the marks of Markdown; on the watch they are only noise. */
internal fun plainText(markdown: String): String = markdown.trim().lines().joinToString("\n") { line ->
    line.replace(Regex("^\\s{0,3}#{1,6}\\s+"), "")
        .replace(Regex("^(\\s*)[-*+] \\[ ] "), "$1☐ ")
        .replace(Regex("^(\\s*)[-*+] \\[[xX]] "), "$1☑ ")
        .replace(Regex("^(\\s*)[-*+] "), "$1• ")
        .replace(Regex("!?\\[([^\\]]*)]\\([^)]*\\)"), "$1")
        .replace(Regex("(\\*\\*|__|~~|`)(?=\\S)(.+?)(?<=\\S)\\1"), "$2")
        .replace(Regex("(?<![*\\w])\\*(?=\\S)([^*]+?)(?<=\\S)\\*(?![*\\w])"), "$1")
}


/** A dictated date without a time moves an existing appointment without changing its local time. */
internal fun keepTimeOnDateOnly(parsed: Due, previous: Due?, zone: ZoneId): Due =
    if (parsed.time != null || previous == null) parsed
    else parseDate(parsed.date)?.let { previous.on(it, zone) } ?: parsed


/** Add elapsed time, not wall-clock time, so moving across midnight or a clock change still works. */
internal fun dueIn(minutes: Int, now: ZonedDateTime): Due {
    val local = now.plusMinutes(minutes.toLong())
    // In the second of two equal hours the local time alone would mean the first.
    val at = if (local == local.withEarlierOffsetAtOverlap()) local else local.withZoneSameInstant(ZoneId.of("UTC"))
    return Due(at.toLocalDate().toString(), at.toLocalTime().withSecond(0).withNano(0).toString(), at.zone.id)
}
