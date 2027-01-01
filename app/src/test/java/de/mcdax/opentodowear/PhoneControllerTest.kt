package de.mcdax.opentodowear

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Base64

/** From the code to the end over both ways. The account is unlocked against a server without encryption, which needs no request. */
class PhoneControllerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fake = FakeRelay()
    private val dead = Relay('d', "http://127.0.0.1:1", "https://dead.example/")
    @Volatile private var now = 0L
    private var address: InetAddress? = InetAddress.getByName("127.0.0.1")
    private val confirmed = ArrayList<Who>()
    private val servers = ArrayList<HttpServer>()

    private fun controller(vararg relays: Relay = arrayOf(fake.relay)) = PhoneController(
        scope, relays.toList(), unlock = false, language = "en", now = { now },
        signIn = { confirm, valid ->
            PageSignIn(scope, { it.name }, confirm = { confirmed += it; confirm(it) }, valid = valid, device = { deviceCode(it, { 0 }) { delay(20) } }, finish = { _, _ -> false })
        },
        wifi = { it(address) }, file = { ByteArray(0) },
        times = PhoneController.Times(reach = 1_500, pause = 50, leave = 200, deliver = 2_000, linger = 1_000),
    )

    @After
    fun stop() {
        scope.cancel()
        fake.close()
        servers.forEach { it.stop(0) }
    }

    private fun wait(block: suspend () -> Unit) = runBlocking { withTimeout(10_000) { block() } }
    private suspend inline fun <reified T : PhoneState> PhoneController.reach(): T = state.filterIsInstance<T>().first()
    private suspend fun PhoneController.stopped() = reach<PhoneState.Stopped>().why

    /** The phone that has scanned the code of the internet way: relay id, session, key. */
    private fun scan(code: PhoneState.Code): FakePhone {
        val (page, fragment) = code.url.split('#')
        assertEquals("https://page.example/", page)
        assertEquals(45, fragment.length)
        return FakePhone(Base64.getUrlDecoder().decode(fragment.substring(23)), fragment.substring(1, 23))
    }

    /** Is asked about on the watch, but not sent anywhere. */
    private val somebody = PageRequest(server = "http://127.0.0.1:1", email = "a@b.example", password = "secret")

    @Test
    fun `over the internet, with the question on the watch`() = wait {
        val controller = controller()
        controller.enter()
        val code = controller.reach<PhoneState.Code>()
        assertEquals(Way.INTERNET, code.way)
        assertNull(controller.question.value)
        fake.ask(1, scan(code).question(1, somebody))
        controller.reach<PhoneState.OnPhone>()
        val question = controller.question.filterNotNull().first()
        assertEquals(Who("a@b.example", "http://127.0.0.1:1"), question.who)
        question.answer.complete(true)
        // Nobody answers there; the phone can go on.
        assertEquals(PageAnswer("error", "OFFLINE"), scan(code).read(1, fake.answer().envelope))
        assertNull(controller.question.value)
        assertEquals(PhoneState.OnPhone, controller.state.value)
    }

    @Test
    fun `no on the watch ends it for the phone, too`() = wait {
        val controller = controller()
        controller.enter()
        val code = controller.reach<PhoneState.Code>()
        fake.ask(1, scan(code).question(1, somebody))
        controller.question.filterNotNull().first().answer.complete(false)
        assertEquals(Stop.DENIED, controller.stopped())
        fake.answer().run {
            assertTrue(last)
            assertEquals(PageAnswer("denied"), scan(code).read(1, envelope))
        }
    }

    @Test
    fun `takes the next relay and its page when one is away`() = wait {
        val controller = controller(dead, fake.relay)
        controller.enter()
        val url = controller.reach<PhoneState.Code>().url
        assertTrue(url, url.startsWith("https://page.example/#t"))
    }

    @Test
    fun `offers a choice when no relay answers, and the Wi-Fi works without one`() = wait {
        val controller = controller(dead)
        controller.enter()
        assertEquals(Stop.NO_RELAY, controller.stopped())
        controller.start(Way.WIFI)
        val code = controller.reach<PhoneState.Code>()
        assertEquals(Way.WIFI, code.way)
        val (base, key) = code.url.split('#')
        val phone = FakePhone(Base64.getUrlDecoder().decode(key), LOCAL_SID)
        fun round(body: ByteArray? = null) = (URI("${base}v1/sessions/local/rounds/1").toURL().openConnection() as HttpURLConnection).run {
            if (body != null) { doOutput = true; outputStream.use { it.write(body) } }
            responseCode to if (responseCode == 200) inputStream.readBytes() else null
        }
        assertEquals(202, round(phone.question(1, somebody)).first)
        controller.question.filterNotNull().first().answer.complete(false)
        assertEquals(Stop.DENIED, controller.stopped())
        // The phone still gets to know.
        assertEquals(PageAnswer("denied"), phone.read(1, round().second!!))
        // And once more, should that have been lost.
        delay(500)
        assertEquals(200, round().first)
    }

    @Test
    fun `in the Wi-Fi the last answer stays longer than the page waits for it`() {
        val waits = Regex("""AbortSignal\.timeout\(([0-9_]+)\)""").find(File("src/main/assets/signin/phone.js").readText())!!.groupValues[1]
        assertTrue(PhoneController.Times().linger > waits.replace("_", "").toLong() + 1_000)
    }

    @Test
    fun `a relay that never says it is ready counts as away`() = wait {
        fake.silent = true
        val controller = controller()
        controller.enter()
        assertEquals(Stop.NO_RELAY, controller.stopped())
    }

    @Test
    fun `says when there is no Wi-Fi`() = wait {
        address = null
        val controller = controller()
        controller.start(Way.WIFI)
        assertEquals(Stop.NO_WIFI, controller.stopped())
    }

    @Test
    fun `an address that is gone again is no Wi-Fi either`() = wait {
        // From a range for documentation: never one of this device.
        address = InetAddress.getByName("192.0.2.1")
        val controller = controller()
        controller.start(Way.WIFI)
        assertEquals(Stop.NO_WIFI, controller.stopped())
    }

    @Test
    fun `a code works for ten minutes`() = wait {
        for (way in Way.entries) {
            val controller = controller()
            controller.start(way)
            controller.reach<PhoneState.Code>()
            now += DIALOGUE_MS
            assertEquals(Stop.EXPIRED, controller.stopped())
        }
    }

    @Test
    fun `yes on the watch comes too late for a code that is too old`() = wait {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { opentodo ->
            val controller = controller()
            controller.enter()
            val code = controller.reach<PhoneState.Code>()
            fake.ask(1, scan(code).question(1, somebody.copy(server = "http://127.0.0.1:${opentodo.localPort}")))
            val question = controller.question.filterNotNull().first()
            now += DIALOGUE_MS
            question.answer.complete(true)
            assertEquals(Stop.EXPIRED, controller.stopped())
            opentodo.soTimeout = 300
            assertThrows("nothing was sent", SocketTimeoutException::class.java) { opentodo.accept() }
        }
    }

    @Test
    fun `a new code ends the one before`() = wait {
        val controller = controller()
        controller.enter()
        val first = controller.reach<PhoneState.Code>()
        controller.start(Way.INTERNET)
        val second = controller.state.filterIsInstance<PhoneState.Code>().first { it != first }
        assertNotEquals(first.url, second.url)
        assertEquals("cancel", fake.text())
        assertNotEquals(fake.connect().sid, fake.connect().sid)
    }

    @Test
    fun `a screen that comes back finds the same code, one that stays away ends it`() = wait {
        val controller = controller()
        controller.enter()
        val code = controller.reach<PhoneState.Code>()
        controller.leave()
        delay(50)
        controller.enter()
        delay(400)
        assertEquals(code, controller.state.value)
        assertEquals(1, fake.connects.size)
        controller.leave()
        assertEquals("cancel", fake.text())
        controller.enter()
        assertNotEquals(code, controller.state.filterIsInstance<PhoneState.Code>().first { it != code })
    }

    @Test
    fun `a lowered wrist does not cost the code`() = wait {
        val controller = controller()
        controller.enter()
        val code = controller.reach<PhoneState.Code>()
        fake.connect()
        controller.show(false)
        delay(400)
        controller.show(true)
        assertEquals("resume", fake.connect().mode)
        fake.ask(1, scan(code).question(1, somebody))
        controller.question.filterNotNull().first()
        assertEquals(code.way, Way.INTERNET)
    }

    /** OpenTodo with single sign-on. [approval]: what it says to somebody who asks whether it is approved. */
    private fun opentodo(approval: () -> Pair<Int, String>) = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        val answers = mapOf<String, () -> Pair<Int, String>>(
            "health" to { 200 to """{"device_sign_in":true}""" },
            "auth/status" to { 200 to """{"oidc":{"enabled":true,"displayName":"Authentik"}}""" },
            "device/sign-in" to { 200 to """{"device_code":"d","user_code":"WDJB-MJHT","verification_uri_complete":"https://todo.example/device"}""" },
            "device/token" to approval,
            "me" to { 200 to """{"user":{"id":"u1","name":"Anna"},"auth":{"scope":"full"}}""" },
        )
        createContext("/api/v1/") { x ->
            val (status, body) = answers[x.requestURI.path.removePrefix("/api/v1/")]?.invoke() ?: (200 to "{}")
            x.sendResponseHeaders(status, 0)
            x.responseBody.use { it.write(body.toByteArray()) }
        }
        start()
        servers += this
    }.let { "http://127.0.0.1:${it.address.port}" }

    private fun pair(scope: String) = 200 to """{"access_token":"a","refresh_token":"r","expires_in":3600,"scope":"$scope"}"""
    private val pending = 400 to """{"error":{"code":"authorization_pending","message":""}}"""

    @Test
    fun `shows the code to compare until it is approved, and ends without the phone`() = wait {
        var approval = pending
        val server = opentodo { approval }
        val controller = controller()
        controller.enter()
        val code = controller.reach<PhoneState.Code>()
        fake.ask(1, scan(code).question(1, PageRequest(ways = true, server = server)))
        assertEquals("WDJB-MJHT", controller.reach<PhoneState.Compare>().code)
        assertEquals("WDJB-MJHT", scan(code).read(1, fake.answer().envelope).code)
        assertNull("nobody has approved it", controller.question.value)
        approval = pair("full")
        val question = controller.question.filterNotNull().first()
        assertEquals(Who("Anna", server), question.who)
        question.answer.complete(true)
        controller.reach<PhoneState.Done>()
        // The phone was busy with the server's page; it still gets to know.
        fake.ask(2, scan(code).question(2, PageRequest(wait = true)))
        assertEquals(PageAnswer("done"), scan(code).read(2, fake.answer().envelope))
    }

    @Test
    fun `says when less than all access was given`() = wait {
        val server = opentodo { pair("read") }
        val controller = controller()
        controller.enter()
        fake.ask(1, scan(controller.reach<PhoneState.Code>()).question(1, PageRequest(ways = true, server = server)))
        assertEquals(Stop.LIMITED, controller.stopped())
        assertTrue(confirmed.isEmpty())
    }
}
