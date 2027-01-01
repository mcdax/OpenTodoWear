package de.mcdax.opentodowear

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

@OptIn(ExperimentalCoroutinesApi::class)
class DialogueTest {
    @Serializable
    private class Vector(val key: String, val nonce: String, val sid: String, val kind: String, val round: Int, val json: String, val sha256: String)

    private fun bytes(text: String): ByteArray = Base64.getUrlDecoder().decode(text)

    private val asked = ArrayList<PageRequest>()

    private fun TestScope.dialogue(respond: suspend (PageRequest) -> PageAnswer) =
        Dialogue(backgroundScope, "sid", { currentTime }) { asked += it; respond(it) }

    private fun Dialogue.phone(name: String = "one") = FakePhone(key, sid, name)
    private fun Dialogue.answered(round: Int) = phone().read(round, (find(round) as Found.Answer).envelope)

    @Test
    fun `seals like the page`() {
        // Written by signin-page/test/vectors.mjs; the page is tested with the same ones.
        val vectors = AppJson.decodeFromString<List<Vector>>(javaClass.getResource("/signin-vectors.json")!!.readText())
        assertEquals(4, vectors.size)
        for (v in vectors) {
            val envelopes = Envelopes(bytes(v.key), v.sid)
            val json = v.json.encodeToByteArray()
            val sealed = if (v.kind == "q") envelopes.question(v.round, json, bytes(v.nonce)) else envelopes.answer(v.round, json, bytes(v.nonce))
            assertEquals(v.sha256, MessageDigest.getInstance("SHA-256").digest(sealed).joinToString("") { "%02x".format(it) })
            assertArrayEquals(json, if (v.kind == "q") envelopes.openQuestion(v.round, sealed) else envelopes.openAnswer(v.round, sealed))
        }
    }

    @Test
    fun `an envelope counts only for its key, session, round and direction, and unchanged`() {
        val key = randomBytes(16)
        val envelopes = Envelopes(key, "sid")
        val sealed = envelopes.question(2, "{}".encodeToByteArray())
        assertEquals(ENVELOPE_BYTES, sealed.size)
        assertEquals("{}", envelopes.openQuestion(2, sealed).decodeToString())
        assertFalse("never the same twice", sealed.contentEquals(envelopes.question(2, "{}".encodeToByteArray())))
        for (wrong in listOf<() -> Unit>(
            { envelopes.openQuestion(1, sealed) },
            { envelopes.openAnswer(2, sealed) },
            { Envelopes(key, "other").openQuestion(2, sealed) },
            { Envelopes(randomBytes(16), "sid").openQuestion(2, sealed) },
            { envelopes.openQuestion(2, sealed.copyOf().also { it[100] = (it[100] + 1).toByte() }) },
            { envelopes.openQuestion(2, sealed.copyOf(ENVELOPE_BYTES - 1)) },
            { envelopes.question(1, ByteArray(ENVELOPE_BYTES)) },
        )) assertThrows(Exception::class.java) { wrong() }
    }

    @Test
    fun `makes the same session id from a token as the relay`() {
        // Also in relay/test/routing.test.js.
        assertEquals("u4hJ0zeMg-kae25YVnyqPg", RelayToken(ByteArray(32) { it.toByte() }).sid)
    }

    @Test
    fun `the code says which relay, session, key and language`() = runTest {
        val dialogue = Dialogue(backgroundScope, "s".repeat(22), { 0 }, ByteArray(16)) { PageAnswer("done") }
        // The last character also says that this watch can tell how one signs in to a server; the key is the same.
        val key = "A".repeat(21) + "B"
        assertArrayEquals(ByteArray(16), Base64.getUrlDecoder().decode(key))
        assertEquals("b${"s".repeat(22)}$key", codeFragment(dialogue, Relay('b', "https://example.org", "https://page.example/"), unlock = false, language = "en"))
        assertEquals("b${"s".repeat(22)}${key}u.de", codeFragment(dialogue, Relay('b', "https://example.org", "https://page.example/"), unlock = true, language = "de"))
        assertEquals("$key.de", codeFragment(dialogue, null, unlock = false, language = "de"))
    }

    @Test
    fun `goes round by round, and the same question again is not acted on twice`() = runTest {
        val slow = CompletableDeferred<PageAnswer>()
        val dialogue = dialogue { if (it.code.isEmpty()) slow.await() else PageAnswer("done") }
        assertEquals(Found.Next, dialogue.find(1))
        assertEquals(Found.Other, dialogue.find(2))
        val first = dialogue.phone().question(1, PageRequest(email = "a@b.example"))
        assertEquals(Asked.TAKEN, dialogue.ask(2, dialogue.phone().question(2)))
        assertEquals(Asked.STORED, dialogue.ask(1, first))
        runCurrent()
        assertTrue(dialogue.started.isCompleted && dialogue.pending)
        assertEquals(Asked.STORED, dialogue.ask(1, first))
        assertEquals(Found.Waiting, dialogue.find(1))
        // The next question has to wait for the answer to this one.
        assertEquals(Asked.TAKEN, dialogue.ask(2, dialogue.phone().question(2)))
        assertEquals(Found.Other, dialogue.find(2))

        slow.complete(PageAnswer("code"))
        runCurrent()
        assertEquals(PageAnswer("code"), dialogue.answered(1))
        assertEquals(Asked.STORED, dialogue.ask(1, first))
        assertEquals("the same bytes again", (dialogue.find(1) as Found.Answer).envelope, dialogue.answer(1).envelope)
        assertEquals(Found.Next, dialogue.find(2))
        dialogue.arrived(1)
        assertFalse(dialogue.ended.isCompleted || dialogue.delivered.isCompleted)

        assertEquals(Asked.STORED, dialogue.ask(2, dialogue.phone().question(2, PageRequest(code = "1"))))
        runCurrent()
        assertTrue(dialogue.answer(2).last)
        assertEquals(PageAnswer("done"), dialogue.ended.await())
        assertEquals(Asked.ENDED, dialogue.ask(3, dialogue.phone().question(3)))
        assertFalse(dialogue.delivered.isCompleted)
        dialogue.arrived(2)
        assertTrue(dialogue.delivered.isCompleted)
        assertEquals(listOf("a@b.example" to "", "" to "1"), asked.map { it.email to it.code })
    }

    @Test
    fun `whoever does not have the key changes nothing`() = runTest {
        val dialogue = dialogue { PageAnswer("done") }
        assertEquals(Asked.UNREADABLE, dialogue.ask(1, ByteArray(ENVELOPE_BYTES)))
        assertEquals(Asked.UNREADABLE, dialogue.ask(1, FakePhone(randomBytes(16), "sid").question(1)))
        assertFalse(dialogue.started.isCompleted)
        assertEquals(Found.Next, dialogue.find(1))
        assertEquals(Asked.STORED, dialogue.ask(1, dialogue.phone().question(1)))
        runCurrent()
        assertEquals(1, asked.size)
    }

    @Test
    fun `a second phone with the same code ends it`() = runTest {
        val dialogue = dialogue { PageAnswer("passphrase") }
        dialogue.ask(1, dialogue.phone().question(1))
        runCurrent()
        assertEquals(Asked.TAKEN, dialogue.ask(1, dialogue.phone("two").question(1)))
        assertEquals(Asked.STORED, dialogue.ask(2, dialogue.phone("two").question(2, PageRequest(skip = true))))
        runCurrent()
        assertEquals(PageAnswer("taken"), dialogue.answered(2))
        assertEquals(PageAnswer("taken"), dialogue.ended.await())
        assertEquals("nothing was done for it", 1, asked.size)
    }

    @Test
    fun `the last round is the end whatever the answer is`() = runTest {
        val dialogue = dialogue { PageAnswer("error", "no") }
        for (round in 1..ROUNDS) {
            assertFalse(dialogue.ended.isCompleted)
            assertEquals(Asked.STORED, dialogue.ask(round, dialogue.phone().question(round)))
            runCurrent()
            assertEquals(round == ROUNDS, dialogue.answer(round).last)
        }
        assertEquals("error", dialogue.ended.await().state)
        assertEquals(Found.Other, dialogue.find(ROUNDS + 1))
    }

    @Test
    fun `is over after ten minutes`() = runTest {
        val dialogue = dialogue { PageAnswer("code") }
        advanceTimeBy(DIALOGUE_MS - 1)
        assertEquals(Asked.STORED, dialogue.ask(1, dialogue.phone().question(1)))
        advanceTimeBy(2)
        assertTrue(dialogue.expired)
        assertEquals(Asked.EXPIRED, dialogue.ask(2, dialogue.phone().question(2)))
        assertEquals(Found.Expired, dialogue.find(1))
    }

    @Test
    fun `closing stops what is being worked on`() = runTest {
        var stopped = false
        val dialogue = dialogue { try { awaitCancellation() } finally { stopped = true } }
        dialogue.ask(1, dialogue.phone().question(1))
        runCurrent()
        dialogue.close()
        runCurrent()
        assertTrue(stopped)
        assertFalse(dialogue.pending)
        assertEquals(Asked.ENDED, dialogue.ask(1, dialogue.phone().question(1)))
        assertEquals(Found.Ended, dialogue.find(1))
        assertTrue(dialogue.ended.isCancelled)
    }

    @Test
    fun `an unexpected failure is answered, too`() = runTest {
        val dialogue = dialogue { throw IllegalStateException("broken") }
        dialogue.ask(1, dialogue.phone().question(1))
        runCurrent()
        assertEquals(PageAnswer("error"), dialogue.answered(1))
        assertEquals(Found.Next, dialogue.find(2))
    }
}
