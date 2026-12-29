package de.mcdax.opentodowear

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class HabitsTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val start = LocalDate.of(2026, 3, 11).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private val clock = clockAt(start, zone, "")
    private val yesterday = "2026-03-10"
    private val today = "2026-03-11"
    private val tomorrow = "2026-03-12"

    private fun series(id: String, due: String = today, title: String = id) = Task(id, title = title, due = Due(due), recurrence = "every day", habit = true)
    private fun habit(id: String, due: String = today) = Habit(id, HabitText(id), currentDate = due, day = today)

    private fun server(vararg habits: Habit, extra: List<Task> = emptyList()) =
        Server(habits.map { series(it.id, it.currentDate) } + extra).apply { this.habits = habits.toList(); today = this@HabitsTest.today }

    private fun TestScope.repository(server: Server, store: MemoryStore = MemoryStore(), scope: CoroutineScope = backgroundScope): Repository {
        server.time = { start + currentTime }
        return Repository(
            store, server, "device", scope, clock = { start + currentTime }, zone = { zone }, locale = { Locale.US },
            io = StandardTestDispatcher(testScheduler),
        )
    }

    private val Repository.data get() = state.value.data
    private fun Repository.habit(id: String) = data.habit(id)!!
    private suspend fun Repository.tap(id: String) = log(id, today, habit(id).tap()!!)
    private suspend fun TestScope.settle(repo: Repository) { testScheduler.advanceTimeBy(UNDO_MS + 1); assertTrue(repo.sync()) }

    @Test
    fun `a habit is ticked off with a tap and another tap takes that back`() = runTest {
        val server = server(habit("run"), habit("read"))
        val repo = repository(server)
        repo.sync()
        assertEquals("0/2", repo.data.habitDay(clock).count)
        repo.tap("run")
        assertEquals("1/2", repo.data.habitDay(clock).count)
        assertEquals(listOf("read", "run"), repo.data.habitDay(clock).now.map { it.id })
        settle(repo)
        assertEquals(listOf("habit run $today done"), server.calls)
        assertEquals(HabitState.DONE to 1, repo.habit("run").let { it.state to it.streak })
        assertEquals(0, repo.state.value.pending)

        repo.tap("run")
        assertEquals("0/2", repo.data.habitDay(clock).count)
        settle(repo)
        // The server alone would leave it at tomorrow.
        assertEquals(listOf("habit run $today clear", "patch run [DUE]"), server.calls.drop(1))
        assertEquals(today, server.tasks.first { it.id == "run" }.due?.date)
        assertEquals("0/2", repo.data.habitDay(clock).count)
    }

    @Test
    fun `tapping twice in a row sends nothing`() = runTest {
        val server = server(habit("run"))
        val repo = repository(server)
        repo.sync()
        repo.tap("run")
        repo.tap("run")
        assertEquals(0, repo.state.value.pending)
        settle(repo)
        assertEquals(emptyList<String>(), server.calls)
    }

    @Test
    fun `offline taps survive a restart`() = runTest {
        val server = server(habit("run"))
        val store = MemoryStore()
        val process = CoroutineScope(backgroundScope.coroutineContext + Job())
        repository(server, store, process).apply {
            sync()
            server.fail = IOException("offline")
            tap("run")
        }
        process.cancel()
        server.fail = null
        val again = repository(server, store)
        again.load()
        assertEquals("1/1", again.data.habitDay(clock).count)
        settle(again)
        assertEquals(listOf("habit run $today done"), server.calls)
    }

    @Test
    fun `an old tile changes nothing`() = runTest {
        val server = server(habit("run"))
        val repo = repository(server)
        repo.sync()
        repo.log("run", yesterday, Wish(HabitState.DONE))
        assertEquals(0, repo.state.value.pending)
        // What it asked for is the case already.
        repo.log("run", today, Wish(HabitState.CLEAR))
        assertEquals(0, repo.state.value.pending)
    }

    @Test
    fun `an amount is counted up to its goal, and a lost answer does not count twice`() = runTest {
        val server = server(habit("water").copy(goal = 3.0, step = 1.0))
        val repo = repository(server)
        repo.sync()
        repo.tap("water")
        repo.tap("water")
        assertEquals(2.0 to "", repo.habit("water").let { it.amount to it.state })
        server.loseAnswer = true
        testScheduler.advanceTimeBy(UNDO_MS)
        repo.sync()
        settle(repo)
        assertEquals(setOf("habit water $today 2.0"), server.calls.toSet())
        assertEquals(2.0, repo.habit("water").amount, 0.0)
        repo.tap("water")
        assertTrue(repo.habit("water").isKept)
        assertNull("there is more than one way back", repo.habit("water").tap())
        settle(repo)
        assertEquals("habit water $today 3.0", server.calls.last())
        assertTrue(repo.habit("water").isKept)
        repo.log("water", today, Wish(amount = 2.0))
        assertFalse(repo.habit("water").isKept)
        settle(repo)
        assertFalse(repo.habit("water").isKept)
        assertEquals("0/1", repo.data.habitDay(clock).count)
    }

    @Test
    fun `a habit to break only knows slips`() = runTest {
        val server = server(habit("sweets").copy(mode = "avoid"))
        val repo = repository(server)
        repo.sync()
        assertEquals("kept until a slip", "1/1", repo.data.habitDay(clock).count)
        assertNull(repo.habit("sweets").tap())
        repo.complete("sweets")
        assertEquals(0, repo.state.value.pending)
        repo.log("sweets", today, Wish(HabitState.SLIPPED))
        assertEquals("0/1", repo.data.habitDay(clock).count)
        settle(repo)
        assertEquals("0/1", repo.data.habitDay(clock).count)
        repo.log("sweets", today, Wish(HabitState.CLEAR))
        settle(repo)
        assertEquals(listOf("habit sweets $today slipped", "habit sweets $today clear"), server.calls)
        assertEquals("1/1", repo.data.habitDay(clock).count)
    }

    @Test
    fun `ticking off the task of a habit counts for the habit and can be undone`() = runTest {
        val server = server(habit("run"), habit("water").copy(goal = 8.0))
        val repo = repository(server)
        repo.sync()
        repo.complete("run")
        assertEquals(listOf("water"), repo.data.tasks.map { it.id })
        assertTrue(repo.habit("run").isKept)
        repo.undo()
        assertFalse(repo.habit("run").isKept)
        assertEquals(2, repo.data.tasks.size)
        repo.complete("water")
        settle(repo)
        assertEquals("the whole amount", listOf("habit water $today 8.0"), server.calls)
        repo.skip("run")
        settle(repo)
        assertEquals("habit run $today skipped", server.calls.last())
        val day = repo.data.habitDay(clock)
        assertEquals("1/1" to listOf("run"), day.count to day.later.map { it.id })
    }

    @Test
    fun `an overdue habit done today is taken back under its own date`() = runTest {
        // Weekly, due on Tuesday and done on Wednesday: the server keeps that as Tuesday's.
        val server = server(habit("bins", "2026-03-17"))
        server.done = listOf(Done("x", start - 1000, series = "bins", day = yesterday, state = HabitState.DONE))
        val repo = repository(server)
        repo.sync()
        assertEquals("1/1", repo.data.habitDay(clock).count)
        repo.tap("bins")
        settle(repo)
        assertEquals(listOf("habit bins $yesterday clear", "patch bins [DUE]"), server.calls)
        assertEquals(yesterday, server.tasks.single().due?.date)
        assertEquals("0/1", repo.data.habitDay(clock).count)
    }

    @Test
    fun `yesterday added today leaves today open`() {
        val records = listOf(Done("x", start - 1000, series = "run", day = yesterday, state = HabitState.DONE))
        fun state(due: String) = listOf(habit("run", due)).complete(emptyList(), records, "", zone).single().state
        assertEquals("", state(today))
        assertEquals("", state(yesterday))
        assertEquals(HabitState.DONE, state(tomorrow))
    }

    @Test
    fun `habits have a page of their own instead of a place in Today`() {
        val tasks = listOf(series("run", yesterday), Task("a", title = "A", due = Due(today)))
        val data = Snapshot(tasks = tasks, habits = listOf(habit("run", yesterday)), done = listOf(Done("x", start, series = "run", state = HabitState.DONE), Done("y", start)))
        progress(data, clock, Locale.US).let { p -> assertEquals(listOf(listOf("a"), 0, 1, 2), listOf(p.upNext.map { it.id }, p.overdue, p.doneToday, p.doneWeek)) }
        assertEquals(1, data.habitDay(clock).now.size)
        val off = data.copy(prefs = AccountPrefs(habits = "off"))
        progress(off, clock, Locale.US).let { p -> assertEquals(listOf(2, 2), listOf(p.leftToday, p.doneToday)) }
        assertEquals(0, off.habitDay(clock).now.size)
        assertFalse("a missed habit is not late", tasks[0].late(clock))
    }

    @Test
    fun `the day's habits are sorted by part of the day, and what is met or skipped rests`() {
        val day = HabitDay(
            listOf(
                habit("any"), habit("evening").copy(dayPart = "evening"), habit("later").copy(dayPart = "morning", time = "08:00"),
                habit("early").copy(dayPart = "morning", time = "07:00"), habit("met").copy(target = 3, met = true),
                habit("met today", tomorrow).copy(target = 3, met = true, state = HabitState.DONE),
                habit("tomorrow", tomorrow), habit("skipped", tomorrow).copy(state = HabitState.SKIPPED),
            ),
            today,
        )
        assertEquals(listOf("early", "later", "evening", "any", "met today"), day.now.map { it.id })
        assertEquals(listOf("met", "skipped", "tomorrow"), day.later.map { it.id })
        assertEquals("1/5", day.count)
    }

    @Test
    fun `a tile shows what is still to do first, but keeps the order`() {
        val done = habit("a").copy(state = HabitState.DONE)
        val day = HabitDay(listOf(done, habit("b"), habit("c"), done.copy(id = "d"), habit("e")).map { it.copy(text = HabitText(it.id)) }, today)
        assertEquals(listOf("b", "c", "e"), day.first(3).map { it.id })
        assertEquals(listOf("a", "b", "c", "e"), day.first(4).map { it.id })
        assertEquals(day.now, day.first(9))
    }

    @Test
    fun `the lines of a tile keep their places after a tap`() {
        fun day(vararg done: String) = HabitDay(listOf("a", "b", "c", "d").map { habit(it).copy(state = if (it in done) HabitState.DONE else "") }, today)
        val before = day("a").first(3).map { it.id }
        assertEquals(listOf("b", "c", "d"), before)
        assertEquals(listOf("a", "b", "d"), day("a", "c").first(3).map { it.id })
        assertEquals(before, day("a", "c").first(3, before).map { it.id })
        // One of them is gone: nothing left to hold on to.
        assertEquals(listOf("a", "b", "d"), day("a", "c").first(3, listOf("b", "c", "x")).map { it.id })
    }

    @Test
    fun `a tap on an old tile counts for nothing`() {
        fun shown(habit: Habit) = HabitsTile.HabitTap(habit.id, today, habit.on(today).tap()!!, listOf("water|a", "run"))
        val water = habit("water|a").copy(goal = 8.0, step = 0.5, amount = 2.0, day = today)
        val run = habit("run").copy(day = today)
        val taps = listOf(shown(water), shown(run))
        assertEquals(taps, taps.map { HabitsTile.tapOf(HabitsTile.tapId(it)) })
        assertEquals(Wish(amount = 2.5), taps[0].wish)
        fun current(vararg habits: Habit) = taps.map { HabitsTile.current(it, Snapshot(habits = habits.toList())) }
        assertEquals(listOf(true, true), current(water, run))
        assertEquals("more was written down elsewhere", listOf(false, false), current(water.copy(amount = 5.0), run.copy(state = HabitState.DONE)))
        assertEquals("the habit is gone", listOf(false, true), current(run))
    }

    @Test
    fun `an amount can go below and above its goal but not below nothing`() {
        val water = habit("water").copy(goal = 3.0, step = 2.0, amount = 1.0)
        assertEquals(Wish(amount = 0.0), water.stepped(-1))
        assertNull(water.copy(amount = 0.0).stepped(-1))
        assertEquals(Wish(amount = 5.0), water.copy(amount = 3.0).stepped(1))
        assertEquals("steps of one unless the habit says otherwise", Wish(amount = 2.0), water.copy(step = 0.0).stepped(1))
    }

    @Test
    fun `a new day starts empty even without a sync`() {
        val done = habit("run").copy(state = HabitState.DONE, amount = 4.0)
        assertEquals(listOf(true, true), listOf(done, done.on(tomorrow)).map { it.isToday })
        assertEquals(listOf("", 0.0), done.on(tomorrow).let { listOf(it.state, it.amount) })
        val late = Op.Log("o", "run", yesterday, HabitState.DONE)
        assertEquals("a tap from yesterday says nothing about today", habit("run"), habit("run").logged(late))
    }

    @Test
    fun `amounts are written without a needless fraction`() {
        assertEquals(listOf("8", "7.5"), listOf(8.0, 7.5).map { amountText(it, Locale.US) })
        assertEquals("7,5", amountText(7.5, Locale.GERMANY))
    }

    @Test
    fun `a tile line has room for the numbers alone`() {
        val water = habit("water").copy(goal = 8.0, amount = 2.5, target = 3, kept = 1)
        assertEquals("2,5/8", shortCount(water, Locale.GERMANY))
        assertEquals("1/3", shortCount(habit("gym").copy(target = 3, kept = 1), Locale.US))
        assertNull(shortCount(habit("read").copy(streak = 14), Locale.US))
    }

    @Test fun `a long title is never cut off`() {
        fun fits(title: Int) = titleFit(title, ring = 52, room = 288)
        assertTrue(fits(236).beside)
        assertEquals(1f, fits(236).scale)
        assertFalse("no room for the ring", fits(237).beside)
        assertEquals("alone it fits", 1f, fits(288).scale)
        assertFalse(fits(310).beside)
        assertTrue("smaller, but whole", 310 * fits(310).scale <= 288)
    }
}
