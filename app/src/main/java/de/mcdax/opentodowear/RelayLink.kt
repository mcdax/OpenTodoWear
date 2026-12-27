package de.mcdax.opentodowear

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.TimeUnit

/** Never follows a redirect: the token must not travel anywhere else. The pings notice a connection that is gone. */
private val relayClient: OkHttpClient by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS).build()
}

/**
 * Over the internet: holds a connection to [relay], which keeps one question and one answer at a time for the phone and
 * can read neither. Connects again when the connection is lost; the relay then sends the open question once more, and
 * [dialogue] knows it. [wanted]: false while nobody looks at the watch.
 */
internal class RelayLink(
    private val relay: Relay,
    private val token: RelayToken,
    private val dialogue: Dialogue,
    private val wanted: StateFlow<Boolean>,
    private val firstWaitMs: Long = 1_000,
    private val storedMs: Long = 8_000,
) {
    private sealed interface Event {
        class Text(val text: String) : Event
        class Question(val bytes: ByteArray) : Event
        class Closed(val code: Int) : Event
        /** [status]: what the relay answered instead of a connection. */
        class Failed(val status: Int?) : Event
    }

    private val open = CompletableDeferred<Unit>()
    @Volatile private var current: WebSocket? = null

    /** The relay has a session for this conversation: the code can be shown. */
    val ready: Deferred<Unit> = open

    /** Returns when the conversation is over for the relay, too; that is a failure unless the last answer has arrived. */
    suspend fun run() {
        var failures = 0
        while (!dialogue.expired) {
            // Whoever still waits for an answer gets it, also after the connection was lost in between.
            if (!dialogue.pending) wanted.first { it }
            when (val end = connection()) {
                CONNECTED -> failures = 0
                LOST -> failures++
                OVER -> return
                else -> error("unknown end $end")
            }
            if (dialogue.delivered.isCompleted) return
            // Also after a connection that worked: a relay that hangs up at once must not be called without a break.
            delay(if (failures == 0) firstWaitMs / 2 else firstWaitMs shl (failures - 1).coerceAtMost(3))
        }
    }

    /** One connection from beginning to end. */
    private suspend fun connection(): Int = coroutineScope {
        val events = Channel<Event>(Channel.UNLIMITED)
        val mode = if (open.isCompleted) "resume" else "create"
        val request = Request.Builder().url("${relay.url}/v1/sessions/${token.sid}/watch?mode=$mode")
            .header("Authorization", "Bearer ${token.text}").build()
        val socket = relayClient.newWebSocket(request, object : WebSocketListener() {
            @Volatile var opened = false
            override fun onOpen(webSocket: WebSocket, response: Response) { opened = true }
            override fun onMessage(webSocket: WebSocket, text: String) { events.trySend(Event.Text(text)) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { events.trySend(Event.Question(bytes.toByteArray())) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                events.trySend(Event.Closed(code))
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(Event.Failed(if (opened) null else response?.code))
            }
        })
        current = socket
        var answering: Job? = null
        var answered = 0
        // Not in the middle of something: what the phone waits for is still sent.
        val pause = launch {
            wanted.first { !it }
            while (dialogue.pending) delay(200)
            events.trySend(Event.Closed(PAUSED))
        }
        var connected = false
        try {
            for (event in events) when (event) {
                is Event.Text -> {
                    val words = event.text.split(' ')
                    when (words[0]) {
                        "ready" -> {
                            connected = true
                            open.complete(Unit)
                            words.getOrNull(2)?.toIntOrNull()?.let(dialogue::arrived)
                        }
                        "stored" -> words.getOrNull(1)?.toIntOrNull()?.let {
                            dialogue.arrived(it)
                            if (it == answered) answering?.cancel()
                        }
                    }
                }
                is Event.Question -> {
                    val round = event.bytes.firstOrNull()?.toInt() ?: 0
                    val asked = dialogue.ask(round, event.bytes.copyOfRange(1, event.bytes.size.coerceAtLeast(1)))
                    if (asked != Asked.STORED) {
                        // The relay has kept something that is not from our page; there is no way back to a free round.
                        socket.send(CANCEL)
                        return@coroutineScope OVER
                    }
                    answering?.cancel()
                    answered = round
                    answering = launch {
                        val answer = dialogue.answer(round)
                        socket.send(byteArrayOf(round.toByte(), if (answer.last) 1 else 0).plus(answer.envelope).toByteString())
                        // The relay says when it has it. If it does not, only a new connection shows what is missing.
                        delay(storedMs)
                        socket.cancel()
                    }
                }
                is Event.Closed -> return@coroutineScope when (event.code) {
                    PAUSED -> CONNECTED
                    EXPIRED, PROTOCOL -> OVER
                    // Closed after the last answer, or replaced by a newer connection of ours.
                    else -> if (dialogue.delivered.isCompleted) OVER else if (connected) CONNECTED else LOST
                }
                is Event.Failed -> return@coroutineScope when (event.status) {
                    // Ended while we were away: if that was by our last answer, the relay has it.
                    410 -> {
                        if (dialogue.ended.isCompleted) dialogue.delivered.complete(Unit)
                        OVER
                    }
                    in 400..499 -> if (event.status == 429 || event.status == 408) LOST else OVER
                    else -> if (connected) CONNECTED else LOST
                }
            }
            LOST
        } finally {
            pause.cancel()
            answering?.cancel()
            current = null
            // Closes after everything sent has gone out; does nothing if it is closed already.
            if (!socket.close(1000, null)) socket.cancel()
        }
    }

    /** Lets the relay forget the conversation, so that the page learns at once that this code is no longer valid. */
    fun cancel() {
        if (!dialogue.ended.isCompleted) current?.send(CANCEL)
    }

    private companion object {
        const val CANCEL = "cancel"

        // How a connection ended: it worked, it did not come about, or there is nothing to connect for.
        const val CONNECTED = 0
        const val LOST = 1
        const val OVER = 2

        /** Our own reason, never sent. */
        const val PAUSED = -1
        const val EXPIRED = 4000
        const val PROTOCOL = 4002
    }
}
