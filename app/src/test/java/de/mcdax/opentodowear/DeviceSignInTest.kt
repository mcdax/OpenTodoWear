package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors

/** Signing in on the server's page, against a server that plays OpenTodo and the person who approves there. */
class DeviceSignInTest {
    private val calls = Collections.synchronizedList(ArrayList<String>())
    private val bodies = Collections.synchronizedList(ArrayList<String>())

    @Volatile private var health = """{"status":"ok","device_sign_in":true}"""
    @Volatile private var status = """{"oidc":{"enabled":true,"displayName":"Authentik","ssoOnly":false}}"""
    @Volatile private var page: String? = null
    @Volatile private var encrypted = false
    @Volatile private var user = "u1"
    @Volatile private var scope = "full"
    @Volatile private var workspaces = "null"
    @Volatile private var begin: (HttpExchange) -> Unit = { x ->
        x.answer(200, """{"device_code":"secret","user_code":"WDJB-MJHT","verification_uri_complete":"${page ?: "$address/device?code=WDJB-MJHT"}","expires_in":600,"interval":5}""")
    }

    /** What the server says about the approval, one after the other; then it is approved. */
    private val polls = Collections.synchronizedList(ArrayList<(HttpExchange) -> Unit>())
    @Volatile private var approved = true
    private val troubles = Collections.synchronizedList(ArrayList<(HttpExchange) -> Unit>())

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/api/v1/") { x ->
            val path = x.requestURI.path.removePrefix("/api/v1/")
            calls += path
            bodies += x.requestBody.readBytes().decodeToString()
            when (path) {
                "health" -> x.answer(200, health)
                "auth/status" -> x.answer(200, status)
                "device/sign-in" -> begin(x)
                "device/token" -> when {
                    polls.isNotEmpty() -> polls.removeAt(0)(x)
                    !approved -> x.refuse(400, "authorization_pending")
                    else -> approve(x)
                }
                "me" -> if (troubles.isNotEmpty()) troubles.removeAt(0)(x) else {
                    x.answer(200, """{"user":{"id":"$user","name":"Anna"},"auth":{"scope":"$scope"},"encryption":{"enabled":$encrypted}}""")
                }
                "device/sign-out" -> { x.sendResponseHeaders(204, -1); x.close() }
                else -> x.answer(200, "{}")
            }
        }
        start()
    }
    private val address = "http://127.0.0.1:${server.address.port}"
    private val url = serverAddress(address).getOrThrow()

    private fun approve(x: HttpExchange) =
        x.answer(200, """{"access_token":"a1","refresh_token":"r1","expires_in":3600,"scope":"$scope","workspaces":$workspaces}""")

    private fun HttpExchange.answer(status: Int, body: String) {
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, 0)
        responseBody.use { it.write(body.toByteArray()) }
    }

    private fun HttpExchange.refuse(status: Int, code: String, after: Int? = null) {
        if (after != null) responseHeaders.add("Retry-After", "$after")
        answer(status, """{"error":{"code":"$code","message":"no"}}""")
    }

    private var clock = 0L
    private val pauses = ArrayList<Long>()
    private val created = Collections.synchronizedList(ArrayList<Account>())
    private val unused = Collections.synchronizedList(ArrayList<Account>())
    private val running = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun stop() {
        running.cancel()
        server.stop(0)
        threads.shutdownNow()
    }

    private suspend fun code() = deviceCode(url, { clock }) { pauses += it; clock += it }
    private fun <T> run(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(20_000, block) }
    private fun failing(block: suspend () -> Unit): SignInError =
        signInError(assertThrows(Exception::class.java) { run { block() } })

    // What the server can do

    @Test
    fun `finds out how one can sign in`() = run {
        assertEquals(Ways(url, browser = true, sso = "Authentik", password = true), waysOf(url))
        status = """{"oidc":{"enabled":true,"displayName":"","ssoOnly":true}}"""
        assertEquals(Ways(url, browser = true, sso = "SSO", password = false), waysOf(url))
        // What is switched off does not count.
        status = """{"oidc":{"enabled":false,"displayName":"Authentik","ssoOnly":true}}"""
        assertEquals(Ways(url, browser = true, sso = null, password = true), waysOf(url))
        // OpenTodo 1.32 knows nothing of all this.
        health = """{"status":"ok"}"""
        status = "{}"
        assertEquals(Ways(url, browser = false, sso = null, password = true), waysOf(url))
        assertEquals(setOf("health", "auth/status"), calls.toSet())
    }

    @Test
    fun `something else than OpenTodo is no server`() {
        health = "[]"
        assertEquals(SignInError.NOT_OPENTODO, failing { waysOf(url) })
    }

    // The code

    @Test
    fun `asks for all access and shows the page of the server`() = run {
        page = "https://login.example/device?code=WDJB-MJHT"
        val code = code()
        assertEquals("WDJB-MJHT" to page, code.code to code.page)
        assertEquals(600_000, code.until)
        assertTrue(bodies.single(), """"scope":"full"""" in bodies.single())
    }

    @Test
    fun `never sends anybody to a page without encryption on the internet`() {
        for (wrong in listOf("http://todo.example/device?code=X", "javascript:alert(1)", "")) {
            page = wrong
            assertEquals(wrong, if (wrong.startsWith("http:")) SignInError.INSECURE else SignInError.NOT_OPENTODO, failing { code() })
        }
    }

    @Test
    fun `a demo has no sign-in for devices`() {
        begin = { it.refuse(403, "demo_restricted") }
        assertEquals(SignInError.DEMO, failing { code() })
    }

    // Until it is approved

    @Test
    fun `waits as long as the server wants`() = run {
        polls += { x -> x.refuse(400, "authorization_pending") }
        polls += { x -> x.refuse(400, "slow_down") }
        polls += { x -> x.refuse(400, "authorization_pending") }
        polls += { x -> x.refuse(429, "rate_limited", after = 30) }
        polls += { x -> x.refuse(503, "internal") }
        // No answer, however often OkHttp tries again by itself, until the next turn.
        polls += object : (HttpExchange) -> Unit {
            override fun invoke(x: HttpExchange) = if (pauses.size > 6) approve(x) else { polls.add(0, this); x.close() }
        }
        val account = code().signIn { created += it }
        assertEquals(listOf(5_000L, 5_000L, 10_000L, 10_000L, 30_000L, 10_000L, 10_000L), pauses)
        assertEquals(listOf("a1", "r1", "u1", "Anna"), account.run { listOf(token, refresh, userId, email) })
        assertTrue(account.expiresAt > System.currentTimeMillis() + 3_500_000)
        assertFalse("device/sign-out" in calls)
    }

    @Test
    fun `a no, an old code and a used one end it`() {
        for ((code, error) in listOf(
            "access_denied" to SignInError.REFUSED, "expired_token" to SignInError.EXPIRED, "invalid_grant" to SignInError.EXPIRED,
        )) {
            polls += { x -> x.refuse(400, code) }
            assertEquals(code, error, failing { code().signIn { created += it } })
        }
        polls += { x -> x.refuse(403, "demo_restricted") }
        assertEquals(SignInError.DEMO, failing { code().signIn { created += it } })
        assertTrue(created.isEmpty())
    }

    @Test
    fun `nobody waits longer than the code lives`() {
        approved = false
        assertEquals(SignInError.EXPIRED, failing { code().signIn { created += it } })
        assertEquals(600_000, clock)
    }

    // The access

    @Test
    fun `the access is known before its first use`() {
        run { code().signIn { created += it; assertFalse("me" in calls) } }
        assertEquals("r1", created.single().refresh)
        calls.clear()
        assertThrows(NotStored::class.java) { run { code().signIn { throw IOException("no space left") } } }
        assertFalse("not used", "me" in calls)
        assertEquals("and ended", "device/sign-out", calls.last())
        assertTrue(bodies.last(), """"refresh_token":"r1"""" in bodies.last())
    }

    @Test
    fun `less than all access is given back`() {
        scope = "read"
        assertEquals(SignInError.LIMITED, failing { code().signIn { created += it } })
        scope = "full"
        workspaces = """["w1"]"""
        assertEquals(SignInError.LIMITED, failing { code().signIn { created += it } })
        assertEquals(2, calls.count { it == "device/sign-out" })
    }

    @Test
    fun `a connection that is gone right after the approval does not cost it`() = run {
        troubles += { x -> x.close() }
        troubles += { x -> x.refuse(502, "internal") }
        assertEquals("u1", code().signIn { created += it }.userId)
        assertFalse("device/sign-out" in calls)
    }

    @Test
    fun `access that comes when nobody waits any more is ended`() = run {
        val asked = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        polls += { x ->
            asked.complete(Unit)
            runBlocking { leave.await() }
            approve(x)
        }
        val code = code()
        val job = launch(Dispatchers.Default) { code.signIn { created += it } }
        asked.await()
        val end = launch { job.cancelAndJoin() }
        leave.complete(Unit)
        end.join()
        assertEquals("device/sign-out", calls.last())
    }

    @Test
    fun `an account that is not wanted is reported`() = run {
        assertNull(code().signIn({ created += it }, { unused += it }) { false })
        assertEquals("r1", unused.single().refresh)
    }

    // Again on a server that is known

    private val old = Account(url, "Anna", "a0", "device-0", "u1", refresh = "r0", expiresAt = 1)
    private val finished = ArrayList<Account>()
    private fun again(known: Account = old) = SignInAgain(known, { created += it }, { unused += it }, { code() }) { finished += it }

    @Test
    fun `the same account is not asked about`() = run {
        val again = again()
        again.run()
        assertEquals(SignInAgain.State.Done, again.state.value)
        assertEquals("r1", finished.single().refresh)
    }

    @Test
    fun `another account is asked about`() = run {
        user = "u2"
        for (yes in listOf(false, true)) {
            val again = again()
            val job = launch { again.run() }
            val question = again.question.filterNotNull().first()
            assertEquals(Who("Anna", address), question.who)
            assertEquals(SignInAgain.State.Code("WDJB-MJHT", "$address/device?code=WDJB-MJHT"), again.state.value)
            question.answer.complete(yes)
            job.join()
            assertEquals(if (yes) SignInAgain.State.Done else SignInAgain.State.Stopped(null), again.state.value)
            assertNull(again.question.value)
        }
        assertEquals(1, unused.size)
        assertEquals("u2", finished.single().userId)
    }

    @Test
    fun `says why it stopped, and that an older server has no page for it`() = run {
        scope = "read"
        again().run { run(); assertEquals(SignInAgain.State.Stopped(SignInError.LIMITED), state.value) }
        health = "{}"
        again().run { run(); assertEquals(SignInAgain.State.Other, state.value) }
        assertTrue(finished.isEmpty())
    }

    // From the phone

    private val confirmed = Collections.synchronizedList(ArrayList<Who>())
    private var confirms = true

    private fun phone(holdMs: Long = 10_000) = PageSignIn(
        running, { it.name }, confirm = { confirmed += it; confirms }, onCreated = { created += it }, onUnused = { unused += it },
        device = { deviceCode(it, { 0 }) { delay(10) } }, holdMs = holdMs, finish = { account, _ -> finished += account; false },
    )
    private val ask = PageRequest(ways = true, server = address)
    private val offered get() = PageAnswer(
        "browser", server = address, sso = "Authentik", url = "$address/device?code=WDJB-MJHT", code = "WDJB-MJHT", browser = true, password = true,
    )

    @Test
    fun `the phone gets the page of the server, and the watch asks who it is`() = run {
        approved = false
        val steps = phone()
        assertEquals(PageAnswer("server"), steps.answer(PageRequest(ways = true)))
        assertEquals(offered, steps.answer(ask))
        assertEquals("WDJB-MJHT", steps.comparing.value)
        assertTrue(confirmed.isEmpty())
        val end = async { steps.answer(PageRequest(wait = true)) }
        approved = true
        assertEquals(PageAnswer("done"), end.await())
        assertEquals(listOf(Who("Anna", address)), confirmed)
        assertNull(steps.comparing.value)
        assertEquals("r1", finished.single().refresh)
        steps.close()
        assertTrue(unused.isEmpty())
    }

    @Test
    fun `no on the watch ends the access`() = run {
        confirms = false
        val steps = phone()
        steps.answer(ask)
        assertEquals(PageAnswer("denied"), steps.answer(PageRequest(wait = true)))
        assertEquals("r1", unused.single().refresh)
        assertTrue(finished.isEmpty())
    }

    @Test
    fun `it ends without the phone, which hears of it later`() = run {
        val steps = phone()
        steps.answer(ask)
        assertEquals(PageAnswer("done"), steps.settled.await())
        // Whatever it asks: it is over.
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(ways = true)))
        assertEquals(1, finished.size)
    }

    @Test
    fun `tells the phone why it came to nothing`() = run {
        scope = "read"
        var steps = phone()
        steps.answer(ask)
        assertEquals(PageAnswer("limited", "LIMITED"), steps.answer(PageRequest(wait = true)))
        for ((code, state) in listOf("access_denied" to PageAnswer("refused", "REFUSED"), "expired_token" to PageAnswer("expired", "EXPIRED"))) {
            polls += { x -> x.refuse(400, code) }
            steps = phone()
            steps.answer(ask)
            assertEquals(state, steps.answer(PageRequest(wait = true)))
        }
        assertTrue(confirmed.isEmpty())
    }

    @Test
    fun `a page that waits hears in time that it goes on`() = run {
        approved = false
        val steps = phone(holdMs = 50)
        steps.answer(ask)
        repeat(3) { assertEquals(offered, steps.answer(PageRequest(wait = true))) }
        assertEquals("the same code all the time", 1, calls.count { it == "device/sign-in" })
        // A page that was loaded again knows nothing any more.
        assertEquals(offered, steps.answer(PageRequest(ways = true)))
        assertEquals(1, calls.count { it == "device/sign-in" })
    }

    @Test
    fun `another way ends the one in the browser`() = run {
        approved = false
        val steps = phone()
        steps.answer(ask)
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(server = address, token = "otd_mine")))
        assertNull(steps.comparing.value)
        assertEquals("otd_mine", finished.single().token)
        calls.clear()
        delay(100)
        assertFalse("device/token" in calls)
    }

    @Test
    fun `the passphrase comes after the browser`() = run {
        encrypted = true
        val steps = phone()
        steps.answer(ask)
        assertEquals(PageAnswer("passphrase"), steps.answer(PageRequest(wait = true)))
        assertFalse(steps.settled.isCompleted)
        assertTrue(finished.isEmpty())
        assertEquals(PageAnswer("done"), steps.answer(PageRequest(skip = true)))
        assertEquals(1, finished.size)
    }

    @Test
    fun `the password comes first without single sign-on, and is all an older server has`() = run {
        status = "{}"
        val steps = phone()
        assertEquals(PageAnswer("account", server = address, browser = true, password = true), steps.answer(ask))
        assertFalse("no code nobody wanted", "device/sign-in" in calls)
        assertEquals(offered.copy(sso = ""), steps.answer(PageRequest(browser = true)))
        health = "{}"
        assertEquals(PageAnswer("account", server = address, browser = false, password = true), phone().answer(ask))
    }

    @Test
    fun `a server that cannot begin leaves the other ways`() = run {
        begin = { it.refuse(429, "rate_limited") }
        status = """{"oidc":{"enabled":true,"displayName":"Authentik","ssoOnly":true}}"""
        assertEquals(PageAnswer("account", "LOCKED", server = address, browser = true, password = false), phone().answer(ask))
    }

    @Test
    fun `a phone that goes away ends what is open`() = run {
        approved = false
        val steps = phone()
        steps.answer(ask)
        steps.close()
        delay(100)
        calls.clear()
        delay(100)
        assertTrue("$calls", calls.isEmpty())
        assertNull(steps.comparing.value)
    }
}
