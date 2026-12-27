package de.mcdax.opentodowear

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** The session of a conversation without a relay: a watch has only one. */
internal const val LOCAL_SID = "local"

/** The page, as it lies in the app's assets and, for the way over the internet, on its own host. */
internal val PAGE_FILES = mapOf(
    "index.html" to "text/html; charset=utf-8", "page.css" to "text/css; charset=utf-8", "page.js" to "text/javascript; charset=utf-8",
    "phone.js" to "text/javascript; charset=utf-8", "texts.js" to "text/javascript; charset=utf-8", "gcm.js" to "text/javascript; charset=utf-8",
)

/**
 * "On the same Wi-Fi": serves the page to the phone and carries the conversation itself, without a service in between.
 * Others in the Wi-Fi cannot read what is entered. It does not protect against somebody who actively replaces the page on
 * its way to the phone; see docs/privacy.md. A request may take [limitMs] altogether. [file] reads one of [PAGE_FILES].
 */
internal class PhoneServer(
    address: InetAddress, private val dialogue: Dialogue, private val limitMs: Long = 10_000, private val file: (String) -> ByteArray,
) {
    private val socket = ServerSocket().apply { bind(InetSocketAddress(address, 0), 8) }

    /** The connections that are open. */
    private val clients = HashSet<Socket>()

    val url: String = "http://${address.hostAddress}:${socket.localPort}/"

    suspend fun serve() {
        // Threads of its own: strangers who keep connections open must not hold up the rest of the app. One is waiting for the next.
        withContext(Dispatchers.IO.limitedParallelism(MAX_CLIENTS + 1)) {
            try {
                coroutineScope {
                    // accept() does not notice a cancelled coroutine, closing the socket ends it.
                    val closer = launch(Dispatchers.Default) { try { awaitCancellation() } finally { close() } }
                    try {
                        while (true) accept(this)
                    } catch (e: IOException) {
                        // Closed.
                    } finally {
                        closer.cancel()
                    }
                }
            } finally {
                close()
            }
        }
    }

    /** Also ends the connections that are open. */
    fun close() {
        socket.close()
        synchronized(clients) { clients.toList() }.forEach { runCatching(it::close) }
    }

    private fun accept(scope: CoroutineScope) {
        val client = socket.accept()
        val room = synchronized(clients) { clients.size < MAX_CLIENTS && clients.add(client) }
        if (!room || socket.isClosed) return client.close()
        scope.launch {
            // Whoever sends a byte now and then never runs into the timeout of a socket.
            val limit = launch(Dispatchers.Default) { delay(limitMs); client.close() }
            try {
                client.use(::handle)
            } catch (e: Exception) {
                log("Request not answered", e)
            } finally {
                limit.cancel()
                synchronized(clients) { clients -= client }
            }
        }
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val head = input.head()
        val request = head.first().split(' ')
        val length = head.firstOrNull { it.startsWith("content-length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val get = request[0] == "GET"
        val path = request.getOrNull(1).orEmpty().substringBefore('?')
        val name = path.removePrefix("/").ifEmpty { "index.html" }
        val round = path.removePrefix("/v1/sessions/$LOCAL_SID/rounds/").toIntOrNull()?.takeIf { it in 1..ROUNDS }
        when {
            get && name in PAGE_FILES -> client.respond(200, file(name), PAGE_FILES.getValue(name))
            round == null -> client.respond(404)
            get -> when (val found = dialogue.find(round)) {
                is Found.Answer -> {
                    client.respond(200, found.envelope)
                    dialogue.arrived(round)
                }
                Found.Waiting -> client.respond(202)
                Found.Next -> client.respond(204)
                Found.Other -> client.respond(409)
                Found.Expired -> client.respond(404)
                Found.Ended -> client.respond(410)
            }
            request[0] != "POST" -> client.respond(405)
            length != ENVELOPE_BYTES -> client.respond(400)
            else -> {
                val body = ByteArray(length)
                var read = 0
                while (read < length) read += input.read(body, read, length - read).also { if (it < 0) throw IOException("cut off") }
                client.respond(
                    when (dialogue.ask(round, body)) {
                        Asked.STORED -> 202
                        Asked.TAKEN -> 409
                        Asked.UNREADABLE -> 403
                        Asked.EXPIRED -> 404
                        Asked.ENDED -> 410
                    },
                )
            }
        }
    }

    private fun Socket.respond(status: Int, body: ByteArray = ByteArray(0), type: String = "application/octet-stream") {
        val head = "HTTP/1.1 $status ${if (status < 300) "OK" else "Error"}\r\nContent-Type: $type\r\n" +
            // A 204 must not name a length.
            (if (status == 204) "" else "Content-Length: ${body.size}\r\n") +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
            "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src data:; " +
            "base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\nConnection: close\r\n\r\n"
        getOutputStream().apply { write(head.encodeToByteArray()); write(body); flush() }
    }

    /** The lines before the body; a limit keeps a stranger from filling the memory. */
    private fun InputStream.head(): List<String> {
        val lines = ArrayList<String>()
        val line = StringBuilder()
        repeat(MAX_HEAD) {
            val c = read()
            when {
                c < 0 -> throw IOException("cut off")
                c != '\n'.code -> line.append(c.toChar())
                else -> {
                    val text = line.toString().trimEnd('\r')
                    if (text.isEmpty() && lines.isNotEmpty()) return lines
                    lines += text
                    line.clear()
                }
            }
        }
        throw IOException("head too long")
    }

    private companion object {
        const val MAX_HEAD = 16 * 1024
        const val MAX_CLIENTS = 16
    }
}
