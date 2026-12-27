package de.mcdax.opentodowear

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class RelayLinkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val fake = FakeRelay()
    private val token = RelayToken()
    private val wanted = MutableStateFlow(true)
    private val asked = Collections.synchronizedList(ArrayList<String>())
    private var slow: CompletableDeferred<Unit>? = null
    @Volatile private var now = 0L
    private val dialogue = Dialogue(scope, token.sid, { now }) {
        asked += it.code
        slow?.await()
        PageAnswer(if (it.code == "last") "done" else "code")
    }
    private val phone = FakePhone(dialogue.key, token.sid)
    private val link = RelayLink(fake.relay, token, dialogue, wanted, firstWaitMs = 20)

    private fun run(): Job = scope.launch { link.run() }
    private fun ask(round: Int, code: String) = fake.ask(round, phone.question(round, PageRequest(code = code)))
    private fun wait(block: suspend () -> Unit) = runBlocking { withTimeout(5_000) { block() } }

    @After
    fun stop() {
        scope.cancel()
        fake.close()
    }

    @Test
    fun `carries a conversation to its end`() = wait {
        val run = run()
        link.ready.await()
        fake.connect().run {
            assertEquals(token.sid, sid)
            assertEquals("create", mode)
            assertEquals("Bearer ${token.text}", authorization)
        }
        ask(1, "1")
        fake.answer().run {
            assertEquals(1, round)
            assertFalse(last)
            assertEquals(PageAnswer("code"), phone.read(1, envelope))
        }
        ask(2, "last")
        fake.answer().run {
            assertTrue(last)
            assertEquals(PageAnswer("done"), phone.read(2, envelope))
        }
        dialogue.delivered.await()
        run.join()
        assertTrue(fake.connects.isEmpty())
    }

    @Test
    fun `connects again and acts on a question only once`() = wait {
        slow = CompletableDeferred()
        run()
        link.ready.await()
        fake.connect()
        ask(1, "1")
        dialogue.started.await()
        fake.hangUp()
        assertEquals("resume", fake.connect().mode)
        slow!!.complete(Unit)
        assertEquals(1, fake.answer().round)
        assertEquals(listOf("1"), asked)
    }

    @Test
    fun `an answer that got lost is sent again`() = wait {
        fake.breakOnAnswer = false
        run()
        link.ready.await()
        ask(1, "last")
        assertEquals(PageAnswer("done"), phone.read(1, fake.answer().envelope))
        dialogue.delivered.await()
        assertEquals(listOf("last"), asked)
    }

    @Test
    fun `an answer the relay never confirms is sent again over a new connection`() = wait {
        fake.ignoreAnswer = true
        val link = RelayLink(fake.relay, token, dialogue, wanted, firstWaitMs = 20, storedMs = 200)
        val run = scope.launch { link.run() }
        link.ready.await()
        fake.connect()
        ask(1, "last")
        assertEquals("resume", fake.connect().mode)
        assertEquals(PageAnswer("done"), phone.read(1, fake.answer().envelope))
        run.join()
        assertTrue(dialogue.delivered.isCompleted)
        assertEquals(listOf("last"), asked)
    }

    @Test
    fun `a confirmed answer leaves the connection as it is`() = wait {
        val link = RelayLink(fake.relay, token, dialogue, wanted, firstWaitMs = 20, storedMs = 200)
        scope.launch { link.run() }
        link.ready.await()
        fake.connect()
        ask(1, "1")
        fake.answer()
        delay(600)
        assertTrue(fake.connects.isEmpty())
    }

    @Test
    fun `the last answer has arrived if the relay is done after a lost connection`() = wait {
        fake.breakOnAnswer = true
        val run = run()
        link.ready.await()
        ask(1, "last")
        dialogue.delivered.await()
        run.join()
    }

    @Test
    fun `gives up where there is nothing to connect to`() = wait {
        fake.refuse = 404
        run().join()
        assertFalse(link.ready.isCompleted)
        assertEquals(1, fake.connects.size)
    }

    @Test
    fun `tries again when the relay is busy`() = wait {
        fake.refuse = 429
        run()
        fake.connect()
        fake.refuse = null
        link.ready.await()
    }

    @Test
    fun `ends when the relay says the time is over`() = wait {
        val run = run()
        link.ready.await()
        fake.hangUp(4000)
        run.join()
        assertFalse(dialogue.delivered.isCompleted)
    }

    @Test
    fun `ends with a question that is not from the page`() = wait {
        val run = run()
        link.ready.await()
        fake.ask(1, ByteArray(ENVELOPE_BYTES))
        assertEquals("cancel", fake.text())
        run.join()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `lets go while nobody looks, but not in the middle of something`() = wait {
        slow = CompletableDeferred()
        run()
        link.ready.await()
        fake.connect()
        ask(1, "1")
        dialogue.started.await()
        wanted.value = false
        assertNull(withTimeoutOrNull(300) { while (fake.connects.isEmpty()) kotlinx.coroutines.delay(10) })
        slow!!.complete(Unit)
        fake.answer()
        // The next question waits at the relay.
        kotlinx.coroutines.delay(400)
        ask(2, "last")
        kotlinx.coroutines.delay(100)
        assertEquals(listOf("1"), asked)
        wanted.value = true
        assertEquals("resume", fake.connect().mode)
        assertEquals(2, fake.answer().round)
    }

    @Test
    fun `comes back for an answer that is still missing, also while nobody looks`() = wait {
        slow = CompletableDeferred()
        run()
        link.ready.await()
        fake.connect()
        ask(1, "1")
        dialogue.started.await()
        wanted.value = false
        fake.hangUp()
        assertEquals("resume", fake.connect().mode)
        // The answer gets ready while there is no connection.
        fake.refuse = 503
        fake.hangUp()
        fake.connect()
        slow!!.complete(Unit)
        kotlinx.coroutines.delay(100)
        fake.refuse = null
        assertEquals(PageAnswer("code"), phone.read(1, fake.answer().envelope))
        assertEquals(listOf("1"), asked)
        // Nothing is missing any more.
        kotlinx.coroutines.delay(400)
        fake.connects.clear()
        assertNull(withTimeoutOrNull(300) { while (fake.connects.isEmpty()) kotlinx.coroutines.delay(10) })
    }

    @Test
    fun `the relay forgets a code that is given up`() = wait {
        run()
        link.ready.await()
        link.cancel()
        assertEquals("cancel", fake.text())
    }
}
