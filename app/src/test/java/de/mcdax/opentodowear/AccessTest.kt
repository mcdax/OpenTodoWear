package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** The access of a device, against a server that exchanges it as OpenTodo does. */
class AccessTest {
    private val asked = ArrayList<String>()
    private var access = "a1"
    private var refresh = "r1"
    private var made = 1

    /** What `device/token` does instead of its work, one after the other. */
    private val instead = ArrayDeque<(HttpExchange) -> Unit>()
    private var whileAsked: () -> Unit = {}

    private val threads = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/api/v1/device/token") { x -> synchronized(asked) { exchange(x) } }
        createContext("/api/v1/projects") { x ->
            val token = x.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
            val valid = synchronized(asked) { asked += token; token == access }
            if (valid) x.answer(200, """{"projects":[]}""") else x.refuse(401, "unauthorized")
        }
        start()
    }

    private fun exchange(x: HttpExchange) {
        val body = x.requestBody.readBytes().decodeToString()
        val used = Regex(""""refresh_token":"(r\d+)"""").find(body)!!.groupValues[1]
        asked += used
        whileAsked()
        instead.removeFirstOrNull()?.let { return it(x) }
        if (used != refresh) return x.refuse(400, "invalid_grant")
        give()
        x.answer(200, """{"access_token":"$access","refresh_token":"$refresh","expires_in":3600,"scope":"full","workspaces":null}""")
    }

    private fun give() {
        made++
        access = "a$made"
        refresh = "r$made"
    }

    private fun HttpExchange.answer(status: Int, body: String) {
        sendResponseHeaders(status, 0)
        responseBody.use { it.write(body.toByteArray()) }
    }

    private fun HttpExchange.refuse(status: Int, code: String) = answer(status, """{"error":{"code":"$code","message":"no"}}""")

    private var clock = 1_000_000L
    private val saved = ArrayList<Account>()
    private var full = false
    private val address = "http://127.0.0.1:${server.address.port}/".toHttpUrl()

    /** Ends in an hour. */
    private val device = Account(address, "Anna", "a1", "device-1", "u1", refresh = "r1", expiresAt = clock + 3_600_000)
    private fun of(account: Account) = Access(
        account, { if (full) throw IOException("full") else synchronized(saved) { saved += it } }, { clock }, listOf(0, 1, 1),
    )

    @After fun stop() {
        server.stop(0)
        threads.shutdownNow()
    }

    private fun signedOut(block: suspend () -> Unit) =
        assertTrue(assertThrows(ApiError::class.java) { runBlocking { block() } }.signedOut)

    @Test
    fun `access is renewed shortly before it ends, and not earlier`() = runBlocking {
        val mine = of(device)
        val api = Api(mine)
        api.projects()
        clock += 3_500_000
        api.projects()
        assertEquals(listOf("a1", "a1"), asked)
        clock += 50_000
        api.projects()
        assertEquals(listOf("a1", "a1", "r1", "a2"), asked)
        assertEquals(device.copy(token = "a2", refresh = "r2", expiresAt = clock + 3_600_000), mine.account)
        assertEquals(listOf(mine.account), saved)
    }

    @Test
    fun `a new pair is stored before it is used`() = runBlocking {
        val mine = of(device.copy(expiresAt = 0))
        full = true
        assertThrows(IOException::class.java) { runBlocking { Api(mine).projects() } }
        assertEquals("the new access must not be used", listOf("r1"), asked)
        assertEquals("r1", mine.account.refresh)
        // The server takes the same request again as long as the new access was not used.
        full = false
        refresh = "r1"
        Api(mine).projects()
        assertEquals(listOf("r1", "r1", "a3"), asked)
        assertEquals("r3", saved.single().refresh)
    }

    @Test
    fun `many refused requests renew the access once`() = runBlocking {
        val mine = of(device)
        access = "elsewhere"
        val api = Api(mine)
        withTimeout(20_000) { List(20) { async(Dispatchers.IO) { api.projects() } }.awaitAll() }
        assertEquals(1, asked.count { it.startsWith("r") })
        assertEquals("r2", mine.account.refresh)
        assertEquals(1, saved.size)
    }

    @Test
    fun `a lost answer is asked for again with the same refresh token`() = runBlocking {
        // The server has exchanged it, but nobody heard of it; the same request then gets another pair.
        repeat(2) { instead += { x -> give(); refresh = "r1"; x.close() } }
        val mine = of(device.copy(expiresAt = 0))
        Api(mine).projects()
        assertEquals("r1", asked.dropLast(1).distinct().single())
        assertEquals(access, asked.last())
        assertEquals(refresh, saved.single().refresh)
    }

    @Test
    fun `without a connection nobody is signed out, and the next request goes on`() {
        repeat(20) { instead += { x -> x.close() } }
        val mine = of(device.copy(expiresAt = 0))
        assertThrows(IOException::class.java) { runBlocking { Api(mine).projects() } }
        instead.clear()
        runBlocking { Api(mine).projects() }
        assertEquals("r2", mine.account.refresh)
    }

    @Test
    fun `only a refused refresh token ends the sign-in`() {
        val mine = of(device.copy(expiresAt = 0))
        for ((status, code) in listOf(500 to "internal", 503 to "internal", 429 to "rate_limited")) {
            instead += { x -> x.refuse(status, code) }
            val e = assertThrows(ApiError::class.java) { runBlocking { Api(mine).projects() } }
            assertFalse(code, e.signedOut)
            assertTrue(code, e.temporary)
        }
        refresh = "gone"
        signedOut { Api(mine).projects() }
        assertEquals("what was stored stays", "r1", mine.account.refresh)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `an exchange goes on when nobody waits for it any more`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        whileAsked = { started.complete(Unit); runBlocking { leave.await() } }
        val mine = of(device.copy(expiresAt = 0))
        val job = launch(Dispatchers.IO) { Api(mine).projects() }
        started.await()
        val end = launch { job.cancelAndJoin() }
        leave.complete(Unit)
        end.join()
        assertEquals("r2", saved.single().refresh)
        assertEquals("a2", mine.account.token)
    }

    @Test
    fun `a token that lasts is never exchanged`() {
        access = "elsewhere"
        signedOut { Api(of(device.copy(refresh = "", expiresAt = 0))).projects() }
        assertEquals(listOf("a1"), asked)
    }
}
