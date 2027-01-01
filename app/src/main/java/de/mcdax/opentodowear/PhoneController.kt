package de.mcdax.opentodowear

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress

/** How phone and watch reach each other. */
internal enum class Way { INTERNET, WIFI }

internal enum class Stop { NO_RELAY, NO_WIFI, EXPIRED, DENIED, TAKEN, FAILED, LIMITED }

internal sealed interface PhoneState {
    data class Connecting(val way: Way) : PhoneState
    data class Code(val url: String, val way: Way) : PhoneState

    /** The phone has begun: the code is used up, everything else happens there. */
    data object OnPhone : PhoneState

    /** Somebody is to approve this on the server's page, if that shows the same [code]. */
    data class Compare(val code: String) : PhoneState
    data class Stopped(val why: Stop, val message: String = "") : PhoneState
    data object Done : PhoneState
}

/** Asked on the watch while the phone waits. */
internal class Question(val who: Who) {
    val answer = CompletableDeferred<Boolean>()
}

/**
 * "Sign in on phone" from the code to the end. Runs in [scope] and not in the screen, so that a turned wrist or a changed
 * setting does not end it. Every attempt has a code, keys and a conversation of its own.
 *
 * [signIn] makes the part that acts on what the phone sends, as long as the code is valid. [wifi] finds the watch's
 * address in the Wi-Fi and holds the network while its block runs. [now] goes on while the watch sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PhoneController(
    private val scope: CoroutineScope,
    private val relays: List<Relay>,
    private val unlock: Boolean,
    private val language: String,
    private val now: () -> Long,
    private val signIn: (confirm: suspend (Who) -> Boolean, valid: () -> Boolean) -> PageSignIn,
    private val wifi: suspend (suspend (InetAddress?) -> Unit) -> Unit,
    private val file: (String) -> ByteArray,
    private val times: Times = Times(),
) {
    /** [reach]: until a relay counts as gone. [pause]: a wrist lowered for a moment. [leave]: a screen built anew. [deliver]: the last answer.
     * [linger]: if that got lost in the Wi-Fi, the page asks again after 10 s (phone.js); the relay keeps it for that.
     * [fetch]: the page lies behind the server's own, and asks how it ended only when it is looked at again. */
    class Times(val reach: Long = 6_000, val pause: Long = 3_000, val leave: Long = 5_000, val deliver: Long = 30_000, val linger: Long = 15_000, val fetch: Long = 180_000)

    private val current = MutableStateFlow<PhoneState>(PhoneState.Connecting(Way.INTERNET))
    private val asked = MutableStateFlow<Question?>(null)
    private val visible = MutableStateFlow(true)
    @Volatile private var attempt: Attempt? = null
    private var pausing: Job? = null
    private var leaving: Job? = null

    val state: StateFlow<PhoneState> = current
    val question: StateFlow<Question?> = asked

    /** A new code; the one before is no longer valid. */
    @Synchronized fun start(way: Way) {
        attempt?.stop()
        asked.value = null
        current.value = PhoneState.Connecting(way)
        attempt = Attempt(way).also { it.job = scope.launch { it.run() } }
    }

    /** The screen is there, for the first time or again. */
    @Synchronized fun enter() {
        leaving?.cancel()
        if (attempt == null) start(Way.INTERNET)
    }

    /** The screen is gone; if it does not come back in a moment, so is the code. */
    @Synchronized fun leave() {
        leaving?.cancel()
        leaving = scope.launch {
            delay(times.leave)
            close()
        }
    }

    @Synchronized fun show(on: Boolean) {
        pausing?.cancel()
        if (on) visible.value = true else pausing = scope.launch {
            delay(times.pause)
            visible.value = false
        }
    }

    @Synchronized fun close() {
        attempt?.stop()
        attempt = null
        asked.value = null
    }

    private inner class Attempt(private val way: Way) {
        lateinit var job: Job

        /** Nothing is left to do but to hand over the last answer; that goes on without a screen. */
        @Volatile private var over = false

        fun stop() {
            if (!over) job.cancel()
        }

        private fun ifCurrent(block: () -> Unit) = synchronized(this@PhoneController) { if (attempt === this) block() }
        private fun show(state: PhoneState) = ifCurrent { current.value = state }

        suspend fun run() {
            try {
                visible.first { it }
                when (way) {
                    Way.INTERNET -> internet()
                    Way.WIFI -> wifi { if (it == null) show(PhoneState.Stopped(Stop.NO_WIFI)) else local(it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The Wi-Fi may be gone again before its address could be used.
                log("No code for the phone", e)
                show(PhoneState.Stopped(if (way == Way.WIFI) Stop.NO_WIFI else Stop.NO_RELAY))
            }
        }

        /** A conversation and what acts on the phone's questions, but not after the time is over: the watch may have slept through that. */
        private fun conversation(sid: String): Pair<Dialogue, PageSignIn> {
            lateinit var dialogue: Dialogue
            val valid = { !dialogue.expired && attempt === this }
            val steps = signIn({ confirm(it, valid) }, valid)
            dialogue = Dialogue(scope, sid, now, respond = steps::answer)
            return dialogue to steps
        }

        private suspend fun confirm(who: Who, valid: () -> Boolean): Boolean {
            val question = Question(who)
            ifCurrent { asked.value = question }
            try {
                return question.answer.await().also { if (!valid()) throw CancellationException("too late") }
            } finally {
                ifCurrent { if (asked.value === question) asked.value = null }
            }
        }

        private suspend fun internet() {
            for (relay in relays) {
                val token = RelayToken()
                val (dialogue, steps) = conversation(token.sid)
                val link = RelayLink(relay, token, dialogue, visible)
                // Not a part of this coroutine: it still says goodbye when this one is cancelled.
                val running = scope.launch { link.run() }
                try {
                    val reached = withTimeoutOrNull(times.reach) {
                        select { link.ready.onAwait { true }; running.onJoin { false } }
                    }
                    if (reached == true) return converse(dialogue, steps, running, relay.page + "#" + codeFragment(dialogue, relay, unlock, language))
                } finally {
                    link.cancel()
                    dialogue.close()
                    steps.close()
                    running.cancel()
                }
            }
            show(PhoneState.Stopped(Stop.NO_RELAY))
        }

        private suspend fun local(address: InetAddress) {
            val (dialogue, steps) = conversation(LOCAL_SID)
            // Kept from within: the result of what was cancelled meanwhile is thrown away, and its port would stay open.
            var opened: PhoneServer? = null
            var running: Job? = null
            try {
                val server = withContext(Dispatchers.IO) { PhoneServer(address, dialogue, file = file).also { opened = it } }
                running = scope.launch { server.serve() }
                converse(dialogue, steps, running, server.url + "#" + codeFragment(dialogue, null, unlock, language))
            } finally {
                dialogue.close()
                steps.close()
                opened?.close()
                running?.cancel()
            }
        }

        /** Shows the code and follows the conversation to its end. [carrier] brings the messages. */
        private suspend fun converse(dialogue: Dialogue, steps: PageSignIn, carrier: Job, url: String) = coroutineScope {
            show(PhoneState.Code(url, way))
            val begun = launch {
                dialogue.started.await()
                steps.comparing.collect { show(if (it == null) PhoneState.OnPhone else PhoneState.Compare(it)) }
            }
            var end: PhoneState? = null
            while (end == null) end = select {
                dialogue.ended.onAwait { ended(it) }
                steps.settled.onAwait { ended(it) }
                carrier.onJoin { PhoneState.Stopped(if (dialogue.expired) Stop.EXPIRED else Stop.FAILED) }
                // Looked at now and then instead of waited for: a delay stands still while the watch sleeps.
                onTimeout(1_000) { if (dialogue.expired) PhoneState.Stopped(Stop.EXPIRED) else null }
            }
            begun.cancelAndJoin()
            over = dialogue.ended.isCompleted || steps.settled.isCompleted
            ifCurrent { asked.value = null }
            show(end)
            if (over) withTimeoutOrNull(if (dialogue.ended.isCompleted) times.deliver else times.fetch) {
                dialogue.delivered.await()
                if (way == Way.WIFI) delay(times.linger)
            }
        }

        private fun ended(answer: PageAnswer): PhoneState = when (answer.state) {
            "done" -> PhoneState.Done
            // "watch": the question about unsent changes lies above this; if it is answered with no, nothing has changed.
            "denied", "watch" -> PhoneState.Stopped(Stop.DENIED)
            "taken" -> PhoneState.Stopped(Stop.TAKEN)
            "limited" -> PhoneState.Stopped(Stop.LIMITED)
            "refused", "failed" -> PhoneState.Stopped(Stop.FAILED, answer.message)
            // No round left.
            else -> PhoneState.Stopped(Stop.EXPIRED)
        }
    }
}
