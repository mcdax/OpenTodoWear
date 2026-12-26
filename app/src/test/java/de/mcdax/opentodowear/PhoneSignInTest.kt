package de.mcdax.opentodowear

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.util.Base64

class PhoneSignInTest {
    private fun post(url: String, body: ByteArray): Pair<Int, String> {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.doOutput = true
        c.outputStream.use { it.write(body) }
        val status = c.responseCode
        return status to (if (status == 200) c.inputStream else c.errorStream)?.readBytes()?.decodeToString().orEmpty()
    }

    @Test
    fun `only who has the key from the QR code gets an answer`() = runBlocking {
        val seen = ArrayList<PageRequest>()
        val server = SignInServer(InetAddress.getLoopbackAddress(), "<p>page</p>".toByteArray()) { seen += it; PageAnswer("done", "Hällo") }
        val serving = launch { server.serve() }
        val (base, key) = server.url.split("#")
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            assertEquals("<p>page</p>", URI(base).toURL().readText())
            val sealed = Sealed(Base64.getUrlDecoder().decode(key))
            val request = """{"server":"todo.example.com","email":"a@example.com","password":"pw"}""".toByteArray()
            val (status, answer) = post("${base}signin", Base64.getEncoder().encode(sealed.seal(request)))
            assertEquals(200, status)
            assertEquals("""{"state":"done","message":"Hällo"}""", sealed.open(Base64.getDecoder().decode(answer)).decodeToString())

            val stranger = Sealed(ByteArray(16))
            assertEquals(403, post("${base}signin", Base64.getEncoder().encode(stranger.seal(request))).first)
            assertEquals(403, post("${base}signin", "nonsense".toByteArray()).first)
            assertEquals(404, post("${base}other", ByteArray(3)).first)
        }
        serving.cancel()
        serving.join()
        assertEquals(listOf(PageRequest("todo.example.com", "a@example.com", "pw")), seen)
        assertThrows(java.io.IOException::class.java) { URI(base).toURL().readText() }
        Unit
    }

    @Test
    fun `sealed messages cannot be changed`() {
        val sealed = Sealed(ByteArray(16) { it.toByte() })
        val message = sealed.seal("hello".toByteArray())
        assertArrayEquals("hello".toByteArray(), sealed.open(message))
        message[14] = (message[14] + 1).toByte()
        assertThrows(Exception::class.java) { sealed.open(message) }
        assertThrows(Exception::class.java) { sealed.open(ByteArray(5)) }
    }
}
