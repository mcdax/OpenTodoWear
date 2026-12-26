package de.mcdax.wristlist

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

    private class MemoryStore(var base: Snapshot? = null, var ops: List<Op> = emptyList()) : Store {
        override fun snapshot() = base
        override fun save(snapshot: Snapshot) { base = snapshot }
        override fun queue() = ops
        override fun saveQueue(ops: List<Op>) { this.ops = ops }
        override fun clear() { base = null; ops = emptyList() }
    }

    /** Plays the server; [calls] are the changes it received. */
    private class Server(var tasks: List<Task> = emptyList()) : Backend {
        val calls = ArrayList<String>()
        var fail: Exception? = null
        /** Fails calls that change something, by the start of their description. */
        var refuse: Pair<String, Exception>? = null
        /** The change arrives, its answer does not. */
        var loseAnswer = false
        var labels = emptyList<Label>()
        var pages = ArrayDeque<Changes>()
        var keepOpen = false
        private val keys = HashMap<String, Task>()

        private fun change(text: String, block: () -> Unit) {
            fail?.let { throw it }
            refuse?.let { (start, e) -> if (text.startsWith(start)) throw e }
            calls += text
            block()
            if (loseAnswer) { loseAnswer = false; throw IOException("lost") }
        }
        private fun <T> read(value: T): T { fail?.let { throw it }; return value }

        override suspend fun me() = read(Me("me", "Me", keepOpen, false))
        override suspend fun openTasks() = read(tasks)
        override suspend fun task(id: String) = read(tasks.first { it.id == id })
        override suspend fun doneSince(date: String, zone: String) = read(emptyList<Done>())
        override suspend fun projects() = read(emptyList<Project>())
        override suspend fun sections() = read(emptyList<Section>())
        override suspend fun labels() = read(labels)
        override suspend fun views() = read(emptyList<SavedView>())
        override suspend fun viewTasks(id: String) = read(emptyList<Task>())
        override suspend fun changes(device: String, cursor: Long) = read(pages.removeFirstOrNull() ?: Changes(emptyMap(), cursor, "g", false))
        override suspend fun parse(line: String, today: String, now: String): Parsed {
            fail?.let { throw it }
            calls += "parse $line $today $now"
            return Parsed(line.substringBefore(" tomorrow"), ParsedFields(due = Due("2026-03-12"), labels = listOf(ParsedLabel(null, "new"))))
        }
        override suspend fun createLabel(name: String): String {
            change("label $name") { labels = labels + Label("label-$name", name) }
            return "label-$name"
        }
        override suspend fun create(task: Task, key: String): Task {
            var made: Task? = null
            change("create ${task.title}") {
                made = keys.getOrPut(key) { task.copy(id = "id-${keys.size + 1}").also { tasks = tasks + it } }
            }
            return made!!
        }
        override suspend fun patch(id: String, fields: Set<Field>, from: Task) =
            change("patch $id $fields") { tasks = tasks.map { if (it.id == id) it.with(fields, from) else it } }
        override suspend fun complete(id: String, at: Long) = change("complete $id") { tasks = tasks.filterNot { it.id == id } }
        override suspend fun completeOccurrence(id: String, date: String, at: Long) = occurrence("done", id, date)
        override suspend fun skipOccurrence(id: String, date: String) = occurrence("skip", id, date)
        private fun occurrence(what: String, id: String, date: String) = change("$what $id $date") {
            if (tasks.first { it.id == id }.due?.date != date) throw ApiError(400, "not_an_occurrence", "")
            val next = LocalDate.parse(date).plusDays(1).toString()
            tasks = tasks.map { if (it.id == id) it.copy(due = Due(next)) else it }
        }
    }

    private fun TestScope.repository(server: Server, store: MemoryStore = MemoryStore(), scope: CoroutineScope = backgroundScope) = Repository(
        store, server, "device", scope, clock = { start + currentTime }, zone = { zone }, locale = { Locale.US },
        io = StandardTestDispatcher(testScheduler),
    )

    private val Repository.titles get() = state.value.data.tasks.map { it.title }
    private val refused = ApiError(400, "invalid", "no")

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
        repo.sync()
        assertEquals("2026-03-13", repo.state.value.data.tasks.first { it.id == "r" }.due?.date)
        assertEquals("skip r 2026-03-12", server.calls.last())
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
        server.pages += Changes(mapOf("favourites" to "label:x"), 5, "g", true)
        server.pages += Changes(mapOf("day_start" to "04:00"), 9, "g", false)
        val store = MemoryStore()
        val repo = repository(server, store)
        repo.sync()
        assertEquals(AccountPrefs("label:x", "04:00", "system"), repo.state.value.data.prefs)
        assertEquals(9L, store.base?.cursor)
        // Restored from a backup: the server counts anew, so read everything again.
        server.pages += Changes(emptyMap(), 2, "h", false)
        server.pages += Changes(mapOf("week_start" to "mon"), 2, "h", false)
        repo.sync(full = true)
        assertEquals(AccountPrefs(weekStart = "mon"), repo.state.value.data.prefs)
        assertEquals("h", store.base?.generation)
        assertNotNull(repo.progress())
    }
}
