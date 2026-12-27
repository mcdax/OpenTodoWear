package de.mcdax.opentodowear

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI

class PhoneServerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var now = 0L
    private val asked = ArrayList<PageRequest>()
    private val dialogue = Dialogue(scope, LOCAL_SID, { now }) { asked += it; PageAnswer(if (it.code.isEmpty()) "code" else "done") }
    private val phone = FakePhone(dialogue.key, LOCAL_SID)
    private val page = File("src/main/assets/signin")
    private val server = PhoneServer(InetAddress.getByName("127.0.0.1"), dialogue) { File(page, it).readBytes() }
    private val serving = scope.launch { server.serve() }

    @After
    fun stop() = scope.cancel()

    private class Reply(val status: Int, val body: ByteArray, val headers: Map<String?, List<String>>)

    private fun call(path: String, body: ByteArray? = null): Reply {
        val c = URI(server.url.trimEnd('/') + path).toURL().openConnection() as HttpURLConnection
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body) }
        }
        val status = c.responseCode
        return Reply(status, (if (status < 400) c.inputStream else c.errorStream)?.readBytes() ?: ByteArray(0), c.headerFields)
    }
    private fun round(n: Int, body: ByteArray? = null) = call("/v1/sessions/local/rounds/$n", body)
    private fun answer(n: Int): PageAnswer {
        repeat(200) {
            val reply = round(n)
            if (reply.status == 200) return phone.read(n, reply.body)
            assertEquals(202, reply.status)
            Thread.sleep(10)
        }
        error("no answer")
    }

    @Test
    fun `serves the page and nothing else`() {
        assertEquals("every file of the page", PAGE_FILES.keys, page.list()!!.toSet())
        for ((name, type) in PAGE_FILES) {
            val reply = call("/$name")
            assertEquals(200, reply.status)
            assertEquals(listOf(type), reply.headers["Content-Type"])
            assertArrayEquals(File(page, name).readBytes(), reply.body)
        }
        val start = call("/?x=1")
        assertArrayEquals(File(page, "index.html").readBytes(), start.body)
        assertEquals(listOf("no-store"), start.headers["Cache-Control"])
        assertTrue(start.headers["Content-Security-Policy"]!!.single().startsWith("default-src 'none'"))
        for (path in listOf("/favicon.ico", "/../AndroidManifest.xml", "/%2e%2e/x", "/v1/sessions/local/rounds/0", "/v1/sessions/local/rounds/13", "/v1/sessions/other/rounds/1")) {
            assertEquals(path, 404, call(path).status)
        }
    }

    @Test
    fun `carries a conversation`() {
        assertEquals(204, round(1).status)
        assertEquals(409, round(2).status)
        assertEquals(400, round(1, ByteArray(10)).status)
        assertEquals(403, round(1, ByteArray(ENVELOPE_BYTES)).status)
        val question = phone.question(1, PageRequest(password = "secret"))
        assertEquals(202, round(1, question).status)
        assertEquals("sent again after a lost answer", 202, round(1, question).status)
        assertEquals(PageAnswer("code"), answer(1))
        assertEquals("somebody else with the code", 409, round(1, FakePhone(dialogue.key, LOCAL_SID, "two").question(1)).status)
        assertTrue(!dialogue.delivered.isCompleted)
        assertEquals(202, round(2, phone.question(2, PageRequest(code = "1"))).status)
        assertEquals(PageAnswer("done"), answer(2))
        repeat(100) { if (!dialogue.delivered.isCompleted) Thread.sleep(10) }
        assertTrue(dialogue.delivered.isCompleted)
        assertEquals("the last answer can be fetched again", PageAnswer("done"), answer(2))
        assertEquals(410, round(3, phone.question(3)).status)
        assertEquals(2, asked.size)
    }

    @Test
    fun `says that the code is too old or no longer valid`() {
        now = DIALOGUE_MS
        assertEquals(404, round(1).status)
        assertEquals(404, round(1, phone.question(1)).status)
        dialogue.close()
        assertEquals(410, round(1).status)
        assertEquals(410, round(1, phone.question(1)).status)
    }

    @Test
    fun `strangers with broken requests do not stop it, and it ends with its scope`() {
        val port = URI(server.url).port
        Socket("127.0.0.1", port).use { it.getOutputStream().write("nonsense\r\n\r\n".encodeToByteArray()) }
        Socket("127.0.0.1", port).use { it.getOutputStream().write("GET /".encodeToByteArray()) }
        Socket("127.0.0.1", port).use { s -> runCatching { repeat(20) { s.getOutputStream().write(ByteArray(1024) { 'a'.code.toByte() }) } } }
        assertEquals(200, call("/").status)
        serving.cancel()
        repeat(100) { if (serving.isActive || !serving.isCompleted) Thread.sleep(10) }
        assertThrows(IOException::class.java) { call("/") }
    }
}
