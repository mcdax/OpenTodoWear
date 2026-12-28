package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class ApiTest {
    private var status = 200
    private var body = "{}"
    private val requests = ArrayList<String>()
    private var condition: String? = null
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            condition = x.requestHeaders.getFirst("If-Match")
            requests += "${x.requestMethod} ${x.requestURI} ${x.requestHeaders.getFirst("Authorization")} ${x.requestBody.readBytes().decodeToString()}"
            if (status == 302) x.responseHeaders.add("Location", "http://127.0.0.1:${address.port}/elsewhere")
            x.sendResponseHeaders(status, 0)
            x.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
    }
    private val api = Api("http://127.0.0.1:${server.address.port}/todo/".toHttpUrl(), "secret")

    @After fun stop() = server.stop(0)

    @Test
    fun `calls go below the server's own path and carry the token`() = runBlocking {
        body = """{"projects":[{"id":"p","name":"Home","unknown":1}]}"""
        assertEquals(listOf(Project("p", "Home")), api.projects())
        assertEquals(listOf("GET /todo/api/v1/projects Bearer secret "), requests)
    }

    @Test
    fun `a description is only changed if it is still the known one`() = runBlocking {
        body = """{"id":"a","body_version":"7:watch"}"""
        val task = Task("a", description = "x", bodyVersion = "5:web")
        assertEquals("7:watch", api.patch("a", setOf(Field.DESCRIPTION), task))
        assertEquals("\"5:web\"", condition)
        api.patch("a", setOf(Field.PRIORITY), task)
        assertEquals(null, condition)
        status = 409
        body = """{"error":{"code":"body_changed","message":"changed"}}"""
        assertEquals(BODY_CHANGED, assertThrows(ApiError::class.java) { runBlocking { api.patch("a", setOf(Field.DESCRIPTION), task) } }.code)
    }

    @Test
    fun `only changed fields are sent, and an empty date is sent as null`() = runBlocking {
        api.patch("a b", setOf(Field.DUE), Task("a b", title = "x", priority = 1))
        assertEquals("""PATCH /todo/api/v1/tasks/a%20b Bearer secret {"due":null}""", requests.single())
        assertEquals("""{"due":null,"recurrence":null}""", patchBody(setOf(Field.DUE, Field.RECURRENCE), Task("")).toString())
        assertEquals("""{"deadline":"2026-01-02","priority":2}""", patchBody(setOf(Field.DEADLINE, Field.PRIORITY), Task("", priority = 2, deadline = "2026-01-02")).toString())
        assertEquals(
            """{"title":"T","project_id":"p","due":{"date":"2026-01-02","time":"09:00"},"labels":["l"]}""",
            createBody(Task("new-1", title = "T", projectId = "p", due = Due("2026-01-02", "09:00"), labels = listOf("l"))).toString().replace(""","priority":4""", ""),
        )
    }

    @Test
    fun `the change log is read as far as the watch follows it`() {
        val page = AppJson.parseToJsonElement(
            """{"ops":[{"id":"1","entity":"review","entityId":"me","field":"focus","value":"a,b","ts":5,"device":"web"},
            {"id":"2","entity":"task","entityId":"t","field":"title","value":"x","ts":9,"device":"web"},
            {"id":"3","entity":"user_prefs","entityId":"me","field":"theme","value":"dark","ts":6,"device":"web"},
            {"id":"4","entity":"user_prefs","entityId":"me","field":"day_start","value":null,"ts":7,"device":"server"}],
            "cursor":12,"hasMore":true,"serverTime":100,"generation":"g","memberships":[{"projectId":"p","role":"owner"}]}"""
        ).jsonObject
        val read = readChanges(page)
        assertEquals(listOf("focus", "day_start"), read.ops.map { it.field })
        assertEquals(listOf(12L, 100L, 9L), listOf(read.cursor, read.serverTime, read.newest))
        assertEquals(setOf("p"), read.shared)
        assertTrue(read.hasMore)
        val state = read.ops.fold(Snapshot(prefs = AccountPrefs(dayStart = "04:00")), Snapshot::with)
        assertEquals("a,b" to "", state.focus to state.prefs.dayStart)
    }

    @Test
    fun `an empty value is sent and stored as null`() = runBlocking {
        body = """{"applied":0,"duplicates":0,"rejected":[{"id":"1","reason":"forbidden"}],"serverTime":7}"""
        val op = SyncOp("1", "time_entry", "e", "ended_at", JsonNull, 3, "d")
        assertEquals(Written(mapOf("1" to "forbidden"), 7), api.write("d", 4, listOf(op)))
        assertTrue(requests.single(), """"field":"ended_at","value":null,"ts":3,"device":"d"}""" in requests.single())
        val stored = AppJson.encodeToString<Op>(Op.Write("w", listOf(op)))
        assertEquals(Op.Write("w", listOf(op)), AppJson.decodeFromString<Op>(stored))
    }

    @Test
    fun `errors keep the server's code, a foreign page is recognised`() {
        status = 400
        body = """{"error":{"code":"not_an_occurrence","message":"no"}}"""
        val e = assertThrows(ApiError::class.java) { runBlocking { api.projects() } }
        assertEquals("not_an_occurrence", e.code)
        assertTrue(!e.temporary && !e.signedOut)
        body = "<html>Sign in to the hotel Wi-Fi</html>"
        assertThrows(NotOpenTodo::class.java) { runBlocking { api.projects() } }
        status = 502
        assertTrue(assertThrows(ApiError::class.java) { runBlocking { api.projects() } }.temporary)
    }

    @Test
    fun `http is for the own network only`() {
        fun own(ip: String) = ownNetwork(java.net.InetAddress.getByName(ip))
        for (ip in listOf("192.168.1.5", "10.0.0.1", "172.16.3.4", "127.0.0.1", "169.254.1.1", "100.64.0.1", "fd00::1", "fe80::1", "::1")) assertTrue(ip, own(ip))
        for (ip in listOf("8.8.8.8", "172.32.0.1", "100.128.0.1", "2001:db8::1")) assertTrue(ip, !own(ip))
    }

    @Test
    fun `a token that may only read is turned away`() {
        val address = "http://127.0.0.1:${server.address.port}/todo"
        body = """{"user":{"id":"u","name":"U"},"auth":{"method":"token","scope":"read"}}"""
        assertEquals(SignInError.READ_ONLY, signInError(assertThrows(Exception::class.java) { runBlocking { signInToken(address, "t") } }))
        for (scope in listOf("full", "admin", "app")) {
            body = """{"user":{"id":"u","name":"U"},"auth":{"method":"token","scope":"$scope"}}"""
            assertEquals("u", runBlocking { signInToken(address, "t") }.userId)
        }
        assertEquals(SignInError.READ_ONLY, signInError(assertThrows(Exception::class.java) { runBlocking { signInToken(address, "otw_t") } }))
        body = body.replace("app", "agent")
        assertEquals(SignInError.READ_ONLY, signInError(assertThrows(Exception::class.java) { runBlocking { signInToken(address, "t") } }))
    }

    @Test
    fun `an account without an id is not accepted`() {
        val address = "http://127.0.0.1:${server.address.port}/todo"
        for (user in listOf("""{"name":"U"}""", """{"id":"","name":"U"}""")) {
            body = """{"user":$user}"""
            assertThrows(NotOpenTodo::class.java) { runBlocking { signInToken(address, "t") } }
        }
    }

    @Test
    fun `every account has its own storage`() {
        val keys = listOf("https://a/" to "1", "https://a/" to "2", "https://b/" to "1").map { (server, user) -> accountKey(server, user) }
        assertEquals(3, keys.distinct().size)
        assertTrue(keys.all { Regex("[0-9a-f]{64}").matches(it) })
        assertEquals(keys[0], accountKey("https://a/", "1"))
    }

    @Test
    fun `what goes to the own network avoids the proxy`() {
        val before = java.net.ProxySelector.getDefault()
        val proxy = java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("proxy", 8080))
        try {
            java.net.ProxySelector.setDefault(object : java.net.ProxySelector() {
                override fun select(uri: java.net.URI) = listOf(proxy)
                override fun connectFailed(uri: java.net.URI, address: java.net.SocketAddress, e: java.io.IOException) = Unit
            })
            val selector = httpClient.proxySelector
            assertEquals(listOf(java.net.Proxy.NO_PROXY), selector.select(java.net.URI("http://192.168.1.2/")))
            assertEquals(listOf(proxy), selector.select(java.net.URI("https://example.com/")))
        } finally {
            java.net.ProxySelector.setDefault(before)
        }
    }

    @Test
    fun `the running time entry`() = runBlocking {
        body = """{"entry":{"id":"e","taskId":"t","startedAt":17,"endedAt":null},"serverTime":20}"""
        assertEquals(RunningEntry("e", 17), api.runningEntry())
        body = """{"entry":null,"serverTime":20}"""
        assertEquals(null, api.runningEntry())
    }

    @Test
    fun `the token does not follow a redirect`() {
        status = 302
        assertThrows(Exception::class.java) { runBlocking { api.projects() } }
        assertEquals(1, requests.size)
    }

    @Test
    fun `habits are read as the server counts them`() = runBlocking {
        body = """{"habits":[{"id":"h","untrusted_text":{"title":"Water","tiny":"","anchor":"","unit":"glasses"},"project_id":null,"rule":"every day",
            "day_part":null,"current_date":"2026-03-12","pending":false,"kept":11,"kept_of":14,"strength":80,"streak":4,"best_streak":9,
            "graduated_at":null,"amount":8,"step":1,"today_amount":2.5}],"today":"2026-03-11","timezone":"UTC","server_time":1}"""
        val habit = api.habits("UTC").single()
        assertEquals(Habit("h", HabitText("Water", unit = "glasses"), currentDate = "2026-03-12", kept = 11, keptOf = 14, streak = 4, bestStreak = 9, goal = 8.0, step = 1.0, amount = 2.5, day = "2026-03-11"), habit)
        status = 404
        body = """{"error":{"code":"not_found","message":""}}"""
        assertEquals("a server from before there were habits", emptyList<Habit>(), api.habits("UTC"))
        status = 200
        body = "<!doctype html>"
        assertEquals(emptyList<Habit>(), api.habits("UTC"))
    }

    @Test
    fun `a habit is logged with a state or with an amount`() = runBlocking {
        body = """{"habit":{"id":"h","streak":5},"days":[],"server_time":1}"""
        assertEquals(5, api.logHabit("h", "2026-03-11", "done", null, "UTC").streak)
        api.logHabit("h", "2026-03-11", "", 3.0, "UTC")
        assertEquals(
            listOf("""{"date":"2026-03-11","state":"done","timezone":"UTC"}""", """{"date":"2026-03-11","set_amount":3.0,"timezone":"UTC"}"""),
            requests.map { it.removePrefix("POST /todo/api/v1/habits/h/log Bearer secret ") },
        )
    }

    @Test
    fun `closed dates say how they were closed`() = runBlocking {
        body = """{"tasks":[{"id":"1","completed_at":5,"series_id":"h","occurrence_date":"2026-03-11","tiny":true},
            {"id":"2","completed_at":5,"series_id":"h","occurrence_date":"2026-03-10","skipped":true},{"id":"3","completed_at":5,"deleted_at":6}]}"""
        assertEquals(
            listOf(Done("1", 5, null, "h", "2026-03-11", HabitState.TINY), Done("2", 5, null, "h", "2026-03-10", HabitState.SKIPPED)),
            api.doneSince("2026-03-10", "UTC"),
        )
    }

    @Test
    fun `addresses`() {
        fun url(s: String) = serverAddress(s).getOrNull()?.toString()
        fun problem(s: String) = (serverAddress(s).exceptionOrNull() as? AddressException)?.problem
        assertEquals("https://todo.example.com/", url(" todo.example.com/ "))
        assertEquals("https://example.com/todo", url("https://example.com/todo"))
        assertEquals("http://192.168.1.5:8080/", url("http://192.168.1.5:8080"))
        assertEquals("http://nas:8080/", url("http://nas:8080"))
        assertEquals(AddressProblem.INSECURE, problem("http://todo.example.com"))
        assertEquals(AddressProblem.INSECURE, problem("http://172.32.0.1"))
        assertEquals(AddressProblem.INVALID, problem("https://user:pw@example.com"))
        assertEquals(AddressProblem.INVALID, problem("not an address"))
        assertEquals(AddressProblem.INVALID, problem(""))
    }

    /**
     * Against a real server: OPENTODO_URL=http://localhost:8080 with the account of ci/seed_server.py. Shows that
     * the server still behaves the way the app relies on.
     */
    @Test
    fun `real server`() = runBlocking {
        val url = System.getenv("OPENTODO_URL").orEmpty()
        assumeTrue(url.isNotEmpty())
        val account = (signIn(url, "demo@example.com", "opentodowear-demo") {} as SignInStep.Done).account
        val real = Api(account.server, account.token)
        assertEquals("Demo", real.me().name)
        val day = LocalDate.now()

        val parsed = real.parse("Dentist tomorrow 3pm p1 @brandnew", day.toString(), "10:00")
        assertEquals("Dentist", parsed.title)
        assertEquals(Due(day.plusDays(1).toString(), "15:00"), parsed.fields.due?.copy(tz = null))
        val draft = draft("", parsed, Task(""))
        assertEquals(listOf("brandnew"), draft.newLabels)

        val made = real.create(draft.task, "key-$day-${System.nanoTime()}").task
        assertEquals(1, made.priority)
        real.patch(made.id, setOf(Field.DUE, Field.DEADLINE), made.copy(due = null, deadline = day.toString()))
        assertEquals(listOf(null, day.toString()), real.task(made.id).let { listOf(it.due, it.deadline) })
        real.complete(made.id, System.currentTimeMillis())
        assertTrue(real.openTasks().none { it.id == made.id })
        assertTrue(real.doneSince(day.toString(), "UTC").any { it.id == made.id })

        val series = real.create(Task("", title = "Daily", due = Due(day.toString()), recurrence = "every day"), "key-${System.nanoTime()}").task
        real.completeOccurrence(series.id, day.toString(), System.currentTimeMillis())
        assertEquals(day.plusDays(1).toString(), real.task(series.id).due?.date)
        val again = assertThrows(ApiError::class.java) { runBlocking { real.completeOccurrence(series.id, day.toString(), System.currentTimeMillis()) } }
        assertEquals("not_an_occurrence", again.code)
        real.skipOccurrence(series.id, day.plusDays(1).toString())
        assertEquals(day.plusDays(2).toString(), real.task(series.id).due?.date)
        real.complete(series.id, System.currentTimeMillis())

        // Of a habit the server says how it stands, and it closes a date like any other of a repeating task.
        val zone = "UTC"
        val here = LocalDate.now(ZoneOffset.UTC).toString()
        val habit = real.create(Task("", title = "Stretch", due = Due(here), recurrence = "every day"), "key-${System.nanoTime()}").task
        val make = Stamper(System.currentTimeMillis(), "test-${System.nanoTime()}").apply { set("task", habit.id, "habit", JsonPrimitive(true)) }
        assertEquals(emptyMap<String, String>(), real.write(make.device, 0, make.ops).rejected)
        fun stateNow() = runBlocking { real.habits(zone).complete(real.openTasks(), real.doneSince(here, zone), "", ZoneId.of(zone)).first { it.id == habit.id } }
        assertEquals(listOf("Stretch", here, "", true), stateNow().let { listOf(it.text.title, it.currentDate, it.state, it.isToday) })
        assertEquals(1, real.logHabit(habit.id, here, HabitState.DONE, null, zone).streak)
        assertEquals(HabitState.DONE, stateNow().state)
        real.logHabit(habit.id, here, HabitState.CLEAR, null, zone)
        assertEquals("the date stays where it is", LocalDate.parse(here).plusDays(1).toString(), real.task(habit.id).due?.date)
        real.patch(habit.id, setOf(Field.DUE), real.task(habit.id).copy(due = Due(here)))
        assertEquals(listOf("", here), stateNow().let { listOf(it.state, it.currentDate) })
        real.logHabit(habit.id, here, HabitState.TINY, null, zone)
        assertEquals(HabitState.TINY, stateNow().state)
        real.delete(habit.id)

        real.delete(series.id)
        assertEquals(404, assertThrows(ApiError::class.java) { runBlocking { real.delete(series.id) } }.status)

        // What this watch writes to the change log arrives on another one, once.
        val stamper = Stamper(System.currentTimeMillis(), "test-${System.nanoTime()}")
        stamper.set(REVIEW, ME, "focus_date", day.toString())
        stamper.set(REVIEW, ME, "focus", made.id)
        assertEquals(emptyMap<String, String>(), real.write(stamper.device, 0, stamper.ops).rejected)
        assertEquals(emptyMap<String, String>(), real.write(stamper.device, 0, stamper.ops).rejected)
        val ahead = Stamper(System.currentTimeMillis() + 3_600_000, stamper.device).apply { set(REVIEW, ME, "focus", "") }
        assertEquals(listOf("clock_skew"), real.write(stamper.device, 0, ahead.ops).rejected.values.toList())
        var other = Snapshot()
        do {
            val page = real.changes("another", other.cursor)
            other = page.ops.fold(other, Snapshot::with).copy(cursor = page.cursor)
        } while (page.hasMore)
        assertEquals(day.toString() to made.id, other.focusDate to other.focus)
    }
}
