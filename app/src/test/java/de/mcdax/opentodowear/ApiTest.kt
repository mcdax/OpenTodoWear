package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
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
    fun `one code on the watch signs in once`() = runBlocking {
        val address = "http://127.0.0.1:${server.address.port}/todo"
        body = """{"user":{"id":"u","name":"U"},"auth":{"method":"token","scope":"full"}}"""
        val accounts = ArrayList<Account>()
        val page = PageSignIn({ it.name }) { account, _ -> accounts += account }
        repeat(2) { assertEquals("done", page.answer(PageRequest(address, token = "t")).state) }
        assertEquals(1, accounts.size)
    }

    private val accountKey = ByteArray(32) { it.toByte() }

    /** The answer to everything the page asks the server of an encrypted account. */
    private fun encryptedAccount(): String {
        val keys = AppJson.encodeToString(keySet(accountKey, "grüne Äpfel", 5))
        body = """{"user":{"id":"u","name":"U"},"auth":{"method":"token","scope":"full"},"encryption":{"enabled":true},"keys":$keys}"""
        return "http://127.0.0.1:${server.address.port}/todo"
    }

    @Test
    fun `the page asks for the passphrase of an encrypted account`() = runBlocking {
        val address = encryptedAccount()
        val done = ArrayList<AccountKey?>()
        val unused = ArrayList<Account>()
        val page = PageSignIn({ it.name }, onUnused = { unused += it }) { _, key -> done += key }
        assertEquals(PageAnswer("passphrase"), page.answer(PageRequest(address, token = "t")))
        // The first answer got lost and the page sent the same again.
        assertEquals(PageAnswer("passphrase"), page.answer(PageRequest(address, token = "t")))
        assertEquals(PageAnswer("passphrase", "PASSPHRASE"), page.answer(PageRequest(passphrase = "grüne Birnen")))
        assertTrue(done.isEmpty())
        repeat(2) { assertEquals(PageAnswer("done"), page.answer(PageRequest(passphrase = "grüne Äpfel"))) }
        assertTrue(accountKey.contentEquals(done.single()!!.bytes))
        page.close()
        assertTrue(unused.isEmpty())
        assertTrue(requests.none { "pfel" in it })
    }

    @Test
    fun `the passphrase can wait, and leaving the page gives the access back`() = runBlocking {
        val address = encryptedAccount()
        val done = ArrayList<AccountKey?>()
        val unused = ArrayList<Account>()
        fun page(unlock: Account? = null) = PageSignIn({ it.name }, unlock, { unused += it }) { _, key -> done += key }
        val later = page()
        later.answer(PageRequest(address, token = "t"))
        assertEquals(PageAnswer("done"), later.answer(PageRequest(skip = true)))
        assertEquals(listOf(null), done)
        assertTrue(unused.isEmpty())

        val left = page()
        left.answer(PageRequest(address, token = "t"))
        repeat(2) { left.close() }
        val account = unused.single()

        // Only to unlock: the account stays, whatever happens.
        val unlock = page(account)
        assertEquals("passphrase", unlock.answer(PageRequest(skip = true)).state)
        assertEquals("passphrase", unlock.answer(PageRequest(passphrase = "x")).state)
        unlock.close()
        assertEquals(1, unused.size)
        page(account).answer(PageRequest(passphrase = "grüne Äpfel"))
        assertEquals(5L, done.last()?.since)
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
        val account = (signIn(url, "demo@example.com", "opentodowear-demo") as SignInStep.Done).account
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
