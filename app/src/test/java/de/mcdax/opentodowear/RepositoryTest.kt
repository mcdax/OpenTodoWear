package de.mcdax.opentodowear

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class RepositoryTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val start = LocalDate.of(2026, 3, 11).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private val today = "2026-03-11"

    private fun TestScope.repository(
        server: Server, store: MemoryStore = MemoryStore(), scope: CoroutineScope = backgroundScope, place: () -> ZoneId = { zone },
    ) = Repository(
        store, server, "device", scope, clock = { start + currentTime }, zone = place, locale = { Locale.US },
        io = StandardTestDispatcher(testScheduler),
    )

    /** For a repository that only syncs when the test asks for it. */
    private val nothingInBackground = CoroutineScope(Job().apply { cancel() })

    private val Repository.titles get() = state.value.data.tasks.map { it.title }
    private val refused = ApiError(400, "invalid", "no")
    private fun pref(name: String, value: String, ts: Long = 1) = SyncOp("op-$name-$ts", PREFS, ME, name, JsonPrimitive(value), ts, "web")
    private fun review(name: String, value: String, ts: Long) = SyncOp("op-$name-$ts", REVIEW, ME, name, JsonPrimitive(value), ts, "web")
    private fun Repository.focus() = state.value.data.focusOf(now().today).map { it.id }

    @Test
    fun `an added task is there at once and gets the server's id`() = runTest {
        val server = Server()
        val store = MemoryStore()
        val repo = repository(server, store)
        repo.add(Task("", title = "Milk"), listOf("shop"))
        assertEquals(listOf("Milk"), repo.titles)
        val temp = repo.state.value.data.tasks.single().id
        assertEquals(1, store.ops.size)
        assertTrue(repo.sync())
        assertEquals(listOf("label shop", "create Milk"), server.calls)
        assertEquals(listOf("id-1"), repo.state.value.data.tasks.map { it.id })
        assertEquals(listOf("label-shop"), server.tasks.single().labels)
        assertEquals("id-1", repo.currentId(temp))
        assertEquals(0, repo.state.value.pending)
        assertTrue(store.ops.isEmpty())
    }

    @Test
    fun `offline changes survive a restart and are sent in order`() = runTest {
        val server = Server(listOf(Task("a", title = "A"))).apply { fail = IOException("offline") }
        val store = MemoryStore(Snapshot(tasks = server.tasks, syncedAt = 1))
        val firstRun = CoroutineScope(coroutineContext + Job())
        val repo = repository(server, store, firstRun)
        repo.addLine("Dentist tomorrow", Task("", projectId = "p"))
        val temp = repo.state.value.data.tasks.last().id
        repo.edit(temp, setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.edit("a", setOf(Field.DEADLINE)) { it.copy(deadline = "2026-04-01") }
        assertFalse(repo.sync())
        assertEquals(Problem.OFFLINE, repo.state.value.problem)
        assertEquals(listOf("A", "Dentist tomorrow"), repo.titles)

        firstRun.cancel()
        server.fail = null
        val again = repository(server, store)
        assertTrue(again.sync())
        assertEquals(
            listOf("parse Dentist tomorrow 2026-03-11 10:00", "label new", "create Dentist", "patch id-1 [PRIORITY]", "patch a [DEADLINE]"),
            server.calls,
        )
        val made = server.tasks.last()
        assertEquals(listOf("Dentist", "p", 1, "2026-03-12"), listOf(made.title, made.projectId, made.priority, made.due?.date))
    }

    @Test
    fun `a new task that is not sent yet is simply changed`() = runTest {
        val server = Server().apply { fail = IOException() }
        val store = MemoryStore()
        val repo = repository(server, store)
        repo.add(Task("", title = "Milk"))
        repo.edit(repo.state.value.data.tasks.single().id, setOf(Field.PRIORITY)) { it.copy(priority = 2) }
        assertEquals(2, (store.ops.single() as Op.Create).task.priority)
    }

    @Test
    fun `a lost answer does not add the task twice`() = runTest {
        val server = Server().apply { loseAnswer = true }
        val repo = repository(server)
        repo.add(Task("", title = "Milk"))
        assertFalse(repo.sync())
        assertTrue(repo.sync())
        assertEquals(1, server.tasks.size)
        assertEquals(listOf("Milk"), repo.titles)
    }

    @Test
    fun `ticking off can be undone for a while, then it is sent by itself`() = runTest {
        val server = Server(listOf(Task("a", title = "A"), Task("b", title = "B")))
        val repo = repository(server)
        repo.sync()
        repo.complete("a")
        assertEquals(listOf("B"), repo.titles)
        assertEquals("A", repo.state.value.undo?.title)
        assertTrue(repo.sync())
        assertTrue(server.calls.isEmpty())
        repo.undo()
        assertEquals(setOf("A", "B"), repo.titles.toSet())
        assertNull(repo.state.value.undo)
        assertEquals("the list scrolls to it", "a", repo.state.value.restored)

        repo.complete("b")
        assertEquals(1, repo.state.value.data.done.size)
        testScheduler.advanceTimeBy(UNDO_MS + 1)
        runCurrent()
        assertNull(repo.state.value.undo)
        testScheduler.advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("complete b"), server.calls)
    }

    @Test
    fun `sub-tasks are completed with their parent unless the account keeps them`() = runTest {
        val tasks = listOf(Task("a", title = "A"), Task("b", title = "B", parentId = "a"), Task("c", title = "C", parentId = "b"))
        val server = Server(tasks)
        val repo = repository(server)
        repo.sync()
        repo.complete("a")
        assertEquals(emptyList<String>(), repo.titles)
        testScheduler.advanceTimeBy(UNDO_MS)
        repo.sync()
        assertEquals(listOf("complete c", "complete b", "complete a"), server.calls)

        val keeping = Server(tasks).apply { keepOpen = true }
        val other = repository(keeping)
        other.sync()
        other.complete("a")
        assertEquals(listOf("B", "C"), other.titles)
    }

    @Test
    fun `a repeating task is completed for its date and comes back with the next`() = runTest {
        val server = Server(listOf(Task("r", title = "R", due = Due(today), recurrence = "every day"), Task("s", title = "S", parentId = "r")))
        val repo = repository(server)
        repo.sync()
        repo.complete("r")
        assertEquals(listOf("S"), repo.titles)
        testScheduler.advanceTimeBy(UNDO_MS)
        server.loseAnswer = true
        assertFalse(repo.sync())
        // The date is already done on the server; it must not be done a second time.
        assertTrue(repo.sync())
        assertEquals("2026-03-12", repo.state.value.data.tasks.first { it.id == "r" }.due?.date)
        repo.skip("r")
        testScheduler.advanceTimeBy(UNDO_MS)
        repo.sync()
        assertEquals("2026-03-13", repo.state.value.data.tasks.first { it.id == "r" }.due?.date)
        assertEquals("skip r 2026-03-12", server.calls.last())
    }

    @Test
    fun `skipping a date can be taken back`() = runTest {
        val server = Server(listOf(Task("r", title = "R", due = Due(today), recurrence = "every day"), Task("s", title = "S", parentId = "r")))
        val repo = repository(server)
        repo.sync()
        repo.skip("r")
        assertEquals("only this one goes", listOf("S"), repo.titles)
        repo.sync()
        assertEquals("not while it can be taken back", emptyList<String>(), server.calls)
        assertEquals("R", repo.state.value.undo?.title)
        repo.undo()
        testScheduler.advanceTimeBy(UNDO_MS)
        repo.sync()
        assertEquals(emptyList<String>(), server.calls)
        assertEquals(today, repo.state.value.data.tasks.first { it.id == "r" }.due?.date)
    }

    @Test
    fun `a change the server refuses is dropped and reported, the rest goes on`() = runTest {
        val server = Server(listOf(Task("a", title = "A"), Task("b", title = "B")))
        val repo = repository(server)
        repo.sync()
        server.refuse = "patch a" to refused
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.edit("b", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        assertTrue(repo.sync())
        assertEquals("A", repo.state.value.refused?.title)
        assertEquals(listOf("patch b [PRIORITY]"), server.calls)
        assertEquals(0, repo.state.value.pending)
        repo.seenRefused()
        assertNull(repo.state.value.refused)
    }

    @Test
    fun `nothing is dropped while the server has trouble or the watch is signed out`() = runTest {
        val server = Server(listOf(Task("a", title = "A")))
        val repo = repository(server)
        repo.sync()
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        for ((e, problem) in listOf(
            ApiError(503, "x", "") to Problem.SERVER, ApiError(429, "x", "") to Problem.SERVER,
            ApiError(401, "x", "") to Problem.SIGNED_OUT, NotOpenTodo() to Problem.OFFLINE,
        )) {
            server.fail = e
            assertFalse(repo.sync())
            assertEquals(problem, repo.state.value.problem)
            assertEquals(1, repo.state.value.pending)
            assertNull(repo.state.value.refused)
        }
        server.fail = null
        assertTrue(repo.sync())
        assertNull(repo.state.value.problem)
    }

    @Test
    fun `preferences come from the change log, page by page`() = runTest {
        val server = Server()
        server.pages += Changes(listOf(pref("favourites", "label:x")), 5, "g", true)
        server.pages += Changes(listOf(pref("day_start", "04:00"), pref("focus_mode", "flowtime")), 9, "g", false)
        val store = MemoryStore()
        val repo = repository(server, store)
        repo.sync()
        assertEquals(AccountPrefs("label:x", "04:00", "system", mapOf("focus_mode" to "flowtime")), repo.state.value.data.prefs)
        assertEquals(9L, store.base?.cursor)
        // Restored from a backup: the server counts anew, so read everything again.
        server.pages += Changes(emptyList(), 2, "h", false)
        server.pages += Changes(listOf(pref("week_start", "mon")), 2, "h", false)
        repo.sync(full = true)
        assertEquals(AccountPrefs(weekStart = "mon"), repo.state.value.data.prefs)
        assertEquals("h", store.base?.generation)
        assertNotNull(repo.progress())
    }

    @Test
    fun `changing a task whose answer got lost neither loses nor doubles it`() = runTest {
        val server = Server()
        val repo = repository(server, scope = nothingInBackground)
        repo.add(Task("", title = "Milk"), listOf("shop"))
        val temp = repo.state.value.data.tasks.single().id
        server.refuse = "create" to IOException("lost before it arrived")
        assertFalse(repo.sync())
        server.refuse = null
        server.loseAnswer = true
        assertFalse(repo.sync())
        repo.edit(temp, setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        assertEquals(1, repo.state.value.data.tasks.single().priority)
        assertTrue(repo.sync())
        assertNull(repo.state.value.refused)
        assertEquals(listOf("Milk" to 1), server.tasks.map { it.title to it.priority })
        assertEquals("one label", 1, server.labels.size)
    }

    @Test
    fun `a line is read once, however often it is sent`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server, scope = nothingInBackground)
        repo.addLine("Milk tomorrow", Task(""))
        repo.sync()
        server.fail = null
        server.loseAnswer = true // of the label
        assertFalse(repo.sync())
        server.parsed = Parsed("Something else")
        assertTrue(repo.sync())
        assertEquals(1, server.calls.count { it.startsWith("parse") })
        assertEquals(listOf("Milk"), server.tasks.map { it.title })
        assertEquals(listOf("label-new"), server.tasks.single().labels)
        assertEquals(1, server.labels.size)
    }

    @Test
    fun `a refused change is still reported after a restart`() = runTest {
        val server = Server(listOf(Task("a", title = "A")))
        val store = MemoryStore()
        val repo = repository(server, store, nothingInBackground)
        repo.sync()
        server.refuse = "patch" to refused
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.sync()
        val again = repository(server, store)
        again.load()
        assertEquals("A", again.state.value.refused?.title)
        again.seenRefused()
        assertTrue(store.base!!.refused.isEmpty())
    }

    @Test
    fun `a change that cannot be written is not shown as done`() = runTest {
        val store = MemoryStore(Snapshot(tasks = listOf(Task("a", title = "A")), syncedAt = 1))
        val repo = repository(Server(), store)
        repo.load()
        store.full = true
        assertFalse(repo.saved { repo.complete("a") })
        assertFalse(repo.saved { repo.add(Task("", title = "B")) })
        assertEquals(listOf("A"), repo.titles)
        assertNull(repo.state.value.undo)
        assertEquals(0, repo.state.value.pending)
        assertTrue(repo.state.value.notSaved)
        repo.seenNotSaved()
        store.full = false
        assertTrue(repo.saved { repo.complete("a") })
        assertFalse(repo.state.value.notSaved)
    }

    @Test
    fun `a repeating task added and ticked off offline only finishes its first date`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server)
        repo.addLine("Water plants every day", Task(""))
        repo.complete(repo.state.value.data.tasks.single().id)
        testScheduler.advanceTimeBy(UNDO_MS)
        server.fail = null
        server.parsed = Parsed("Water plants", ParsedFields(due = Due(today), recurrence = "every day"))
        assertTrue(repo.sync())
        assertEquals(listOf("2026-03-12"), server.tasks.map { it.due?.date })
    }

    @Test
    fun `a date changed before the server read the task is the one ticked off, even after a lost answer`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server)
        repo.addLine("Water plants every day", Task(""))
        val id = repo.state.value.data.tasks.single().id
        repo.edit(id, setOf(Field.DUE)) { it.copy(due = Due("2026-03-20")) }
        repo.complete(id)
        testScheduler.advanceTimeBy(UNDO_MS)
        server.fail = null
        server.parsed = Parsed("Water plants", ParsedFields(due = Due(today), recurrence = "every day"))
        server.loseAnswer = true
        assertFalse(repo.sync())
        assertTrue(repo.sync())
        assertEquals("2026-03-20", server.calls.last { it.startsWith("done") }.substringAfterLast(' '))
        assertEquals(listOf("2026-03-21"), server.tasks.map { it.due?.date })
    }

    @Test
    fun `every task lost with a refused one is named`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server)
        repo.add(Task("", title = "Trip"))
        val id = repo.state.value.data.tasks.single().id
        repo.add(Task("", title = "Passport", parentId = id))
        repo.addLine("Tickets", Task("", parentId = id))
        server.fail = null
        server.refuse = "create" to refused
        repo.sync()
        assertEquals(listOf("Trip", "Passport", "Tickets"), repo.state.value.data.refused.map { it.title })
        assertEquals(0, repo.state.value.pending)
    }

    @Test
    fun `an unreadable queue is reported and does not keep the app from starting`() = runTest {
        val store = MemoryStore(Snapshot(tasks = listOf(Task("a", title = "A")))).apply { unreadable = true }
        val repo = repository(Server(listOf(Task("a", title = "A"))), store)
        repo.load()
        assertTrue(repo.state.value.loaded)
        assertTrue(repo.state.value.unreadable)
        assertEquals(listOf("a"), repo.state.value.data.tasks.map { it.id })
        repo.seenUnreadable()
        assertFalse(repo.state.value.unreadable)
        assertTrue(repo.sync())
    }

    @Test
    fun `an open screen finds its task however many were created since`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server)
        repeat(600) { repo.add(Task("", title = "T$it")) }
        val ids = repo.state.value.data.tasks.associate { it.title to it.id }
        server.fail = null
        assertTrue(repo.sync())
        for ((title, id) in ids) assertEquals(title, server.tasks.first { it.id == repo.currentId(id) }.title)
    }

    @Test
    fun `a rule that counts from completion is completed, not skipped`() = runTest {
        val server = Server(listOf(Task("r", title = "R", due = Due(today), recurrence = "every 3 days after completion")))
        val repo = repository(server)
        repo.sync()
        repo.skip("r")
        assertEquals(0, repo.state.value.pending)
        repo.complete("r")
        testScheduler.advanceTimeBy(UNDO_MS)
        assertTrue(repo.sync())
        assertEquals("complete r", server.calls.last())
        assertNull(repo.state.value.refused)
    }

    @Test
    fun `an account that becomes encrypted keeps the changes and says so`() = runTest {
        val server = Server(listOf(Task("a", title = "A")))
        val repo = repository(server)
        repo.sync()
        server.encrypted = true
        server.refuse = "patch" to ApiError(409, ENCRYPTED, "")
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.sync()
        assertTrue(repo.state.value.data.encrypted)
        assertEquals(1, repo.state.value.pending)
        assertNull(repo.state.value.refused)
        assertTrue(repo.state.value.locked)
        server.encrypted = false
        server.refuse = null
        // Only the user may say that texts go out readable from now on.
        repo.sync()
        assertTrue(repo.state.value.encryptionOff)
        assertEquals(1, repo.state.value.pending)
        repo.goOnUnencrypted()
        assertTrue(repo.sync())
        assertFalse(repo.state.value.data.encrypted)
        assertEquals(1, server.tasks.single().priority)
    }

    @Test
    fun `what others finish in shared projects does not count`() = runTest {
        val server = Server().apply { done = listOf(Done("a", start, "me"), Done("b", start, "somebody"), Done("c", start)) }
        val repo = repository(server)
        repo.sync()
        assertEquals(listOf("a", "c"), repo.state.value.data.done.map { it.id })
    }

    @Test
    fun `a tick is saved at once but stays visible for a moment`() = runTest {
        val store = MemoryStore(Snapshot(tasks = listOf(Task("a", title = "A")), syncedAt = 1))
        val repo = repository(Server(listOf(Task("a", title = "A"))), store)
        repo.load()
        repo.complete("a", linger = 350)
        assertEquals(1, store.ops.size)
        assertEquals(listOf("A"), repo.titles)
        testScheduler.advanceTimeBy(351)
        runCurrent()
        assertTrue(repo.titles.isEmpty())
        repo.undo()
        assertEquals(listOf("A"), repo.titles)
    }

    @Test
    fun `a deleted task goes to the trash with its sub-tasks unless it is taken back`() = runTest {
        val server = Server(listOf(Task("a", title = "A"), Task("b", title = "B", parentId = "a"), Task("r", title = "R", due = Due(today), recurrence = "every day")))
        val repo = repository(server)
        repo.sync()
        repo.delete("a")
        assertEquals(listOf("R"), repo.titles)
        assertTrue(repo.state.value.undo!!.deleted)
        assertTrue("nothing is counted as done", repo.state.value.data.done.isEmpty())
        repo.undo()
        assertEquals(3, repo.titles.size)
        repo.delete("a")
        repo.delete("r")
        testScheduler.advanceTimeBy(UNDO_MS)
        server.loseAnswer = true
        assertFalse(repo.sync())
        assertTrue(repo.sync())
        assertNull(repo.state.value.refused)
        assertEquals(listOf("delete b", "delete a", "delete r"), server.calls.distinct())
        assertTrue(server.tasks.isEmpty())
    }

    @Test
    fun `an old tile only ticks off the date it showed`() = runTest {
        val server = Server(listOf(Task("r", title = "R", due = Due(today), recurrence = "every day"), Task("a", title = "A")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.completeOn("r", "2026-03-10")
        repo.completeOn("gone", null)
        assertEquals(0, repo.state.value.pending)
        repo.completeOn("r", today)
        repo.completeOn("a", null)
        assertEquals(2, repo.state.value.pending)
        assertEquals(emptyList<String>(), repo.titles)
    }

    @Test
    fun `today's focus holds three open tasks`() = runTest {
        val server = Server("abcde".map { Task("$it", title = "$it") })
        val store = MemoryStore()
        val repo = repository(server, store, nothingInBackground)
        // From another day: does not count any more.
        server.pages += Changes(listOf(review("focus_date", "2026-03-10", 1), review("focus", "e", 1)), 1, "g", false)
        repo.sync()
        assertEquals(emptyList<String>(), repo.focus())
        for (id in listOf("a", "b", "c")) assertTrue(repo.setFocus(id, true))
        assertFalse(repo.setFocus("d", true))
        assertEquals(listOf("a", "b", "c"), repo.focus())
        // A finished task makes room.
        repo.complete("b")
        assertTrue(repo.setFocus("d", true))
        assertTrue(repo.setFocus("a", false))
        assertEquals(listOf("c", "d"), repo.focus())
        assertTrue(repo.sync())
        assertEquals(listOf("c", "d"), repo.focus())
        assertEquals(today to "c,d", server.written.takeLast(2).let { it[0].value.content to it[1].value.content })
        val stamps = server.written.map { it.ts }
        assertEquals("later changes have later stamps", stamps.sorted(), stamps)
        assertEquals(5, stamps.distinct().size)
        assertEquals(0, store.ops.count { it is Op.Write })
    }

    @Test
    fun `the later of two changes counts, wherever it was made`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.setFocus("a", true)
        server.pages += Changes(listOf(review("focus_date", today, start - 1), review("focus", "b", start - 1)), 1, "g", false)
        repo.sync()
        assertEquals(listOf("a"), repo.focus())
        server.pages += Changes(listOf(review("focus_date", today, start + 60_000), review("focus", "b", start + 60_000)), 2, "g", false, newest = start + 60_000)
        repo.sync()
        assertEquals(listOf("b"), repo.focus())
        // What is done after seeing that must win although the watch's clock is behind.
        repo.setFocus("b", false)
        repo.sync()
        assertEquals(emptyList<String>(), repo.focus())
        assertTrue(server.written.last().ts > start + 60_000)
    }

    @Test
    fun `a new task in today's focus is named by the server's id`() = runTest {
        val server = Server().apply { fail = IOException() }
        val repo = repository(server, scope = nothingInBackground)
        repo.add(Task("", title = "Milk"))
        val temp = repo.state.value.data.tasks.single().id
        repo.setFocus(temp, true)
        assertEquals(listOf(temp), repo.focus())
        server.fail = null
        assertTrue(repo.sync())
        assertEquals("id-1", server.written.last().value.content)
        assertEquals(listOf("id-1"), repo.focus())
    }

    @Test
    fun `a watch with a wrong clock gets its changes through`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.setFocus("a", true)
        val real = start - 3_600_000
        server.answers += { ops -> Written(ops.associate { it.id to "clock_skew" }, serverTime = real) }
        assertTrue(repo.sync())
        assertEquals(listOf(real, real), server.written.map { it.ts })
        assertEquals(listOf("a"), repo.focus())
        repo.setFocus("a", false)
        assertTrue(repo.sync())
        assertTrue(server.written.last().ts in real + 1..real + 1_000)
    }

    @Test
    fun `fields the server does not take are given up`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.setFocus("a", true)
        server.answers += { ops -> Written(ops.associate { it.id to "forbidden" }) }
        assertTrue(repo.sync())
        assertEquals(emptyList<String>(), repo.focus())
        assertEquals(0, repo.state.value.pending)
        assertNotNull("the user hears of it", repo.state.value.refused)
    }

    @Test
    fun `what a limit holds back stays and does not hold up the rest`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b")))
        val repo = repository(server)
        repo.sync()
        server.refuse = "patch a" to ApiError(400, "limit_storage", "")
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.edit("b", setOf(Field.PRIORITY)) { it.copy(priority = 2) }
        repo.delete("a")
        testScheduler.advanceTimeBy(UNDO_MS)
        assertTrue(repo.sync())
        assertEquals("deleting it must not come first", listOf("patch b [PRIORITY]"), server.calls)
        assertEquals(2, repo.state.value.pending)
        assertNull(repo.state.value.refused)
        // Not again and again: only with the next sync there is a reason for.
        testScheduler.advanceTimeBy(60_000)
        val before = server.asked
        testScheduler.advanceTimeBy(600_000)
        assertEquals(before, server.asked)
        server.refuse = null
        assertTrue(repo.sync())
        assertEquals(listOf("patch b [PRIORITY]", "patch a [PRIORITY]", "delete a"), server.calls)
        assertEquals(0, repo.state.value.pending)
    }

    @Test
    fun `fields a limit holds back are sent later, the others are kept`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.setFocus("a", true)
        server.answers += { ops -> Written(mapOf(ops.last().id to "limit_storage")) }
        assertTrue(repo.sync())
        assertEquals(1, server.written.size)
        assertEquals(1, repo.state.value.pending)
        assertEquals(listOf("a"), repo.focus())
        assertTrue(repo.sync())
        assertEquals(2, server.written.map { it.id }.toSet().size)
        assertEquals(0, repo.state.value.pending)
        assertNull(repo.state.value.refused)
    }

    @Test
    fun `undo from outside only takes back what it was offered for`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.complete("a")
        val first = repo.state.value.undo!!.opIds.last()
        repo.complete("b")
        repo.undo(first)
        assertTrue(repo.titles.isEmpty())
        repo.undo(repo.state.value.undo!!.opIds.last())
        assertEquals(listOf("b"), repo.titles)
    }

    /** The time entries as the server has them after everything it was sent: id to field to value. */
    private fun Server.entries(): Map<String, Map<String, String>> = written.filter { it.entity == TIME_ENTRY }.sortedBy { it.ts }
        .groupBy { it.entityId }.mapValues { (_, ops) -> ops.associate { it.field to it.value.content } }
    private fun Server.runs() = written.filter { it.field == FOCUS_RUN }.mapNotNull { FocusRun.read(it.value.content) }
    private fun Repository.phase() = focusView()?.run?.phase

    @Test
    fun `a pause ends the time entry, going on starts another one`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.POMODORO)
        testScheduler.advanceTimeBy(600_000)
        repo.focus { run, now, _ -> run?.pause(now) }
        testScheduler.advanceTimeBy(600_000)
        repo.focus { run, now, _ -> run?.resume(now) }
        assertTrue(repo.focusView()!!.own)
        assertTrue(repo.sync())
        val (first, second) = server.entries().values.toList()
        assertEquals(listOf("a", "me", "$start", "${start + 600_000}", "pomodoro", "1"), listOf("task_id", "user_id", "started_at", "ended_at", "focus_mode", "focus_session").map { first[it] })
        assertEquals(listOf("${start + 1_200_000}", "null", "${start + 1_200_000 + 900_000}"), listOf("started_at", "ended_at", "planned_end_at").map { second[it] })
        assertEquals("every change is recognised", 3, server.runs().map { it.rev }.toSet().size)
        assertEquals(server.entries().keys.last(), server.runs().last().entryId)
    }

    @Test
    fun `when time is up the entry ends then and not when somebody looks`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.COUNTDOWN, 10)
        repo.sync()
        testScheduler.advanceTimeBy(3_600_000)
        assertEquals(FocusPhase.DONE, repo.phase())
        repo.sync()
        repo.sync()
        assertEquals("${start + 600_000}", server.entries().values.single()["ended_at"])
        assertEquals("written once", 2, server.written.count { it.field == "ended_at" })
        assertEquals("the end needs no new state", 1, server.runs().size)
        repo.focus { run, now, _ -> run?.takeBreak(now, FocusPrefs(emptyMap())) }
        repo.sync()
        assertEquals("not again", 2, server.written.count { it.field == "ended_at" })
    }

    @Test
    fun `work that starts by itself is tracked after a sync`() = runTest {
        val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref("focus_auto_start", "both")), 1, "g", false) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.POMODORO)
        repo.sync()
        testScheduler.advanceTimeBy(31 * 60_000)
        repo.settleFocus()
        assertEquals("not before it is known whether the session still exists", 1, server.runs().size)
        repo.sync()
        repo.sync()
        assertEquals(2, server.entries().size)
        val second = server.entries().values.last()
        assertEquals(listOf("${start + 30 * 60_000}", "null", "2"), listOf(second["started_at"], second["ended_at"], second["focus_session"]))
        assertEquals(2, server.runs().size)
    }

    @Test
    fun `a session of another device can be paused but is not ended by the clock here`() = runTest {
        val theirs = startFocus(null, "a", FocusMode.COUNTDOWN, 10, start, FocusPrefs(emptyMap())).copy(rev = "r", entryId = "e")
        val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref(FOCUS_RUN, theirs.write())), 1, "g", false) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        assertFalse(repo.focusView()!!.own)
        testScheduler.advanceTimeBy(300_000)
        repo.focus { run, now, _ -> run?.pause(now) }
        assertTrue(repo.focusView()!!.own)
        repo.sync()
        assertEquals("${start + 300_000}", server.entries().getValue("e")["ended_at"])

        val other = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref(FOCUS_RUN, theirs.write())), 1, "g", false) }
        val watching = repository(other, scope = nothingInBackground)
        watching.sync()
        testScheduler.advanceTimeBy(3_600_000)
        watching.sync()
        assertTrue(other.written.isEmpty())
    }

    @Test
    fun `ticking off the task ends its session, a new one ends whatever else was tracked`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.running = RunningEntry("other", start - 5_000)
        repo.startFocus("a", FocusMode.FLOWTIME)
        repo.sync()
        assertEquals("$start", server.entries().getValue("other")["ended_at"])
        server.running = null
        testScheduler.advanceTimeBy(60_000)
        repo.startFocus("b", FocusMode.FLOWTIME)
        testScheduler.advanceTimeBy(60_000)
        repo.complete("a")
        assertEquals("another task", FocusPhase.WORK, repo.phase())
        repo.complete("b")
        val run = repo.focusView()!!.run
        assertEquals(listOf(FocusPhase.DONE, EndKind.COMPLETE, 120_000L, "b"), listOf(run.phase, run.ended?.kind, run.ended?.workedMs, run.ended?.taskId))
        repo.sync()
        assertTrue(server.entries().values.none { it["ended_at"] == "null" })
    }

    @Test
    fun `of two running entries the one that started last goes on`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.FLOWTIME)
        // Started elsewhere while this watch was offline.
        server.running = RunningEntry("other", start + 5_000)
        testScheduler.advanceTimeBy(60_000)
        repo.sync()
        val mine = server.entries().entries.single { it.key != "other" }
        assertEquals("${start + 5_000}", mine.value["ended_at"])
        assertNull(server.entries()["other"])
        // Ending the session here does not make it longer again.
        repo.focus { run, now, _ -> run?.stop(now) }
        repo.sync()
        assertEquals("${start + 5_000}", server.entries().getValue(mine.key)["ended_at"])
    }

    @Test
    fun `a wrong clock is put right in the times of the timer too`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.COUNTDOWN, 10)
        val real = start - 3_600_000
        server.answers += { ops -> Written(ops.associate { it.id to CLOCK_SKEW }, serverTime = real) }
        assertTrue(repo.sync())
        val entry = server.entries().values.single()
        assertEquals(listOf("$real", "${real + 600_000}"), listOf(entry["started_at"], entry["planned_end_at"]))
        assertEquals(listOf(real, real), server.runs().single().let { listOf(it.startedAt, it.resumedAt) })
        assertEquals(600_000L, repo.focusView()!!.run.remaining(repo.serverNow()))
    }

    @Test
    fun `work that started by itself counts even if it is paused before any sync`() = runTest {
        val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref("focus_auto_start", "both")), 1, "g", false) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.POMODORO)
        repo.sync()
        testScheduler.advanceTimeBy(35 * 60_000)
        repo.focus { run, now, _ -> run?.pause(now) }
        repo.sync()
        val times = server.entries().values.map { it["started_at"] to it["ended_at"] }
        val m = 60_000
        assertEquals(listOf("$start" to "${start + 25 * m}", "${start + 30 * m}" to "${start + 35 * m}"), times)
    }

    @Test
    fun `phases that came and went without a sync are logged once`() = runTest {
        val m = 60_000
        for (sync in listOf(true, false)) {
            val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref("focus_auto_start", "both")), 1, "g", false) }
            val repo = repository(server, scope = nothingInBackground)
            repo.sync()
            val from = repo.serverNow()
            repo.startFocus("a", FocusMode.POMODORO)
            repo.sync()
            // Work, break, work, break and five minutes into the third time at work.
            testScheduler.advanceTimeBy(65 * 60_000)
            val mark = repo.focusView()!!.run.mark
            if (sync) repo.sync() else repo.focus { run, now, _ -> run?.stop(now) }
            if (sync) assertEquals("a button on show still works", mark, repo.focusView()!!.run.mark)
            repo.sync()
            repo.sync()
            val times = server.entries().values.map { it["started_at"] to it["ended_at"] }
            val last = if (sync) "null" else "${from + 65 * m}"
            assertEquals(listOf("$from" to "${from + 25 * m}", "${from + 30 * m}" to "${from + 55 * m}", "${from + 60 * m}" to last), times)
        }
    }

    @Test
    fun `undo works after a restart as long as nothing is sent`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b", parentId = "a"), Task("c", title = "c")))
        val store = MemoryStore()
        val repo = repository(server, store, scope = nothingInBackground)
        repo.sync()
        repo.complete("a")
        val id = repo.state.value.undo!!.opIds.last()
        val restarted = repository(server, store, scope = nothingInBackground)
        restarted.undo("something else")
        restarted.undo(id)
        assertEquals(listOf("a", "b", "c"), restarted.state.value.data.tasks.map { it.id }.sorted())
        assertEquals(0, restarted.state.value.pending)
        restarted.complete("a")
        val late = restarted.state.value.undo!!.opIds.last()
        testScheduler.advanceTimeBy(60_000)
        val again = repository(server, store, scope = nothingInBackground)
        again.undo(late)
        assertEquals("too late", listOf("c"), again.state.value.data.tasks.map { it.id })
    }

    @Test
    fun `undo after a restart takes back one of two that went at the same moment`() = runTest {
        val server = Server(listOf(Task("a", title = "a"), Task("b", title = "b")))
        val store = MemoryStore()
        val repo = repository(server, store, scope = nothingInBackground)
        repo.sync()
        repo.complete("a")
        repo.complete("b")
        val restarted = repository(server, store, scope = nothingInBackground)
        restarted.undo(repo.state.value.undo!!.opIds.last())
        assertEquals(listOf("b"), restarted.titles)
    }

    @Test
    fun `a button of the timer does nothing to the phase that has followed`() = runTest {
        val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref("focus_auto_start", "both")), 1, "g", false) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.POMODORO)
        testScheduler.advanceTimeBy(29 * 60_000)
        val shown = repo.focusView()!!.run
        assertEquals(FocusPhase.BREAK, shown.phase)
        testScheduler.advanceTimeBy(2 * 60_000)
        repo.focusOn(shown.mark) { run, now, _ -> run.stop(now) }
        assertEquals(FocusPhase.WORK, repo.phase())
        repo.focusOn(repo.focusView()!!.run.mark) { run, now, _ -> run.stop(now) }
        assertEquals(FocusPhase.DONE, repo.phase())
    }

    @Test
    fun `a long time without a sync is logged completely, a clock gone wrong is not`() = runTest {
        for ((hours, phases) in listOf(3 to 90, 25 to 0)) {
            val prefs = listOf("focus_auto_start" to "both", "focus_work_minutes" to "1", "focus_short_break_minutes" to "1", "focus_long_break_minutes" to "1")
            val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(prefs.map { (field, value) -> pref(field, value) }, 1, "g", false) }
            val repo = repository(server, scope = nothingInBackground)
            repo.sync()
            repo.startFocus("a", FocusMode.POMODORO)
            repo.sync()
            testScheduler.advanceTimeBy(hours * 3_600_000L)
            repo.sync()
            repo.sync()
            val entries = server.entries().values
            // The first one, and the one that is running now.
            assertEquals("$hours hours", phases, entries.count { it["ended_at"] != "null" } - 1 + if (phases > 0) 1 else 0)
            assertEquals(1, entries.count { it["ended_at"] == "null" })
        }
    }

    @Test
    fun `work does not start by itself before everything is read`() = runTest {
        val server = Server(listOf(Task("a", title = "a"))).apply { pages += Changes(listOf(pref("focus_auto_start", "both")), 1, "g", false) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.POMODORO)
        repo.sync()
        testScheduler.advanceTimeBy(31 * 60_000)
        // Somewhere behind these may be the end of the session.
        repeat(100) { server.pages += Changes(emptyList(), 2L + it, "g", true) }
        repo.sync()
        assertEquals(1, server.entries().size)
        server.pages.clear()
        repo.sync()
        repo.sync()
        assertEquals(2, server.entries().size)
    }

    @Test
    fun `the end of a phase is not lost if the storage is full at that moment`() = runTest {
        val server = Server(listOf(Task("a", title = "a")))
        val store = MemoryStore()
        val repo = repository(server, store, scope = nothingInBackground)
        repo.sync()
        repo.startFocus("a", FocusMode.COUNTDOWN, 10)
        repo.sync()
        testScheduler.advanceTimeBy(3_600_000)
        store.full = true
        runCatching { repo.settleFocus() }
        store.full = false
        repo.settleFocus()
        repo.sync()
        assertEquals("${start + 600_000}", server.entries().values.single()["ended_at"])
    }

    @Test
    fun `the timer works on a task that is not sent yet`() = runTest {
        val server = Server()
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.add(Task("", title = "Milk"))
        repo.startFocus(repo.state.value.data.tasks.single().id, FocusMode.POMODORO)
        assertEquals("Milk", repo.focusView()?.task?.title)
        server.fail = null
        assertTrue(repo.sync())
        assertEquals("id-1", server.runs().single().taskId)
        assertEquals("id-1", server.entries().values.single()["task_id"])
    }

    // Reminders, comments and changes to a task that is already there.

    private fun at(time: String, day: String = today) = LocalDate.parse(day).atTime(java.time.LocalTime.parse(time)).atZone(zone).toInstant().toEpochMilli()
    private val meeting = Task("m", title = "Meeting", due = Due(today, "12:00"))
    /** What the server got, by entity: field to value, the last one counts. */
    private fun Server.fields(entity: String) = written.filter { it.entity == entity }.groupBy { it.entityId }.mapValues { (_, ops) -> ops.associate { it.field to it.value } }

    @Test
    fun `a reminder is set, changed and deleted, at once and on the server`() = runTest {
        val server = Server(listOf(meeting))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.addReminder("m", Reminder(offset = -30))
        val id = repo.state.value.data.remindersOf("m").single().id
        assertEquals(at("11:30"), repo.state.value.data.remindersOf("m").single().fireAt)
        assertEquals(at("11:30"), repo.rings().next)
        repo.sync()
        val sent = server.fields(REMINDER).getValue(id)
        assertEquals(listOf("\"m\"", "\"relative\"", "-30", "${at("11:30")}"), listOf("task_id", "kind", "offset_minutes", "fire_at").map { sent[it].toString() })
        repo.changeReminder("m", id, Reminder(kind = ABSOLUTE, fireAt = at("15:00")))
        repo.sync()
        val changed = server.fields(REMINDER).getValue(id)
        assertEquals(listOf("\"absolute\"", "null", "${at("15:00")}"), listOf("kind", "offset_minutes", "fire_at").map { changed[it].toString() })
        val before = server.written.size
        repo.changeReminder("m", id, Reminder(kind = ABSOLUTE, fireAt = at("15:00")))
        repo.sync()
        assertEquals("nothing changed", before, server.written.size)
        repo.deleteReminder(id)
        assertTrue(repo.state.value.data.reminders.isEmpty())
        repo.sync()
        assertTrue(server.fields(REMINDER).getValue(id)["deleted_at"] != JsonNull)
        assertTrue(server.reminders.isEmpty())
    }

    @Test
    fun `a reminder that is changed to what is over stays silent everywhere`() = runTest {
        val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        testScheduler.advanceTimeBy(600_000)
        // Ten past ten: two hours before noon was at ten.
        repo.changeReminder("m", "r", Reminder(offset = -120))
        assertEquals(Rings(), repo.rings())
        repo.sync()
        val sent = server.fields(REMINDER).getValue("r")
        assertEquals(listOf("${at("10:00")}", "${at("10:10")}"), listOf("fire_at", "dismissed_at").map { sent[it].toString() })
        assertEquals("the server keeps the first of two values with one stamp", at("10:10"), server.reminders.single().dismissedAt)
    }

    @Test
    fun `a reminder goes with a new date at once`() = runTest {
        val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
        assertEquals(at("13:30"), repo.rings().next)
    }

    @Test
    fun `a reminder changed after the date of its task stays so on the server`() = runTest {
        val server = Server(listOf(meeting)).apply {
            reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30")))
            // Another device whose clock is fast has set it ahead.
            time = { start + currentTime + 30_000 }
        }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
        repo.changeReminder("m", "r", Reminder(offset = -60))
        repo.addReminder("m", Reminder(offset = -5))
        testScheduler.advanceTimeBy(600_000)
        server.fail = null
        assertTrue(repo.sync())
        assertEquals(mapOf(-60 to at("13:00"), -5 to at("13:55")), server.reminders.associate { it.offset to it.fireAt })
        assertEquals(server.reminders.map { it.fireAt }.toSet(), repo.state.value.data.reminders.map { it.fireAt }.toSet())
    }

    @Test
    fun `a new date is not sent again if the server cannot be asked for its stamp`() = runTest {
        var broken: Exception? = null
        val server = object : Server(listOf(meeting)) {
            override suspend fun changes(device: String, cursor: Long): Changes { broken?.let { throw it }; return super.changes(device, cursor) }
        }
        server.reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30")))
        server.time = { start + currentTime + 30_000 }
        val store = MemoryStore()
        val repo = repository(server, store, nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
        repo.changeReminder("m", "r", Reminder(offset = -60))
        server.fail = null
        for (e in listOf(IOException("lost"), ApiError(503, "", ""))) {
            broken = e
            repo.sync()
            assertEquals(1, server.calls.size)
            assertEquals(at("13:30"), server.reminders.single().fireAt)
        }
        broken = null
        assertTrue(repository(server, store, nothingInBackground).sync())
        assertEquals(1, server.calls.size)
        assertEquals(at("13:00"), server.reminders.single().fireAt)
    }

    @Test
    fun `a reminder waits for the new date it was changed for`() = runTest {
        val server = Server(listOf(meeting)).apply {
            reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30")))
            time = { start + currentTime }
        }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.refuse = "patch m" to ApiError(400, "limit_storage", "")
        repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
        repo.changeReminder("m", "r", Reminder(offset = -60))
        repo.sync()
        assertEquals(emptyList<Any>(), server.written)
        server.refuse = null
        testScheduler.advanceTimeBy(600_000)
        assertTrue(repo.sync())
        assertEquals(at("13:00"), server.reminders.single().fireAt)
    }

    @Test
    fun `a reminder the server did not take yet goes with a later date`() = runTest {
        // The reminder is taken before the new date, or only after it.
        for (times in 1..2) {
            val server = Server(listOf(meeting)).apply {
                reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30")))
                time = { start + currentTime }
            }
            val repo = repository(server, scope = nothingInBackground)
            repo.sync()
            repeat(times) { server.answers += { ops -> Written(ops.associate { it.id to "limit_storage" }) } }
            repo.changeReminder("m", "r", Reminder(offset = -60))
            repo.sync()
            assertEquals(emptyList<Any>(), server.written)
            repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
            assertEquals(at("13:00"), repo.rings().next)
            repeat(3) { testScheduler.advanceTimeBy(600_000); repo.sync() }
            assertEquals("$times", -60 to at("13:00"), server.reminders.single().run { offset to fireAt })
            assertEquals("$times", at("13:00"), repo.state.value.data.reminders.single().fireAt)
            assertEquals(0, repo.state.value.pending)
        }
    }

    @Test
    fun `a reminder the server took only a part of is not mixed up by a later date`() = runTest {
        // One that goes along with the date, and a moment of its own that stays.
        for ((new, field, expected) in listOf(
            Triple(Reminder(offset = -60), "offset_minutes", at("13:00")),
            Triple(Reminder(kind = ABSOLUTE, fireAt = at("11:45")), "kind", at("11:45")),
        )) {
            val server = Server(listOf(meeting)).apply {
                reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30")))
                time = { start + currentTime }
            }
            val repo = repository(server, scope = nothingInBackground)
            repo.sync()
            repeat(2) { server.answers += { ops -> Written(ops.filter { it.field == field }.associate { it.id to "limit_storage" }) } }
            repo.changeReminder("m", "r", new)
            repo.sync()
            repo.edit("m", setOf(Field.DUE)) { it.copy(due = Due(today, "14:00")) }
            // The date goes out while the rest of the reminder still waits.
            repo.sync()
            assertEquals("14:00", server.tasks.single().due?.time)
            repeat(3) { testScheduler.advanceTimeBy(600_000); repo.sync() }
            assertEquals(new.kind to expected, server.reminders.single().run { kind to fireAt })
            assertEquals(field, expected, repo.state.value.data.reminders.single().fireAt)
            assertEquals(0, repo.state.value.pending)
        }
    }

    @Test
    fun `a line written before a journey means the time of the place it was written in`() = runTest {
        val server = Server().apply { fail = IOException("offline") }
        var place = zone
        val store = MemoryStore()
        repository(server, store, nothingInBackground) { place }.addLine("Call tomorrow remind me at 9", Task(""))
        place = ZoneId.of("America/New_York")
        server.fail = null
        val spoken = AppJson.parseToJsonElement("""{"kind":"absolute","date":"2026-03-12","time":"09:00"}""")
        server.parsed = Parsed("Call", ParsedFields(due = Due("2026-03-12"), reminders = listOf(spoken)))
        repository(server, store, nothingInBackground) { place }.sync()
        assertEquals(listOf<Long?>(at("09:00", "2026-03-12")), server.reminders.map { it.fireAt })
    }

    @Test
    fun `reminds at the time of the place the watch has come to`() = runTest {
        val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
        var place = zone
        val store = MemoryStore()
        repository(server, store, nothingInBackground) { place }.sync()
        place = ZoneId.of("Europe/London")
        // Also if the watch was off meanwhile.
        val repo = repository(server, store, nothingInBackground) { place }
        repo.sync()
        assertEquals("half past eleven in London", at("12:30"), repo.rings().next)
        repo.sync()
        assertEquals(at("12:30"), server.reminders.single().fireAt)
        val sent = server.written.size
        repo.sync()
        assertEquals("once", sent, server.written.size)
    }

    @Test
    fun `also if the watch dies while it moves them`() = runTest {
        for (online in listOf(false, true)) for (writes in 0..12) {
            val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
            var place = zone
            val store = MemoryStore()
            repository(server, store, nothingInBackground) { place }.sync()
            place = ZoneId.of("Europe/London")
            store.writesLeft = writes
            repository(server, store, nothingInBackground) { place }.run { if (online) runCatching { sync() } else settleZone() }
            store.writesLeft = Int.MAX_VALUE
            val repo = repository(server, store, nothingInBackground) { place }
            repo.settleZone()
            assertEquals("online $online, after $writes writes", at("12:30"), repo.rings().next)
            repeat(2) { repo.sync() }
            assertEquals("online $online, after $writes writes", at("12:30"), server.reminders.single().fireAt)
        }
    }

    @Test
    fun `a full watch does not keep the alarms from being set`() = runTest {
        val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
        var place = zone
        val store = MemoryStore()
        val repo = repository(server, store, nothingInBackground) { place }
        repo.sync()
        place = ZoneId.of("Europe/London")
        store.full = true
        repo.settleZone()
        store.full = false
        repo.settleZone()
        assertEquals(at("12:30"), repo.rings().next)
    }

    @Test
    fun `and also while there is no connection`() = runTest {
        val server = Server(listOf(meeting)).apply { reminders = listOf(Reminder("r", "m", RELATIVE, -30, at("11:30"))) }
        var place = zone
        val store = MemoryStore()
        repository(server, store, nothingInBackground) { place }.sync()
        place = ZoneId.of("Europe/London")
        server.fail = IOException("offline")
        val repo = repository(server, store, nothingInBackground) { place }
        repo.settleZone()
        assertEquals(at("12:30"), repo.rings().next)
        repo.settleZone()
        assertEquals("once", 1, store.ops.size)
        server.fail = null
        repeat(2) { repo.sync() }
        assertEquals(at("12:30"), server.reminders.single().fireAt)
        assertEquals("once", server.written.map { it.field }.distinct(), server.written.map { it.field })
    }

    @Test
    fun `an hour lost on the server to a clock change is put right`() = runTest {
        val noon = LocalDate.of(2026, 4, 1).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val server = Server(listOf(meeting.copy(due = Due("2026-04-01", "12:00")))).apply { reminders = listOf(Reminder("r", "m", RELATIVE, 0, noon + 3_600_000)) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        assertEquals(noon, repo.state.value.data.reminders.single().fireAt)
        repo.sync()
        assertEquals(noon, server.reminders.single().fireAt)
        val sent = server.written.size
        repo.sync()
        assertEquals("once", sent, server.written.size)
    }

    @Test
    fun `reminders that wait to be sent are told only once`() = runTest {
        val server = Server(listOf(meeting))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.addReminder("m", Reminder(offset = -115))
        repo.addReminder("m", Reminder(offset = -110))
        testScheduler.advanceTimeBy(330_000)
        repo.told(repo.rings().due)
        testScheduler.advanceTimeBy(330_000)
        val told = repo.state.value.data.reminded
        repo.told(repo.rings().due.filter { it.at > (told[it.reminder.id] ?: 0) })
        assertEquals(setOf(at("10:05"), at("10:10")), repo.state.value.data.reminded.values.toSet())
    }

    @Test
    fun `a new task gets the reminder of the account unless another was said`() = runTest {
        val server = Server().apply { pages.add(Changes(listOf(pref("reminder_default_timed", "-15")), 1, "g", false)) }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.add(meeting.copy(id = ""))
        repo.add(meeting.copy(id = "", title = "Two"), reminders = listOf(Reminder(offset = -60)))
        repo.add(Task("", title = "No date"))
        repo.add(meeting.copy(id = "", title = "None wanted"), exactly = true)
        assertEquals(listOf(-60, -15), repo.state.value.data.reminders.sortedBy { it.fireAt }.map { it.offset })
        // Moved before anything is sent: the reminder has to come along.
        val id = repo.state.value.data.tasks.first { it.title == "Meeting" }.id
        repo.edit(id, setOf(Field.DUE)) { it.copy(due = Due(today, "16:00")) }
        assertEquals(at("15:45"), repo.state.value.data.remindersOf(id).single().fireAt)
        server.fail = null
        assertTrue(repo.sync())
        assertEquals(listOf("\"id-1\"" to "-15", "\"id-2\"" to "-60"), server.fields(REMINDER).values.map { it["task_id"].toString() to it["offset_minutes"].toString() })
        assertTrue(server.calls.toString(), "patch id-1 [DUE]" in server.calls)
    }

    @Test
    fun `reminds from the first sync on, and answers reach the server`() = runTest {
        val server = Server(listOf(meeting, meeting.copy(id = "old", due = Due(today, "09:00")))).apply {
            reminders = listOf(Reminder("r", "m", RELATIVE, -110, at("10:10")), Reminder("s", "old", RELATIVE, 0, at("09:00")))
        }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        assertEquals("over before the watch came", emptyList<Any>(), repo.rings().due)
        testScheduler.advanceTimeBy(600_000)
        val ring = repo.rings().due.single()
        assertEquals("r" to at("10:10"), ring.reminder.id to ring.at)
        repo.told(listOf(ring))
        assertEquals(mapOf("r" to at("10:10")), repo.state.value.data.reminded)
        repo.snoozeReminder("r", 5)
        assertEquals(emptyList<Any>(), repo.rings().due)
        assertEquals(at("10:15"), repo.rings().next)
        testScheduler.advanceTimeBy(300_000)
        repo.dismissReminder("r", at("10:15"))
        assertEquals(emptyList<Any>(), repo.rings().due)
        repo.sync()
        assertEquals("${at("10:15")}", server.fields(REMINDER).getValue("r")["dismissed_at"].toString())
        repo.dismissReminder("r", at("10:15"))
        assertEquals("answered before", 0, repo.state.value.pending)
    }

    @Test
    fun `a server without reminders still syncs`() = runTest {
        val server = object : Server(listOf(meeting)) {
            override suspend fun reminders(): List<Reminder> = throw ApiError(404, "not_found", "")
        }
        val repo = repository(server)
        assertTrue(repo.sync())
        assertEquals(listOf("Meeting"), repo.titles)
    }

    @Test
    fun `name, description and labels of a task are changed`() = runTest {
        val server = Server(listOf(meeting))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.edit("m", setOf(Field.TITLE)) { it.copy(title = "Lunch") }
        repo.edit("m", setOf(Field.DESCRIPTION, Field.LABELS)) { it.copy(description = "At Jo's", labels = listOf("l")) }
        assertEquals(listOf("Lunch"), repo.titles)
        repo.sync()
        assertEquals(meeting.copy(title = "Lunch", description = "At Jo's", labels = listOf("l"), bodyVersion = "1:server"), server.tasks.single())
    }

    @Test
    fun `sub-tasks move with their task, which leaves its section and parent`() = runTest {
        val server = Server(listOf(
            Task("top", title = "Top", projectId = "a"), Task("t", title = "T", projectId = "a", sectionId = "s", parentId = "top"),
            Task("sub", title = "Sub", projectId = "a", parentId = "t"), Task("subsub", title = "Subsub", projectId = "a", parentId = "sub"),
        ))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.move("t", "b")
        repo.sync()
        assertEquals(listOf("patch t [PROJECT]", "patch sub [PROJECT]", "patch subsub [PROJECT]"), server.calls)
        assertEquals(
            listOf("top a null null", "t b null null", "sub b null t", "subsub b null sub"),
            server.tasks.map { "${it.id} ${it.projectId} ${it.sectionId} ${it.parentId}" },
        )
        repo.move("t", "b")
        assertEquals("already there", 0, repo.state.value.pending)
    }

    @Test
    fun `comments are read, written, changed and deleted`() = runTest {
        val server = Server(listOf(meeting.copy(projectId = "p"))).apply {
            projects = listOf(Project("p", "Team"))
            comments = listOf(Comment("c1", "m", "jo", body = "When?", createdAt = 1), Comment("c2", "m", "jo", body = "gone", deletedAt = 5))
            members = mapOf("jo" to "Jo")
            pages.add(Changes(emptyList(), 1, "g", false, shared = setOf("p")))
        }
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        assertTrue(repo.loadComments("m"))
        assertEquals(listOf("When?"), repo.state.value.data.comments.map { it.body })
        assertEquals("Jo", repo.state.value.data.members["jo"])
        server.fail = IOException("offline")
        assertFalse(repo.loadComments("m"))
        repo.postComment("m", "At noon")
        assertEquals("still there offline", listOf("When?", "At noon"), repo.state.value.data.comments.map { it.body })
        server.fail = null
        repo.sync()
        val (id, sent) = server.fields(COMMENT).entries.single()
        assertEquals(listOf("\"m\"", "\"me\"", "\"At noon\"", "$start"), listOf("task_id", "author_id", "body", "created_at").map { sent[it].toString() })
        repo.editComment(id, "At one")
        assertEquals("At one", repo.state.value.data.comments.last().body)
        repo.deleteComment(id)
        assertEquals(1, repo.state.value.data.comments.size)
        repo.sync()
        assertEquals(listOf("When?", "gone"), server.comments.map { it.body })
    }

    @Test
    fun `a comment on a task that is not sent yet follows it`() = runTest {
        val server = Server()
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.add(Task("", title = "Milk"))
        repo.postComment(repo.state.value.data.tasks.single().id, "Two bottles")
        server.fail = null
        assertTrue(repo.sync())
        assertEquals("\"id-1\"", server.fields(COMMENT).values.single()["task_id"].toString())
    }

    @Test
    fun `a comment that comes too soon is sent whole later, a refused one is named`() = runTest {
        val server = Server(listOf(meeting))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        repo.postComment("m", "Hello")
        server.answers.add { ops -> Written(ops.filter { it.field != "created_at" }.associate { it.id to "rate_limited" }, start) }
        repo.sync()
        assertEquals(1, repo.state.value.pending)
        server.written.clear()
        assertTrue(repo.sync())
        assertEquals(setOf("task_id", "author_id", "body", "created_at", "deleted_at"), server.fields(COMMENT).values.single().keys)
        assertNull(repo.state.value.refused)
        repo.postComment("m", "Again")
        server.answers.add { ops -> Written(ops.associate { it.id to "forbidden" }, start) }
        repo.sync()
        assertEquals("Meeting", repo.state.value.refused?.title)
    }

    @Test
    fun `a comment is not changed before it is there, nor after it was refused`() = runTest {
        val server = Server(listOf(meeting))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.postComment("m", "Hello")
        // Something in between, so that the two are not sent together.
        repo.edit("m", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.editComment(repo.state.value.data.comments.single().id, "Hello there")
        server.fail = null
        server.answers.add { ops -> Written(ops.associate { it.id to "rate_limited" }, start) }
        repo.sync()
        assertEquals(emptyList<Any>(), server.written.filter { it.entity == COMMENT })
        assertTrue(repo.sync())
        assertEquals("Hello there", server.comments.single().body)

        server.fail = IOException("offline")
        repo.postComment("m", "Again")
        repo.edit("m", setOf(Field.PRIORITY)) { it.copy(priority = 2) }
        repo.editComment(repo.state.value.data.comments.last().id, "And again")
        server.fail = null
        server.written.clear()
        server.answers.add { ops -> Written(ops.associate { it.id to "forbidden" }, start) }
        repo.sync()
        assertEquals("Meeting", repo.state.value.refused?.title)
        assertEquals(emptyList<Any>(), server.written.filter { it.entity == COMMENT })
        assertEquals(0, repo.state.value.pending)
    }

    private fun described(text: String, version: String) = meeting.copy(description = text, bodyVersion = version)
    private val Repository.description get() = state.value.data.tasks.single().description

    @Test
    fun `what somebody else wrote in the description meanwhile is kept`() = runTest {
        val server = Server(listOf(described("Room 1\nBring notes", "1:web")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.tasks = listOf(described("Room 1\nBring notes\nJo comes too", "2:web"))
        repo.describe("m", "Room 2\nBring notes", "Room 1\nBring notes", "1:web")
        assertEquals("Room 2\nBring notes", repo.description)
        assertTrue(repo.sync())
        assertEquals("Room 2\nBring notes\nJo comes too", server.tasks.single().description)
        assertEquals(server.tasks.single().description, repo.description)
        assertEquals(0, repo.state.value.pending)
    }

    @Test
    fun `also if it came in while the page was open`() = runTest {
        val server = Server(listOf(described("Room 1", "1:web")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.tasks = listOf(described("Room 1\nJo comes too", "2:web"))
        repo.sync()
        repo.describe("m", "Room 1\nBring notes", "Room 1", "1:web")
        assertTrue(repo.sync())
        assertEquals("Room 1\nJo comes too\nBring notes", server.tasks.single().description)
    }

    @Test
    fun `two changes of the description in a row and a lost answer are no conflict`() = runTest {
        val server = Server(listOf(described("A", "1:web")))
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.describe("m", "B", "A", "1:web")
        repo.edit("m", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.describe("m", "C", "B", "1:web")
        server.fail = null
        assertTrue(repo.sync())
        assertEquals("C", server.tasks.single().description)
        assertEquals(3, server.calls.size)
        server.loseAnswer = true
        repo.describe("m", "D", "C", repo.state.value.data.tasks.single().bodyVersion)
        repo.sync()
        assertTrue(repo.sync())
        assertEquals("D" to "D", server.tasks.single().description to repo.description)
    }

    @Test
    fun `a description whose version is not known is compared before it is changed`() = runTest {
        val server = Server(listOf(described("Room 1", "2:web")))
        // Stored by a version of the app that did not know of any.
        val store = MemoryStore(Snapshot(tasks = listOf(described("Room 1", ""))))
        val repo = repository(server, store, nothingInBackground)
        repo.describe("m", "Room 2", "Room 1", "")
        server.tasks = listOf(described("Room 1\nJo comes too", "3:web"))
        assertTrue(repo.sync())
        assertEquals("Room 2\nJo comes too", server.tasks.single().description)
    }

    @Test
    fun `changes to a comment wait for the task it is on`() = runTest {
        val server = Server()
        val repo = repository(server, scope = nothingInBackground)
        repo.sync()
        server.fail = IOException("offline")
        repo.add(Task("", title = "Milk"))
        repo.postComment(repo.state.value.data.tasks.single().id, "Two bottles")
        repo.edit(repo.state.value.data.tasks.single().id, setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.editComment(repo.state.value.data.comments.single().id, "Three bottles")
        server.fail = null
        server.refuse = "create" to ApiError(400, "limit_tasks", "")
        repo.sync()
        assertEquals(emptyList<Any>(), server.written)
        server.refuse = "create" to refused
        repo.sync()
        assertEquals("gone with the task", 0 to 0, repo.state.value.pending to server.written.size)
    }

    @Test
    fun `texts are put together line by line`() {
        assertEquals("mine", mergeText("old", "mine", "old"))
        assertEquals("a\n\nb\nc", mergeText("a", "a\nc", "a\n\nb"))
        assertEquals("theirs\nmine", mergeText("", "mine", "theirs"))
        assertEquals("c", mergeText("a\nb", "", "a\nb\nc"))
        assertEquals("added above", "new\nb", mergeText("a", "b", "new\na"))
        assertEquals("added to here, changed there", "b\nnew", mergeText("a", "a\nnew", "b"))
        assertEquals("one line each", "Room 2\n11:00", mergeText("Room 1\n10:00", "Room 2\n10:00", "Room 1\n11:00"))
        assertEquals("sent before, answer lost", "a\nb\nc", mergeText("a", "a\nb", "a\nb\nc"))
        assertEquals("another order", "b\nc\na", mergeText("a\nb", "b\na", "a\nb\nc"))
        assertEquals("the same line twice", "a\nb\na", mergeText("a", "a\na", "a\nb"))
        assertEquals("one place changed by both", "x\ntheirs\nmine\ny", mergeText("x\nold\ny", "x\nmine\ny", "x\ntheirs\ny"))
        assertEquals("both the same", "a\nb", mergeText("a", "a\nb", "a\nb"))
        assertEquals("the same line above and below", "a\nx\na\na", mergeText("a\na", "a\na\na", "a\nx\na"))
    }

    @Test
    fun `also texts that are too long to compare every line with every other`() {
        val before = List(20_000) { "line $it" }
        val mine = before.toMutableList().apply { this[9_000] = "mine" }
        val theirs = before.toMutableList().apply { this[15_000] = "theirs"; add("below") }
        val both = theirs.toMutableList().apply { this[9_000] = "mine" }
        assertEquals(both, mergeText(before.joinToString("\n"), mine.joinToString("\n"), theirs.joinToString("\n")).lines())
        // Changes far apart on both sides, so that no short middle is left.
        fun changed(name: String, vararg at: Int) = before.toMutableList().apply { for (i in at) this[i] = "$name $i" }
        val far = changed("mine", 1_000, 12_000).apply { add(5_000, "mine, new") }
        val away = changed("theirs", 3_000, 18_000).apply { removeAt(8_000) }
        val all = before.toMutableList().apply {
            for (i in listOf(1_000, 12_000)) this[i] = "mine $i"
            for (i in listOf(3_000, 18_000)) this[i] = "theirs $i"
            removeAt(8_000)
            add(5_000, "mine, new")
        }
        assertEquals(all, mergeText(before.joinToString("\n"), far.joinToString("\n"), away.joinToString("\n")).lines())
        val new = List(20_000) { "new $it" }
        val merged = mergeText(before.joinToString("\n"), mine.joinToString("\n"), new.joinToString("\n")).lines().toSet()
        assertTrue("nothing of either is lost", "mine" in merged && merged.containsAll(new))
    }

    @Test
    fun `a locked account opens no task`() {
        assertTrue(listOf("task/a", "comments/a", "startfocus/a").all(Routes::showsTask))
        assertFalse(listOf(Routes.HOME, Routes.UNLOCK, "list/TODAY?id=").any(Routes::showsTask))
    }

    @Test
    fun `an updated app reads the change log once more`() = runTest {
        val store = MemoryStore()
        repository(Server(), store, nothingInBackground).sync()
        store.base = store.base!!.copy(cursor = 40, logVersion = 0)
        val asked = ArrayList<Long>()
        val server = object : Server() {
            override suspend fun changes(device: String, cursor: Long): Changes { asked += cursor; return Changes(emptyList(), 50, "g", false) }
        }
        val repo = repository(server, store, nothingInBackground)
        repo.sync()
        repo.sync()
        assertEquals(listOf(0L, 50L), asked)
    }
}

private val kotlinx.serialization.json.JsonElement.content get() = (this as JsonPrimitive).content
