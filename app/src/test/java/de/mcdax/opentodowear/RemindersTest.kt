package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class RemindersTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(day: String, time: String = "09:00") = LocalDateTime.parse("${day}T$time").atZone(zone).toInstant().toEpochMilli()
    private val task = Task("t", title = "Bins", due = Due("2026-12-01", "09:00"))
    private val reminder = Reminder("r", "t", RELATIVE, 0, at("2026-12-01"))
    private fun snapshot(task: Task = this.task, vararg reminders: Reminder = arrayOf(reminder)) = Snapshot(tasks = listOf(task), reminders = reminders.toList())
    private fun Snapshot.due(now: Long) = rings(now, zone).due.map { it.at }
    private fun Snapshot.next(now: Long) = rings(now, zone).next

    @Test
    fun `is due at the time of the task, before it, or in the morning`() {
        assertEquals(at("2026-12-01"), Reminder(offset = 0).dueAt(task, zone))
        assertEquals(at("2026-12-01", "08:30"), Reminder(offset = -30).dueAt(task, zone))
        assertEquals(at("2026-12-01"), Reminder(offset = 0).dueAt(task.copy(due = Due("2026-12-01")), zone))
        assertEquals(at("2026-12-02"), Reminder(kind = DEADLINE, offset = -1440).dueAt(task.copy(deadline = "2026-12-03"), zone))
        assertNull(Reminder(kind = DEADLINE, offset = 0).dueAt(task, zone))
        assertEquals(5L, Reminder(kind = ABSOLUTE, fireAt = 5).dueAt(task, zone))
    }

    @Test
    fun `a time that a clock change skips or repeats is the server's`() {
        fun utc(text: String) = java.time.Instant.parse(text).toEpochMilli()
        fun due(due: Due) = Reminder(offset = 0).dueAt(Task("t", due = due), zone)
        assertEquals("skipped: when the clock changes", utc("2026-03-29T01:00:00Z"), due(Due("2026-03-29", "02:30")))
        assertEquals("twice: the first", utc("2026-10-25T00:30:00Z"), due(Due("2026-10-25", "02:30")))
        assertEquals("in the zone of the task", utc("2026-03-08T07:00:00Z"), due(Due("2026-03-08", "02:30", "America/New_York")))
    }

    @Test
    fun `a reminder beyond a clock change is put right, others are left alone`() {
        val now = at("2026-03-11")
        val beyond = Task("t", due = Due("2026-04-01", "12:00"), deadline = "2026-04-02")
        // Reckoned by the server with the offset of today, an hour late.
        val late = at("2026-04-01", "13:00")
        val timed = Reminder("r", "t", RELATIVE, 0, late)
        fun off(vararg r: Reminder, task: Task = beyond) = snapshot(task, *r).offByClockChange(now, zone)
        assertEquals(listOf("r" to at("2026-04-01", "12:00")), off(timed))
        assertEquals(listOf("d" to at("2026-04-02")), off(Reminder("d", "t", DEADLINE, 0, at("2026-04-02", "10:00"))))
        // The clock has changed by now, but the server has not reckoned again.
        assertEquals(listOf("r" to at("2026-04-01", "12:00")), snapshot(beyond, timed).offByClockChange(at("2026-03-30"), zone))
        // Reckoned in summer for a day in winter: it came an hour early.
        val winter = Task("t", due = Due("2026-10-26", "12:00"))
        val early = Reminder("r", "t", RELATIVE, 0, at("2026-10-26", "11:00"))
        val soon = at("2026-10-26", "11:15")
        assertEquals(listOf("r" to at("2026-10-26", "12:00")), snapshot(winter, early).offByClockChange(soon, zone))
        assertEquals("answered", emptyList<Any>(), snapshot(winter, early.copy(dismissedAt = soon)).offByClockChange(soon, zone))
        assertEquals("put off by an hour", emptyList<Any>(), snapshot(beyond, timed).offByClockChange(at("2026-04-01", "12:00"), zone))
        assertEquals("right already", emptyList<Any>(), off(timed.copy(fireAt = at("2026-04-01", "12:00"))))
        assertEquals("put off by the user", emptyList<Any>(), off(timed.copy(fireAt = at("2026-04-01", "12:10"))))
        assertEquals("a time of its own", emptyList<Any>(), off(timed.copy(kind = ABSOLUTE)))
        assertEquals("a zone of its own", emptyList<Any>(), off(timed, task = beyond.copy(due = Due("2026-04-01", "13:00", "Europe/Berlin"))))
    }

    @Test
    fun `reminds once, until somebody has reacted`() {
        val data = snapshot()
        assertEquals(emptyList<Long>(), data.due(at("2026-12-01", "08:59")))
        assertEquals(at("2026-12-01"), data.next(at("2026-12-01", "08:59")))
        assertEquals(listOf(at("2026-12-01")), data.due(at("2026-12-01")))
        assertNull(data.next(at("2026-12-01")))
        assertEquals(emptyList<Long>(), snapshot(task, reminder.copy(dismissedAt = at("2026-12-01"))).due(at("2026-12-01", "10:00")))
    }

    @Test
    fun `leaves out what was over when the watch or the reminder came`() {
        assertEquals(emptyList<Long>(), snapshot().copy(remindersSince = at("2026-12-01")).due(at("2026-12-01", "10:00")))
        assertEquals(emptyList<Long>(), snapshot(task, reminder.copy(createdAt = at("2026-12-01", "09:01"))).due(at("2026-12-01", "10:00")))
    }

    @Test
    fun `a repeating task that is left open reminds on every date`() {
        val daily = snapshot(task.copy(recurrence = "every day"))
        assertEquals(listOf(at("2026-12-03")), daily.due(at("2026-12-03", "10:00")))
        assertEquals(listOf(at("2026-12-02")), daily.due(at("2026-12-03", "08:00")))
        assertEquals(at("2026-12-02"), daily.next(at("2026-12-02", "08:00")))
        assertEquals(at("2026-12-03"), daily.next(at("2026-12-02", "10:00")))
        assertEquals(at("2026-12-08"), snapshot(task.copy(recurrence = "every week")).next(at("2026-12-02", "10:00")))
        val ending = snapshot(task.copy(recurrence = "every day until 2026-12-02"))
        assertEquals(at("2026-12-02"), ending.next(at("2026-12-02", "08:00")))
        assertNull(ending.next(at("2026-12-02", "10:00")))
        // Dismissed for one date only.
        val dismissed = snapshot(task.copy(recurrence = "every day"), reminder.copy(dismissedAt = at("2026-12-02", "09:05")))
        assertEquals(emptyList<Long>(), dismissed.due(at("2026-12-02", "10:00")))
        assertEquals(listOf(at("2026-12-03")), dismissed.due(at("2026-12-03", "10:00")))
    }

    @Test
    fun `a nagging reminder comes again and again`() {
        val data = snapshot(task, reminder.copy(repeat = 60))
        assertEquals(listOf(at("2026-12-01", "11:00")), data.due(at("2026-12-01", "11:20")))
        assertEquals(at("2026-12-01", "12:00"), data.next(at("2026-12-01", "11:20")))
    }

    @Test
    fun `is silent for what is done, put away or on the phone`() {
        val now = at("2026-12-01", "10:00")
        assertEquals(emptyList<Long>(), snapshot().copy(tasks = emptyList()).due(now))
        assertEquals("parent done", emptyList<Long>(), snapshot(task.copy(parentId = "gone")).due(now))
        assertEquals("finished habit", emptyList<Long>(), snapshot(task.copy(habitGraduatedAt = JsonPrimitive(1))).due(now))
        assertEquals("place", emptyList<Long>(), snapshot(task, reminder.copy(kind = "arrive")).due(now))
        val archived = snapshot(task.copy(projectId = "p")).copy(projects = listOf(Project("p", parentId = "q"), Project("q", archived = true)))
        assertEquals("archived", emptyList<Long>(), archived.due(now))
    }

    @Test
    fun `waits for the end of an absence`() {
        val away = snapshot().copy(prefs = AccountPrefs(away = "2026-11-28..2026-12-02 quiet"))
        assertEquals(emptyList<Long>(), away.due(at("2026-12-01", "10:00")))
        assertEquals(at("2026-12-03", "00:00"), away.next(at("2026-12-01", "10:00")))
        assertEquals(listOf(at("2026-12-01")), away.due(at("2026-12-03", "00:00")))
        assertEquals("not quiet", 1, snapshot().copy(prefs = AccountPrefs(away = "2026-11-28..2026-12-02")).due(at("2026-12-01", "10:00")).size)
    }

    @Test
    fun `goes with the date of its task`() {
        val list = listOf(reminder.copy(dismissedAt = 1), Reminder("d", "t", DEADLINE, 0, 7), Reminder("a", "t", ABSOLUTE, fireAt = 8), reminder.copy(id = "x", taskId = "other"))
        val moved = list.follow(task.copy(due = Due("2026-12-05", "12:00")), setOf(Field.DUE), zone)
        assertEquals(listOf(at("2026-12-05", "12:00"), 7L, 8L, at("2026-12-01")), moved.map { it.fireAt })
        assertNull(moved.first().dismissedAt)
        assertNull("no date, nothing to remind of", list.follow(task.copy(due = null), setOf(Field.DUE), zone).first().fireAt)
    }

    @Test
    fun `a date changed by somebody else moves the own reminder`() {
        val old = snapshot(task.copy(projectId = "p")).copy(shared = setOf("p"))
        val new = old.copy(tasks = listOf(task.copy(projectId = "p", due = Due("2026-12-02", "09:00"))))
        assertEquals(listOf("r" to at("2026-12-02")), movedByOthers(old, new, zone))
        assertEquals("already moved by another device", emptyList<Any>(), movedByOthers(old, new.copy(reminders = listOf(reminder.copy(fireAt = 3))), zone))
        assertEquals("the server does it", emptyList<Any>(), movedByOthers(old.copy(shared = emptySet()), new.copy(shared = emptySet()), zone))
    }

    @Test
    fun `the account's own reminder for new tasks`() {
        val prefs = AccountPrefs(reminderTimed = "-15", reminderDated = "")
        assertEquals(-15, prefs.defaultReminder(Due("2026-12-01", "09:00"))?.offset)
        assertNull(prefs.defaultReminder(Due("2026-12-01")))
        assertNull(prefs.defaultReminder(null))
    }

    @Test
    fun `reads a reminder that was said`() {
        val relative = buildJsonObject { put("kind", "relative"); put("offset_minutes", -10) }
        assertEquals(Reminder(offset = -10), spokenReminder(relative, zone))
        val absolute = buildJsonObject { put("kind", "absolute"); put("date", "2026-12-01"); put("time", "18:00") }
        assertEquals(Reminder(kind = ABSOLUTE, fireAt = at("2026-12-01", "18:00")), spokenReminder(absolute, zone))
        assertNull(spokenReminder(buildJsonObject { put("kind", "arrive") }, zone))
        assertNull(spokenReminder(JsonPrimitive("noon"), zone))
    }

    @Test
    fun `a line with a reminder that can be set says nothing about it in the description`() {
        val said = buildJsonObject { put("kind", "relative"); put("offset_minutes", -10) }
        val parsed = Parsed("Call", ParsedFields(due = Due("2026-12-01", "09:00"), reminders = listOf(said)))
        val draft = draft("Call tomorrow 9:00 !10m", parsed, Task(""), zone)
        assertEquals(listOf(Reminder(offset = -10)), draft.reminders)
        assertEquals("" to false, draft.task.description to draft.reminderAsText)
        // Ten minutes before what?
        val dateless = draft("Call !10m", parsed.copy(fields = parsed.fields.copy(due = null)), Task(""), zone)
        assertEquals("Call !10m" to true, dateless.task.description to dateless.reminderAsText)
        assertTrue(dateless.reminders.isEmpty())
    }

    @Test
    fun `offers what is still to come and not set yet`() {
        val clock = Clock(LocalDate.parse("2026-12-01"), LocalDateTime.parse("2026-12-01T08:20"), zone)
        val now = at("2026-12-01", "08:20")
        fun offered(task: Task, current: Reminder? = null, others: List<Reminder> = emptyList()) =
            reminderChoices(task, current, others, now, clock).map { "${it.kind} ${it.offset}" }
        assertEquals(listOf("relative 0", "relative -10", "relative -30"), offered(task))
        assertEquals("set already", listOf("relative -10", "relative -30"), offered(task, others = listOf(reminder)))
        assertEquals("the one to change stays", listOf("relative -45", "relative 0", "relative -10", "relative -30"), offered(task, reminder.copy(offset = -45)))
        assertEquals("over, but still the one", listOf("relative -60", "relative 0", "relative -10", "relative -30"), offered(task, reminder.copy(offset = -60)))
        assertEquals("a fixed time is chosen elsewhere", 3, offered(task, Reminder(kind = ABSOLUTE, fireAt = 5)).size)
        assertEquals(listOf("deadline 0", "deadline -1440"), offered(Task("t", deadline = "2026-12-03")))
        assertEquals(emptyList<String>(), offered(Task("t")))
        assertEquals("on the next date", 5, offered(task.copy(due = Due("2026-11-30", "09:00"), recurrence = "every day")).size)
    }

    @Test
    fun `tasks stay on their side of a shared project`() {
        val data = Snapshot(projects = listOf(Project("own"), Project("team")), shared = setOf("team"))
        assertEquals(listOf("own"), data.projectsFor(Task("t")).map { it.id })
        assertEquals(emptyList<Project>(), data.projectsFor(Task("t", projectId = "team")))
    }
}
