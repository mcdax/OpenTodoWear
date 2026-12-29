package de.mcdax.opentodowear

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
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

/** An end-to-end encrypted account: what the server gets to see, and when the watch stops. */
@OptIn(ExperimentalCoroutinesApi::class)
class EncryptedTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private val start = LocalDate.of(2026, 3, 11).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
    private val accountKey = ByteArray(32) { it.toByte() }
    private val vault = Vault(accountKey)

    private class MemoryKeys(var key: AccountKey? = null) : KeyStorage {
        override fun loadKey() = key
        override fun saveKey(key: AccountKey?) { this.key = key }
    }

    /** Keeps the tasks it gets through the change log, as they come. */
    private inner class SealedServer : Server() {
        val requests = ArrayList<List<SyncOp>>()

        init {
            encrypted = true
            keySet = KeySet(createdAt = 5)
            projects = listOf(Project("home", vault.seal("project", "home", "name", "Home")), Project("team", "Team"))
            labels = listOf(Label("l1", vault.seal("label", "l1", "name", "errand")))
            tasks = listOf(task("a", "Call the lawyer", labels = listOf("l1")), task("b", "Water the plants"))
        }

        fun task(id: String, title: String, labels: List<String> = emptyList()) =
            Task(id, title = vault.seal("task", id, "title", title), projectId = "home", labels = labels)

        override suspend fun write(device: String, cursor: Long, ops: List<SyncOp>): Written {
            requests += ops
            val answer = super.write(device, cursor, ops)
            for ((id, fields) in ops.filter { it.entity == "task" && it.id !in answer.rejected }.groupBy { it.entityId }) {
                val values = fields.associate { it.field to it.value }
                fun text(name: String) = (values[name] as? JsonPrimitive)?.contentOrNull
                if (tasks.none { it.id == id }) tasks = tasks + Task(id, title = text("title")!!, projectId = text("project_id"))
            }
            if (loseWrite) { loseWrite = false; throw IOException("lost") }
            return answer
        }
        var loseWrite = false
        val sent get() = requests.flatten().joinToString("\n") { "${it.entity}.${it.field} ${it.value}" }
    }

    private fun TestScope.repository(server: Server, keys: MemoryKeys = MemoryKeys(AccountKey(accountKey, 5)), store: MemoryStore = MemoryStore()) =
        Repository(
            store, server, "device", backgroundScope, clock = { start + currentTime }, zone = { zone }, locale = { Locale.US },
            io = StandardTestDispatcher(testScheduler), keys = keys,
        )

    private val Repository.titles get() = state.value.data.tasks.map { it.title }

    @Test
    fun `shows the texts in the clear`() = runTest {
        val server = SealedServer().apply { tasks = tasks + Task("c", title = vault.seal("task", "other", "title", "Moved here")) }
        val repo = repository(server)
        assertTrue(repo.sync())
        assertEquals(listOf("Call the lawyer", "Water the plants", UNREADABLE), repo.titles)
        assertEquals(listOf("Home", "Team"), repo.state.value.data.projects.map { it.name })
        assertEquals(listOf("errand"), repo.state.value.data.labels.map { it.name })
        assertFalse(repo.state.value.halted)
    }

    @Test
    fun `the texts of a habit are read from its task, as the server only has them sealed`() = runTest {
        fun seal(field: String, text: String) = vault.seal("task", "run", field, text)
        val task = Task(
            "run", title = seal("title", "Run"), projectId = "home", recurrence = "every day", habit = true, due = Due("2026-03-20"),
            habitTiny = seal("habit_tiny", "Put on the shoes"), habitAnchor = seal("habit_anchor", "After work"), habitUnit = seal("habit_unit", "km"),
        )
        val server = SealedServer().apply {
            tasks = tasks + task
            habits = listOf(Habit("run", HabitText(task.title, task.habitTiny, task.habitAnchor, task.habitUnit)))
        }
        val repo = repository(server)
        assertTrue(repo.sync())
        assertEquals(HabitText("Run", "Put on the shoes", "After work", "km"), repo.state.value.data.habit("run")?.text)
    }

    @Test
    fun `a typed line reaches the server sealed, with a new label`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.addLine("Buy flowers tomorrow #home @gift p1", Task(""))
        assertTrue(repo.sync())
        assertTrue(server.calls.isEmpty())
        for (word in listOf("flowers", "gift")) assertFalse(server.sent, word in server.sent.lowercase())
        val fields = server.requests.flatten().filter { it.entity == "task" }.associateBy { it.field }
        assertEquals("Buy flowers", vault.open("task", fields["title"]!!.entityId, "title", (fields["title"]!!.value as JsonPrimitive).content))
        assertEquals(JsonPrimitive(1), fields["priority"]!!.value)
        assertEquals(JsonPrimitive("me"), fields["created_by"]!!.value)
        assertTrue("2026-03-12" in fields["due"]!!.value.toString())
        assertEquals("Buy flowers", repo.titles.last())
    }

    @Test
    fun `a lost answer does not add the task twice`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "Milk"))
        server.loseWrite = true
        assertFalse(repo.sync())
        assertTrue(repo.sync())
        assertEquals(1, repo.titles.count { it == "Milk" })
        assertEquals(server.requests[0].map { it.id }, server.requests[1].map { it.id })
        assertEquals(server.requests[0].map { it.ts }, server.requests[1].map { it.ts })
    }

    @Test
    fun `tasks in shared projects stay readable for the others`() = runTest {
        val server = SealedServer().apply { pages.add(Changes(emptyList(), 1, "g", false, shared = setOf("team", "home"))) }
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "For all", projectId = "team"))
        // The server claims that this one is shared too, but its name is sealed.
        repo.add(Task("", title = "For me", projectId = "home"))
        assertTrue(repo.sync())
        assertTrue("For all" in server.sent)
        assertFalse("For me" in server.sent)
    }

    @Test
    fun `a wrong clock is put right`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "Milk"))
        server.answers.add { ops -> Written(ops.associate { it.id to CLOCK_SKEW }, start - 3_600_000) }
        assertTrue(repo.sync())
        assertEquals(start - 3_600_000, server.requests.last().first().ts)
        assertEquals(1, repo.titles.count { it == "Milk" })
    }

    @Test
    fun `a text that is too long is refused instead of sent`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "x".repeat(50_000)))
        assertTrue(repo.sync())
        assertTrue(server.requests.isEmpty())
        assertNotNull(repo.state.value.refused)
    }

    @Test
    fun `filters are evaluated on the watch`() = runTest {
        fun view(id: String, query: String) = SavedView(id, name = vault.seal("view", id, "name", id), query = vault.seal("view", id, "query", query))
        val server = SealedServer().apply {
            views = listOf(view("errands", "@errand & #Home"), view("broken", "& &"), SavedView("moved", name = "", query = vault.seal("view", "x", "query", "today")))
        }
        val repo = repository(server)
        assertTrue(repo.sync())
        val data = repo.state.value.data
        assertEquals(mapOf("errands" to listOf("a")), data.viewTasks)
        assertEquals(setOf("broken", "moved"), data.viewProblems.keys)
    }

    @Test
    fun `the timer goes on without the name of its task when the key is gone`() = runTest {
        val store = MemoryStore()
        val repo = repository(SealedServer(), store = store)
        repo.sync()
        val task = repo.state.value.data.tasks.first()
        repo.startFocus(task.id, FocusMode.COUNTDOWN, 10)
        assertEquals(task.title, repo.focusView()!!.task!!.title)

        val again = repository(SealedServer(), MemoryKeys(), store)
        again.load()
        assertTrue(again.state.value.locked)
        assertEquals(task.id, again.focusView()!!.run.taskId)
        assertNull(again.focusView()!!.task)
    }

    @Test
    fun `nothing is loaded or sent before the passphrase is there`() = runTest {
        val server = SealedServer().apply { keySet = keySet(accountKey, "grüne Äpfel", 9) }
        val keys = MemoryKeys()
        val repo = repository(server, keys)
        repo.addLine("Buy flowers", Task(""))
        repo.sync()
        assertTrue(repo.state.value.locked)
        assertTrue(server.requests.isEmpty() && server.calls.isEmpty())
        assertEquals(1, repo.state.value.pending)

        assertTrue(runCatching { repo.unlock("grüne Birnen") }.exceptionOrNull() is WrongPassphrase)
        assertNull(keys.key)
        repo.unlock("grüne Äpfel")
        assertEquals(9L, keys.key?.since)
        assertTrue(repo.sync())
        assertFalse(repo.state.value.halted)
        assertEquals(listOf("Call the lawyer", "Water the plants", "Buy flowers"), repo.titles)
        assertFalse("flowers" in server.sent)
    }

    @Test
    fun `stops if the account is suddenly not encrypted any more, until the user agrees`() = runTest {
        for (claim in listOf<SealedServer.() -> Unit>({ keySet = null }, { encrypted = false })) {
            val server = SealedServer()
            val keys = MemoryKeys(AccountKey(accountKey, 5))
            val repo = repository(server, keys)
            repo.sync()
            server.claim()
            repo.add(Task("", title = "Secret"))
            repo.sync()
            assertTrue(repo.state.value.encryptionOff)
            assertTrue(server.requests.isEmpty() && server.calls.isEmpty())
            assertEquals(1, repo.state.value.pending)

            server.encrypted = false
            server.keySet = null
            repo.goOnUnencrypted()
            assertTrue(repo.sync())
            assertNull(keys.key)
            assertFalse(repo.state.value.halted)
            assertEquals(listOf("create Secret"), server.calls)
        }
    }

    @Test
    fun `the timer names no task while the account is halted`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.startFocus("a", FocusMode.FLOWTIME)
        assertEquals("Call the lawyer", repo.focusView()!!.task!!.title)
        server.encrypted = false
        repo.sync()
        assertTrue(repo.state.value.encryptionOff)
        assertNull(repo.focusView()!!.task)
    }

    @Test
    fun `a line waiting on a locked watch does not go out readable because the server says so`() = runTest {
        val server = SealedServer().apply { keySet = keySet(accountKey, "grüne Äpfel", 9) }
        val repo = repository(server, MemoryKeys())
        repo.sync()
        repo.addLine("Buy flowers", Task(""))
        server.encrypted = false
        repo.sync()
        assertTrue(repo.state.value.encryptionOff)
        assertTrue(server.calls.isEmpty() && server.requests.isEmpty())
        assertEquals(1, repo.state.value.pending)
    }

    @Test
    fun `nor does what is added while a sync is under way`() = runTest {
        val store = MemoryStore()
        lateinit var repo: Repository
        val server = object : Server(listOf(Task("a", title = "A"))) {
            override suspend fun patch(id: String, fields: Set<Field>, from: Task): String {
                val version = super.patch(id, fields, from)
                encrypted = true
                keySet = KeySet(createdAt = 5)
                repo.add(Task("", title = "Secret"))
                return version
            }
        }
        repo = repository(server, MemoryKeys(), store)
        repo.sync()
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.sync()
        assertEquals(listOf("patch a [PRIORITY]"), server.calls)
        assertTrue(repo.state.value.locked)
    }

    @Test
    fun `nor does what was added before if the account is encrypted while a sync is under way`() = runTest {
        val server = object : Server(listOf(Task("a", title = "A"))) {
            override suspend fun patch(id: String, fields: Set<Field>, from: Task): String {
                val version = super.patch(id, fields, from)
                encrypted = true
                keySet = KeySet(createdAt = 5)
                return version
            }
        }
        val repo = repository(server, MemoryKeys())
        repo.sync()
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.add(Task("", title = "Secret"))
        repo.sync(full = true)
        assertEquals(listOf("patch a [PRIORITY]"), server.calls)
        assertTrue(repo.state.value.locked)
    }

    @Test
    fun `nor if the account is encrypted while the server reads the line or creates a label`() = runTest {
        for (at in listOf("parse", "label")) {
            val server = object : Server() {
                fun turnOn(now: String) { if (now == at) { encrypted = true; keySet = KeySet(createdAt = 5) } }
                override suspend fun parse(line: String, today: String, now: String) = super.parse(line, today, now).also { turnOn("parse") }
                override suspend fun createLabel(name: String, key: String) = super.createLabel(name, key).also { turnOn("label") }
            }
            val repo = repository(server, MemoryKeys())
            repo.sync()
            repo.addLine("Secret tomorrow", Task(""))
            repo.sync()
            assertTrue("$at: ${server.calls}", server.calls.none { it.startsWith("create") })
            assertEquals(at, at == "label", server.calls.any { it.startsWith("label") })
            assertTrue(repo.state.value.locked)
            assertEquals("it waits", 1, repo.state.value.pending)
        }
    }

    @Test
    fun `what waits sealed is not sent after the account got another key`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "Milk", description = "Two", deadline = "2026-03-20"))
        // Right after the task they are tried once more.
        repeat(2) { server.answers.add { ops -> Written(ops.filter { it.field in setOf("description", "deadline") }.associate { it.id to "limit_storage" }) } }
        repo.sync()
        assertTrue("tried again by itself", repo.state.value.canSendLater)
        server.keySet = KeySet(createdAt = 6)
        val before = server.written.size
        repo.sync()
        assertEquals("the rest still waits", 1, repo.state.value.pending)
        assertEquals("Milk", repo.state.value.refused?.title)
        assertEquals(before, server.written.size)
    }

    @Test
    fun `a project that was private once stays so, whatever the server says later`() = runTest {
        val server = SealedServer()
        val store = MemoryStore()
        repository(server, store = store).sync()
        server.projects = listOf(Project("home", "Home"), Project("team", "Team"))
        server.tasks = emptyList()
        server.pages.add(Changes(emptyList(), 1, "g", false, shared = setOf("team", "home")))
        // After a restart as well.
        val repo = repository(server, store = store)
        repo.sync()
        repo.add(Task("", title = "For me", projectId = "home"))
        repo.add(Task("", title = "For all", projectId = "team"))
        assertTrue(repo.sync())
        assertTrue("For all" in server.sent)
        assertFalse("For me" in server.sent)
    }

    @Test
    fun `a field the server does not know yet is sent later, the task is there at once`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "Milk", deadline = "2026-03-20"))
        server.answers.add { ops -> Written(ops.filter { it.field == "deadline" }.associate { it.id to "unknown_field" }) }
        assertTrue(repo.sync())
        assertEquals(1, repo.titles.count { it == "Milk" })
        assertNull(repo.state.value.refused)
        repo.sync()
        assertEquals("deadline", server.written.last().field)
        assertEquals(0, repo.state.value.pending)
    }

    @Test
    fun `a limit keeps the new task on the watch`() = runTest {
        val server = SealedServer()
        val repo = repository(server)
        repo.sync()
        repo.add(Task("", title = "Milk"))
        server.answers.add { ops -> Written(ops.associate { it.id to "limit_tasks" }) }
        assertTrue(repo.sync())
        assertEquals(1, repo.state.value.pending)
        assertEquals(1, repo.titles.count { it == "Milk" })
        assertTrue(repo.sync())
        assertEquals(0, repo.state.value.pending)
        assertEquals(1, repo.titles.count { it == "Milk" })
    }

    @Test
    fun `an account encrypted anew needs its new passphrase`() = runTest {
        val server = SealedServer()
        val keys = MemoryKeys(AccountKey(accountKey, 5))
        val repo = repository(server, keys)
        repo.sync()
        server.keySet = KeySet(createdAt = 6)
        repo.sync()
        assertTrue(repo.state.value.locked)
        assertNull(keys.key)
        assertTrue(repo.titles.isEmpty())
    }

    @Test
    fun `an account that becomes encrypted gets no more readable tasks`() = runTest {
        val server = Server(listOf(Task("a", title = "A")))
        val repo = repository(server, MemoryKeys())
        repo.sync()
        server.encrypted = true
        server.keySet = KeySet(createdAt = 5)
        repo.add(Task("", title = "Secret"))
        repo.sync()
        assertTrue(server.calls.isEmpty())
        assertTrue(repo.state.value.locked)
    }

    @Test
    fun `the preview of a typed line does not reach the server either`() = runTest {
        suspend fun refused(repo: Repository) = assertTrue(runCatching { repo.parse("Buy flowers") }.exceptionOrNull() is IOException)
        // Not known to the watch yet, then locked.
        val server = SealedServer()
        val repo = repository(server, MemoryKeys())
        refused(repo)
        repo.sync()
        refused(repo)
        // Unlocked, but the server says that there is no encryption any more.
        val other = SealedServer()
        val stopped = repository(other)
        stopped.sync()
        assertEquals("Buy flowers", stopped.parse("Buy flowers tomorrow").title)
        other.encrypted = false
        stopped.sync()
        refused(stopped)
        assertTrue(server.calls.isEmpty() && other.calls.isEmpty())
    }

    @Test
    fun `new names and comments go out sealed, except to those who share the project`() = runTest {
        val server = SealedServer().apply {
            tasks = tasks + Task("s", title = "Party", projectId = "team")
            comments = listOf(Comment("c", "a", "me", body = vault.seal(COMMENT, "c", "body", "Ask about the lease")))
            pages.add(Changes(emptyList(), 1, "g", false, shared = setOf("team")))
        }
        val patches = ArrayList<Task>()
        val backend = object : Backend by server {
            override suspend fun patch(id: String, fields: Set<Field>, from: Task): String { patches += from; return server.patch(id, fields, from) }
        }
        val repo = Repository(
            MemoryStore(), backend, "device", backgroundScope, clock = { start + currentTime }, zone = { zone }, locale = { Locale.US },
            io = StandardTestDispatcher(testScheduler), keys = MemoryKeys(AccountKey(accountKey, 5)),
        )
        repo.sync()
        assertTrue(repo.loadComments("a"))
        assertEquals("Ask about the lease", repo.state.value.data.comments.single().body)
        repo.edit("a", setOf(Field.TITLE)) { it.copy(title = "Call Ms Smith") }
        repo.edit("s", setOf(Field.TITLE)) { it.copy(title = "Birthday") }
        repo.edit("a", setOf(Field.PRIORITY)) { it.copy(priority = 1) }
        repo.postComment("a", "She is back on Monday")
        repo.postComment("s", "Who brings cake?")
        assertTrue(repo.sync())
        assertEquals("Call Ms Smith", vault.open("task", "a", "title", patches[0].title))
        assertEquals("Birthday", patches[1].title)
        assertFalse("Monday" in server.sent)
        assertTrue("Who brings cake?" in server.sent)
        val body = server.requests.flatten().first { it.entity == COMMENT && it.field == "body" }
        assertEquals("She is back on Monday", vault.open(COMMENT, body.entityId, "body", (body.value as JsonPrimitive).content))
        assertEquals("Call Ms Smith", repo.titles.first())
    }

    @Test
    fun `a description changed elsewhere is opened to put both together`() = runTest {
        val server = SealedServer()
        fun sealed(text: String, version: String) { server.tasks = listOf(server.task("a", "Call").copy(description = vault.seal("task", "a", "description", text), bodyVersion = version)) }
        sealed("Mon", "1:web")
        val repo = repository(server)
        repo.sync()
        sealed("Mon\nTue", "2:web")
        repo.describe("a", "Mon\nWed", "Mon", "1:web")
        assertTrue(repo.sync())
        assertEquals("Mon\nTue\nWed", vault.open("task", "a", "description", server.tasks.single().description))
        assertEquals("Mon\nTue\nWed", repo.state.value.data.tasks.single().description)
    }

    @Test
    fun `a description this watch cannot read is not overwritten`() = runTest {
        for (known in listOf("1:web", "")) {
            val server = SealedServer()
            fun sealed(owner: String, text: String, version: String) {
                server.tasks = listOf(server.task("a", "Call").copy(description = vault.seal("task", owner, "description", text), bodyVersion = version))
            }
            sealed("a", "Mon", known)
            val repo = repository(server)
            repo.sync()
            sealed("other", "Mon\nTue", "2:web")
            val there = server.tasks.single().description
            repo.describe("a", "Mon\nWed", "Mon", known)
            repo.sync()
            assertEquals(there, server.tasks.single().description)
            assertEquals("the user hears of it", "Call", repo.state.value.refused?.title)
        }
    }

    @Test
    fun `nor by a second change that waited behind the first`() = runTest {
        for (seen in listOf(false, true)) {
            val server = SealedServer()
            fun sealed(owner: String, text: String, version: String) {
                server.tasks = listOf(server.task("a", "Call").copy(description = vault.seal("task", owner, "description", text), bodyVersion = version))
            }
            sealed("a", "Mon", "1:web")
            val repo = repository(server)
            repo.sync()
            server.refuse = "patch a" to ApiError(400, "limit_storage", "")
            repo.describe("a", "Mon\nWed", "Mon", "1:web")
            repo.sync()
            assertEquals(1, repo.state.value.pending)
            sealed("other", "Mon\nTue", "2:web")
            val there = server.tasks.single().description
            if (seen) repo.sync()
            val shown = repo.state.value.data.tasks.single()
            assertEquals("the version of what is shown", if (seen) "2:web" else "1:web", shown.bodyVersion)
            repo.describe("a", shown.description + "\nThu", shown.description, shown.bodyVersion)
            server.refuse = null
            repeat(3) { testScheduler.advanceTimeBy(600_000); repo.sync() }
            assertEquals(there, server.tasks.single().description)
            assertEquals("Call", repo.state.value.refused?.title)
        }
    }

    @Test
    fun `without the key no name and no comment is sent`() = runTest {
        val server = Server(listOf(Task("a", title = "A")))
        val repo = repository(server, MemoryKeys())
        repo.sync()
        server.encrypted = true
        server.keySet = KeySet(createdAt = 5)
        repo.edit("a", setOf(Field.TITLE)) { it.copy(title = "Secret") }
        repo.postComment("a", "Secret")
        repo.sync()
        assertEquals(emptyList<String>(), server.calls)
        assertTrue(server.written.none { it.entity == COMMENT })
        assertTrue(repo.state.value.halted)
    }
}
