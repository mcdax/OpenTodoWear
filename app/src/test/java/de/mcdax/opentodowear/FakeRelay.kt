package de.mcdax.opentodowear

import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Plays the relay's side towards the watch: keeps one question until it is answered, and forgets nothing on a lost connection. */
internal class FakeRelay : AutoCloseable {
    class Sent(val round: Int, val last: Boolean, val envelope: ByteArray)
    class Connect(val sid: String, val mode: String, val authorization: String?)

    val connects = LinkedBlockingQueue<Connect>()
    val texts = LinkedBlockingQueue<String>()
    val answers = LinkedBlockingQueue<Sent>()

    /** Answers with this status instead of a connection. */
    @Volatile var refuse: Int? = null
    /** Connects, but never says that there is a session. */
    @Volatile var silent = false
    /** The connection breaks when the next answer comes in; true: the relay has kept that answer. */
    @Volatile var breakOnAnswer: Boolean? = null
    /** The next answer gets lost although the connection stays. */
    @Volatile var ignoreAnswer = false
    @Volatile private var socket: WebSocket? = null
    private var question: ByteString? = null
    private var stored = 0

    private val server: MockWebServer = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.pathSegments
                connects += Connect(path[2], request.url.queryParameter("mode").orEmpty(), request.headers["Authorization"])
                refuse?.let { return MockResponse.Builder().code(it).build() }
                return MockResponse.Builder().webSocketUpgrade(listener).build()
            }
        }
        start()
    }

    /** In between, because the server itself cannot let a connection break. */
    private val cable: Cable = Cable(server.port)
    val relay: Relay = Relay('t', "http://127.0.0.1:${cable.port}", "https://page.example/")

    private val listener: WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = synchronized(this@FakeRelay) {
            socket = webSocket
            if (!silent) webSocket.send("ready 600 $stored")
            question?.let(webSocket::send)
            Unit
        }

        override fun onMessage(webSocket: WebSocket, text: String) { texts += text }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = synchronized(this@FakeRelay) {
            if (ignoreAnswer) {
                ignoreAnswer = false
                return@synchronized
            }
            val answer = Sent(bytes[0].toInt(), bytes[1].toInt() == 1, bytes.substring(2).toByteArray())
            val broken = breakOnAnswer.also { breakOnAnswer = null }
            if (broken != false) {
                question = null
                stored = answer.round
                answers += answer
            }
            if (broken == true && answer.last) refuse = 410
            when {
                broken != null -> cable.pull()
                else -> {
                    webSocket.send("stored ${answer.round}")
                    if (answer.last) webSocket.close(1000, null)
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
    }

    @Synchronized fun ask(round: Int, envelope: ByteArray) {
        question = (byteArrayOf(round.toByte()) + envelope).toByteString()
        socket?.send(question!!)
    }

    fun hangUp(code: Int? = null) { if (code == null) cable.pull() else socket?.close(code, null) }

    fun connect(): Connect = checkNotNull(connects.poll(5, TimeUnit.SECONDS)) { "the watch has not connected" }
    fun answer(): Sent = checkNotNull(answers.poll(5, TimeUnit.SECONDS)) { "no answer" }
    fun text(): String = checkNotNull(texts.poll(5, TimeUnit.SECONDS)) { "nothing said" }

    override fun close() {
        cable.close()
        server.close()
    }
}

/** Passes connections on to [target], until it is pulled. */
private class Cable(private val target: Int) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val ends = Collections.synchronizedList(ArrayList<Socket>())
    val port: Int = socket.localPort

    init {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val near = socket.accept()
                    val far = Socket("127.0.0.1", target)
                    ends += listOf(near, far)
                    pass(near, far)
                    pass(far, near)
                }
            }
        }
    }

    private fun pass(from: Socket, to: Socket) = thread(isDaemon = true) {
        runCatching { from.getInputStream().copyTo(to.getOutputStream(), 1024) }
        runCatching { to.shutdownOutput() }
    }

    fun pull() = synchronized(ends) {
        ends.forEach { runCatching { it.close() } }
        ends.clear()
    }

    override fun close() {
        socket.close()
        pull()
    }
}
