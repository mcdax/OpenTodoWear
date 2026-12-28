package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class TaskLogicTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 3, 11) // a Wednesday
    private val clock = Clock(today, today.atTime(10, 0), zone)

    @Test
    fun `dictated day preserves the existing time but an explicit time replaces it`() {
        val tomorrow = today.plusDays(1).toString()
        val previous = Due(today.toString(), "18:15")
        assertEquals(Due(tomorrow, "18:15"), keepTimeOnDateOnly(Due(tomorrow), previous, zone))
        assertEquals(Due(tomorrow, "08:00"), keepTimeOnDateOnly(Due(tomorrow, "08:00"), previous, zone))
        assertEquals(Due(SOMEDAY), keepTimeOnDateOnly(Due(SOMEDAY), previous, zone))
    }

    @Test
    fun `in thirty minutes crosses midnight even before account day start`() {
        val due = dueIn(30, today.atTime(23, 45).atZone(zone))
        assertEquals(Moment(today.plusDays(1), java.time.LocalTime.of(0, 15)), due.moment(zone))
    }

    @Test
    fun `in thirty minutes is thirty minutes later while the clock is changed`() {
        // On this day the hour from 2:00 comes twice.
        val first = LocalDate.of(2026, 10, 25).atTime(1, 45).atZone(zone)
        for (passed in 0L..150L step 15) {
            val now = first.plusMinutes(passed)
            val due = dueIn(30, now)
            val stored = LocalDate.parse(due.date).atTime(java.time.LocalTime.parse(due.time)).atZone(ZoneId.of(due.tz))
            assertEquals("$now", now.plusMinutes(30).toInstant(), stored.toInstant())
        }
        assertEquals(Due("2026-10-25", "03:15", "Europe/Berlin"), dueIn(30, first.plusHours(2)))
    }

    @Test
    fun `a picked time keeps the zone of an appointment`() {
        val day = LocalDate.of(2026, 1, 20)
        val ten = java.time.LocalTime.of(10, 0)
        assertEquals(Due("2026-01-20", "04:00", "America/New_York"), Due("2026-01-19", "09:00", "America/New_York").at(day, ten, zone))
        assertEquals("the day there", Due("2026-01-19", "19:00", "America/New_York"),
            Due("2026-01-19", "09:00", "America/New_York").at(day, java.time.LocalTime.of(1, 0), zone))
        assertEquals(Due("2026-01-20", "10:00"), Due("2026-01-19", "09:00").at(day, ten, zone))
        assertEquals(Due("2026-01-20", "10:00"), (null as Due?).at(day, ten, zone))
    }

    @Test
    fun `the tile calls late what Today lists as overdue`() {
        val yesterday = today.minusDays(1).toString()
        val cases = mapOf(
            Task("deadline", deadline = yesterday) to true,
            Task("deadline today", deadline = today.toString()) to false,
            Task("planned later", deadline = yesterday, due = Due(today.plusDays(2).toString(), "09:00")) to true,
            Task("planned today", deadline = yesterday, due = Due(today.toString())) to false,
            Task("yesterday", due = Due(yesterday)) to true,
            Task("this morning", due = Due(today.toString(), "09:00")) to true,
            Task("tonight", due = Due(today.toString(), "20:00")) to false,
            Task("nothing") to false,
        )
        for ((task, late) in cases) assertEquals(task.id, late, task.late(clock))
    }

    @Test
    fun `sending is tried again until nothing waits or only the user can help`() {
        val waiting = AppState(pending = 1)
        assertEquals("also right after a sync that worked: what can still be undone was not sent", true, waiting.canSendLater)
        assertEquals(true, waiting.copy(problem = Problem.OFFLINE).canSendLater)
        assertEquals(false, waiting.copy(pending = 0).canSendLater)
        assertEquals(false, waiting.copy(problem = Problem.SIGNED_OUT).canSendLater)
        assertEquals(false, waiting.copy(encryptionOff = true).canSendLater)
        assertEquals(false, waiting.copy(data = Snapshot(encrypted = true)).canSendLater)
    }

    @Test
    fun `sync status never claims current before first data or with pending writes`() {
        val fresh = AppState()
        val synced = fresh.copy(data = Snapshot(syncedAt = 1))
        assertEquals(SyncStatus.LOADING, syncStatus(fresh))
        assertEquals(SyncStatus.PENDING, syncStatus(synced.copy(pending = 1)))
        assertEquals(SyncStatus.CURRENT, syncStatus(synced))
    }

    @Test
    fun `parsed reminders are flagged in the preview and kept as text`() {
        val line = "Call Alex, remind me at noon"
        val parsed = Parsed("Call Alex", ParsedFields(reminders = listOf(kotlinx.serialization.json.JsonPrimitive("noon"))))
        val preview = draft(line, parsed, Task(""))
        assertTrue(preview.reminderAsText)
        assertEquals(line, preview.task.description)
        assertFalse(draft("Call Alex", Parsed("Call Alex"), Task("")).reminderAsText)
    }

    private fun task(id: String, day: Int? = null, time: String? = null, priority: Int = 4, position: Double = 0.0) =
        Task(id, title = id, due = day?.let { Due(today.plusDays(it.toLong()).toString(), time) }, priority = priority, position = position)

    /** Headings in brackets, sub-tasks indented by a dot per level. */
    private fun List<Row>.show() = joinToString(" ") { row ->
        when (row) {
            is Row.Header -> "[" + when (val t = row.title) { is Title.Day -> t.date.toString(); is Title.Text -> t.text; else -> t.toString() } + "]"
            is Row.Item -> ".".repeat(row.depth) + row.task.id
        }
    }

    @Test
    fun `today shows overdue tasks first, then today by time`() {
        val tasks = listOf(task("later", 0, "18:00"), task("any", 0), task("soon", 0, "09:00"), task("late", -2), task("tomorrow", 1), task("none"))
        assertEquals("[Overdue] late [Today] soon later any", todayRows(tasks, clock, "").show())
    }

    @Test
    fun `today has no heading when nothing is overdue`() {
        assertEquals("b a", todayRows(listOf(task("a", 0, priority = 2), task("b", 0, priority = 1)), clock, "").show())
    }

    @Test
    fun `today starts with the focus, whatever its dates, and shows nothing twice`() {
        val tasks = listOf(task("a", 0), task("late", -1), task("far", 9), task("late2", -1))
        val focus = listOf(tasks[2], tasks[1])
        assertEquals("[Focus] far late [Overdue] late2 [Today] a", todayRows(tasks, clock, "", focus).show())
        assertEquals("[Focus] far late", todayRows(focus, clock, "", focus).show())
        val state = Snapshot(tasks = tasks, focusDate = today.toString(), focus = "far,gone,late")
        assertEquals(1, progress(state, clock, Locale.US).overdue)
        assertEquals(4, progress(state, clock, Locale.US).leftToday)
        assertEquals("not yesterday's focus", 0, state.copy(focusDate = today.minusDays(1).toString()).focusOf(today).size)
    }

    @Test
    fun `important tasks have priority 1 or 2`() {
        val tasks = listOf(task("p3", 0, priority = 3), task("p2", 0, priority = 2), task("p1late", 5, priority = 1), task("p1none", priority = 1), task("p1", 1, priority = 1))
        assertEquals("p1 p1late p1none p2", importantRows(tasks, clock, "").show())
        assertEquals("", importantRows(listOf(task("a", priority = 1).copy(assigneeId = "you")), clock, "me").show())
    }

    @Test
    fun `today - deadline, start, evening, waiting and other people's tasks`() {
        val tasks = listOf(
            Task("deadline", deadline = today.toString()),
            Task("missed", deadline = today.minusDays(1).toString()),
            Task("started", start = today.minusDays(3).toString()),
            Task("startsLater", start = today.toString(), startTime = "12:00"),
            Task("someday", start = SOMEDAY),
            task("evening", 0).copy(evening = true),
            task("waiting", 0).copy(blockedBy = listOf("evening")),
            task("free", 0).copy(blockedBy = listOf("done long ago")),
            task("mine", 0).copy(assigneeId = "me"),
            task("yours", 0).copy(assigneeId = "you"),
        )
        val rows = todayRows(tasks, clock, "me").show()
        assertEquals("[Overdue] missed [Today] free mine deadline started [Evening] evening [Waiting] waiting", rows)
    }

    @Test
    fun `a task planned for today is not overdue because of its deadline`() {
        val t = task("a", 0).copy(deadline = today.minusDays(1).toString())
        assertEquals("a", todayRows(listOf(t), clock, "").show())
    }

    @Test
    fun `upcoming is grouped by day`() {
        val tasks = listOf(task("b", 2), task("a", 1, "09:00"), task("a2", 1), task("today", 0), Task("d", deadline = today.plusDays(1).toString()))
        assertEquals("[2026-03-12] a a2 d [2026-03-13] b", upcomingRows(tasks, clock, "").show())
    }

    @Test
    fun `inbox holds what has neither project nor date, with sub-tasks`() {
        val tasks = listOf(
            task("a", position = 2.0), task("b", position = 1.0), task("child").copy(parentId = "a", due = Due(today.toString())),
            task("dated", 0), task("project").copy(projectId = "p"), Task("deadline", deadline = "2026-04-01", position = 3.0),
        )
        assertEquals("b a .child deadline", inboxRows(tasks).show())
    }

    @Test
    fun `project shows its sections, sub-tasks stay with their parent`() {
        val sections = listOf(Section("s2", projectId = "p", name = "Two", position = 2.0), Section("s1", projectId = "p", name = "One", position = 1.0), Section("empty", projectId = "p", name = "Empty"))
        val p = { id: String, section: String?, parent: String? -> Task(id, projectId = "p", sectionId = section, parentId = parent) }
        val tasks = listOf(p("a", "s1", null), p("child", null, "a"), p("b", "s2", null), p("c", null, null), p("d", "gone", null), Task("other", projectId = "q"))
        assertEquals("c d [One] a .child [Two] b", projectRows(tasks, sections, "p").show())
    }

    @Test
    fun `tasks that are each other's parent are not lost`() {
        val rows = treeRows(listOf(Task("a", parentId = "b"), Task("b", parentId = "a")))
        assertEquals(setOf("a", "b"), rows.map { it.task.id }.toSet())
        assertEquals(listOf("b"), descendants(listOf(Task("a", parentId = "b"), Task("b", parentId = "a")), "a").map { it.id })
    }

    @Test
    fun `the day starts when the account says so`() {
        assertEquals(LocalDate.of(2026, 3, 10), logicalToday(LocalDateTime.of(2026, 3, 11, 3, 59), "04:00"))
        assertEquals(LocalDate.of(2026, 3, 11), logicalToday(LocalDateTime.of(2026, 3, 11, 4, 0), "04:00"))
        assertEquals(LocalDate.of(2026, 3, 11), logicalToday(LocalDateTime.of(2026, 3, 11, 0, 0), "nonsense"))
    }

    @Test
    fun `the week starts as the account or the language says`() {
        assertEquals(LocalDate.of(2026, 3, 9), startOfWeek(today, "mon", Locale.US))
        assertEquals(LocalDate.of(2026, 3, 8), startOfWeek(today, "system", Locale.US))
        assertEquals(LocalDate.of(2026, 3, 9), startOfWeek(today, "system", Locale.GERMANY))
        assertEquals(today, startOfWeek(today, "wed", Locale.GERMANY).plusDays(2))
    }

    @Test
    fun `a time with a zone is shown on the watch's clock`() {
        assertEquals(Moment(LocalDate.of(2026, 3, 12), java.time.LocalTime.of(2, 0)), Due("2026-03-11", "21:00", "America/New_York").moment(zone))
        assertEquals(Moment(today, java.time.LocalTime.of(21, 0)), Due("2026-03-11", "21:00").moment(zone))
        assertEquals(null, Due("nonsense").moment(zone))
    }

    @Test
    fun `another day keeps the time on the watch's clock`() {
        assertEquals(Due("2026-03-20", "09:00"), Due("2026-03-11", "09:00").on(LocalDate.of(2026, 3, 20), zone))
        // 20:00 in New York is 1:00 on the next day in Berlin.
        val newYork = Due("2026-01-10", "20:00", "America/New_York")
        val moved = newYork.on(LocalDate.of(2026, 1, 20), zone)
        assertEquals(Due("2026-01-19", "20:00", "America/New_York"), moved)
        assertEquals(LocalDate.of(2026, 1, 20), moved.moment(zone)?.date)
    }

    @Test
    fun `a date is coloured by whether it is late, today or later`() {
        val dates = listOf(Moment(today.minusDays(1), null), Moment(today, LocalTime.of(9, 0)), Moment(today, null), Moment(today.plusDays(1), null))
        assertEquals(listOf(LateColor, LateColor, TodayColor, null), dates.map { dateColor(it, clock) })
    }

    @Test
    fun `progress counts what is done and what is left`() {
        val at = { d: Long, h: Int -> today.plusDays(d).atTime(h, 0).atZone(zone).toInstant().toEpochMilli() }
        val s = Snapshot(
            tasks = listOf(task("late", -1), task("now", 0, "11:00"), task("tomorrow", 1)),
            done = listOf(Done("a", at(0, 8)), Done("b", at(0, 1)), Done("c", at(-1, 23)), Done("d", at(-3, 12))),
            prefs = AccountPrefs(dayStart = "02:00", weekStart = "mon"),
        )
        val p = progress(s, clock, Locale.US)
        assertEquals(listOf(1, 2, 1, 3), listOf(p.doneToday, p.leftToday, p.overdue, p.doneWeek))
        assertEquals("late", p.next?.id)
        assertEquals(listOf("late", "now"), p.upNext.map { it.id })
        assertEquals(3, p.totalToday)
    }

    @Test
    fun `favourites keep the user's order and drop what is gone`() {
        val s = Snapshot(
            projects = listOf(Project("p"), Project("old", archived = true)), labels = listOf(Label("l")),
            views = listOf(SavedView("v"), SavedView("pin", pinned = true), SavedView("dash", kind = DASHBOARD, pinned = true)),
            prefs = AccountPrefs(favourites = "view:v,project:old,label:l,project:gone,project:p,strange,view:dash"),
        )
        assertEquals(
            listOf(ListRef(ListKind.VIEW, "v"), ListRef(ListKind.LABEL, "l"), ListRef(ListKind.PROJECT, "p"), ListRef(ListKind.VIEW, "pin")),
            favourites(s),
        )
    }

    @Test
    fun `own changes lie over the server's answer`() {
        val base = Snapshot(tasks = listOf(task("a", 0), task("r", 0).copy(recurrence = "every day"), task("moved", 1).copy(recurrence = "every day")))
        val ops = listOf(
            Op.Create("1", "new-1", Task("x", title = "New")),
            Op.Patch("2", "a", setOf(Field.PRIORITY), Task("a", priority = 1, deadline = "2026-01-01")),
            Op.Complete("3", "r", today.toString(), at = 5),
            // The server has already moved this one on.
            Op.Complete("4", "moved", today.toString(), at = 5),
        )
        val s = overlay(base, ops)
        assertEquals(listOf("a", "moved", "new-1"), s.tasks.map { it.id })
        assertEquals(1, s.tasks.first().priority)
        assertEquals(null, s.tasks.first().deadline)
        assertEquals(listOf(5L), s.done.map { it.at })
    }

    @Test
    fun `a refused new task takes everything that builds on it along`() {
        val create = Op.Create("1", "new-1", Task("new-1"))
        val ops = listOf(
            create,
            Op.AddLine("2", "new-2", "sub", "", "", Task("new-2", parentId = "new-1")),
            Op.Skip("3", "new-1", "2026-03-11"),
            Op.Complete("4", "new-2", at = 1),
            Op.Complete("5", "other", at = 1),
        )
        assertEquals(listOf("5"), split(ops, create).second.map { it.opId })
        assertEquals(listOf("1", "2", "3", "4"), split(ops, ops.last()).second.map { it.opId })
    }

    @Test
    fun `the date that was ticked off follows changes made before the server read the task`() {
        val made = Task("t", due = Due("2026-03-11"), recurrence = "every day")
        val tick = Op.Complete("c", "t", at = 1)
        fun date(vararg ops: Op) = (withDates(ops.toList(), made).last() as Op.Complete).date
        assertEquals("2026-03-11", date(tick))
        assertEquals("2026-03-20", date(Op.Patch("p", "t", setOf(Field.DUE), Task("t", due = Due("2026-03-20"))), tick))
        assertEquals(null, date(Op.Patch("p", "t", setOf(Field.DUE, Field.RECURRENCE), Task("t")), tick))
        assertEquals("2026-03-11", date(Op.Patch("p", "t", setOf(Field.PRIORITY), Task("t")), tick))
        // Known already, or another task.
        assertEquals("2026-03-12", date(tick.copy(date = "2026-03-12")))
        assertEquals(null, date(tick.copy(taskId = "other")))
    }

    @Test
    fun `the next day starts one minute after the day start`() {
        val at = { h: Int, m: Int -> ZonedDateTime.of(2026, 3, 11, h, m, 0, 0, zone) }
        assertEquals(61, untilNewDay(at(23, 0), "00:00").toMinutes())
        assertEquals(121, untilNewDay(at(2, 0), "04:00").toMinutes())
        // The night the clocks go forward is an hour shorter.
        assertEquals(23 * 60 + 1L, untilNewDay(ZonedDateTime.of(2026, 3, 29, 0, 0, 0, 0, zone), "00:00").toMinutes())
    }

    @Test
    fun `descriptions lose their Markdown marks`() {
        assertEquals("Keep it short: three slides, one number.", plainText("Keep it short: **three slides**, one *number*."))
        assertEquals("Title\n• one\n☐ two\n☑ three", plainText("## Title\n- one\n* [ ] two\n- [x] three"))
        assertEquals("the docs and code", plainText("[the docs](https://example.com) and `code`"))
        assertEquals("2 * 3 * 4 snake_case_name", plainText("2 * 3 * 4 snake_case_name"))
    }

    @Test
    fun `lines keep the list's fields unless they name others`() {
        val defaults = Task("", projectId = "p", sectionId = "s", labels = listOf("l"), due = Due("2026-03-11"))
        val same = draft("Milk", Parsed("Milk"), defaults).task
        assertEquals(defaults.copy(title = "Milk"), same)
        val other = draft("x", Parsed("", ParsedFields(projectId = "q", priority = 1, labels = listOf(ParsedLabel("m"), ParsedLabel(null, "new")))), defaults)
        assertEquals("x", other.task.title)
        assertEquals("q", other.task.projectId)
        assertEquals(null, other.task.sectionId)
        assertEquals(listOf("l", "m"), other.task.labels)
        assertEquals(listOf("new"), other.newLabels)
        assertTrue(other.task.due != null)
        assertFalse(other.task.labels.contains("new"))
    }

    @Test
    fun `nothing the server read in a line gets lost`() {
        val fields = ParsedFields(
            due = Due("2026-03-12"), recurrence = "every week", deadline = "2026-03-15", evening = true, dayPart = "morning",
            estimateMinutes = 30, links = listOf("https://example.com"), spentMinutes = 5,
        )
        val task = draft("the whole line", Parsed("Call", fields), Task("")).task
        assertEquals(listOf("Call", "2026-03-12", "every week", "2026-03-15", true, "morning", 30),
            listOf(task.title, task.due?.date, task.recurrence, task.deadline, task.evening, task.dayPart, task.estimateMinutes))
        assertEquals("https://example.com\nthe whole line", task.description)
        // "someday" wins over the day of the list.
        val someday = draft("x", Parsed("X", ParsedFields(start = "someday")), Task("", due = Due("2026-03-11"))).task
        assertEquals(null to "someday", someday.due to someday.start)
    }

    @Test
    fun `dark project colours are lightened until they can be seen`() {
        for (hex in listOf("#000000", "#383838", "#22a06b", "#0000ff")) {
            val c = listColor(hex)!!
            val lum = { x: Float -> if (x <= 0.04045f) x / 12.92f else Math.pow((x + 0.055) / 1.055, 2.4).toFloat() }
            val light = 0.2126f * lum(c.red) + 0.7152f * lum(c.green) + 0.0722f * lum(c.blue)
            assertTrue(hex, (light + 0.05f) / (0.0168f + 0.05f) >= 2.9f)
        }
    }

    @Test
    fun `a deadline is late from the day after`() {
        val today = LocalDate.parse("2026-12-01")
        assertEquals(LateColor, deadlineColor(today.minusDays(1), today))
        assertEquals(TodayColor, deadlineColor(today, today))
        assertNull(deadlineColor(today.plusDays(1), today))
    }

    @Test
    fun `next week is not offered when it is tomorrow`() {
        assertEquals(LocalDate.parse("2026-12-07"), nextWeek(LocalDate.parse("2026-12-05")))
        assertNull("a Sunday", nextWeek(LocalDate.parse("2026-12-06")))
        assertEquals(LocalDate.parse("2026-12-14"), nextWeek(LocalDate.parse("2026-12-07")))
    }
}
