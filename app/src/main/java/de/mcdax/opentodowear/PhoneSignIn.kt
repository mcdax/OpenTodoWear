package de.mcdax.opentodowear

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Signing in with the phone, without an app or a service in between: the watch serves one page in the Wi-Fi and shows
 * its address as a QR code. The code also holds a random key, in the part of the address browsers do not send. What is
 * entered goes to the watch encrypted with it, so others in the Wi-Fi cannot read it. It does not protect against
 * somebody who actively replaces the page on its way to the phone; see docs/privacy.md.
 */

/** AES-128-GCM: nonce, cipher text, tag. */
internal class Sealed(private val key: ByteArray) {
    private val random = SecureRandom()

    fun seal(plain: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce).doFinal(plain)
    }

    /** Throws if the message was not made with this key. */
    fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < NONCE + 16) throw IOException("too short")
        return cipher(Cipher.DECRYPT_MODE, sealed.copyOf(NONCE)).doFinal(sealed, NONCE, sealed.size - NONCE)
    }

    private fun cipher(mode: Int, nonce: ByteArray) =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)) }

    private companion object {
        const val NONCE = 12
    }
}

@Serializable
internal data class PageRequest(
    val server: String = "",
    val email: String = "",
    val password: String = "",
    val token: String = "",
    val code: String = "",
    val passphrase: String = "",
    /** The passphrase later, on the watch. */
    val skip: Boolean = false,
)

/** [state]: done, code (ask for the second factor), passphrase (of an encrypted account) or error. */
@Serializable
internal data class PageAnswer(val state: String, val message: String = "")

/** Serves the page until its scope is cancelled. [answer] does the signing in. */
internal class SignInServer(address: InetAddress, private val page: ByteArray, private val answer: suspend (PageRequest) -> PageAnswer) {
    private val key = ByteArray(16).also(SecureRandom()::nextBytes)
    private val sealed = Sealed(key)
    private val socket = ServerSocket().apply { bind(InetSocketAddress(address, 0), 8) }
    private val one = Mutex()

    val url: String = "http://${address.hostAddress}:${socket.localPort}/#" + Base64.getUrlEncoder().withoutPadding().encodeToString(key)

    suspend fun serve() = withContext(Dispatchers.IO) {
        try {
            coroutineScope {
                // accept() does not notice a cancelled coroutine, closing the socket ends it.
                val closer = launch { try { kotlinx.coroutines.awaitCancellation() } finally { socket.close() } }
                try {
                    while (true) accept(this)
                } catch (e: IOException) {
                    // Closed.
                } finally {
                    closer.cancel()
                }
            }
        } finally {
            socket.close()
        }
    }

    fun close() = socket.close()

    private fun accept(scope: CoroutineScope) {
        val client = socket.accept()
        scope.launch {
            try {
                client.use { handle(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Request not answered", e)
            }
        }
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = 10_000
        val input = BufferedInputStream(client.getInputStream())
        val request = input.line().split(' ')
        var length = 0
        while (true) {
            val header = input.line()
            if (header.isEmpty()) break
            if (header.startsWith("content-length:", ignoreCase = true)) length = header.substringAfter(':').trim().toIntOrNull() ?: 0
        }
        val path = request.getOrNull(1)?.substringBefore('?')
        when {
            request[0] == "GET" && path == "/" -> client.respond(200, "text/html; charset=utf-8", page)
            request[0] == "POST" && path == "/signin" && length in 1..MAX_BODY -> {
                val body = ByteArray(length)
                var read = 0
                while (read < length) read += input.read(body, read, length - read).also { if (it < 0) throw IOException("cut off") }
                val plain = try {
                    sealed.open(Base64.getDecoder().decode(body)).decodeToString()
                } catch (e: Exception) {
                    return client.respond(403, "text/plain", ByteArray(0))
                }
                val result = one.withLock { answer(AppJson.decodeFromString<PageRequest>(plain)) }
                val reply = AppJson.encodeToString(PageAnswer.serializer(), result).encodeToByteArray()
                client.respond(200, "text/plain", Base64.getEncoder().encode(sealed.seal(reply)))
            }
            else -> client.respond(404, "text/plain", ByteArray(0))
        }
    }

    private fun Socket.respond(status: Int, type: String, body: ByteArray) {
        val head = "HTTP/1.1 $status ${if (status == 200) "OK" else "Error"}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nX-Frame-Options: DENY\r\nConnection: close\r\n\r\n"
        getOutputStream().apply { write(head.encodeToByteArray()); write(body); flush() }
    }

    /** One line of the request's head; a limit keeps a stranger from filling the memory. */
    private fun InputStream.line(): String {
        val out = StringBuilder()
        while (true) {
            val c = read()
            if (c < 0) throw IOException("cut off")
            if (c == '\n'.code) return out.toString().trimEnd('\r')
            if (out.length > MAX_LINE) throw IOException("line too long")
            out.append(c.toChar())
        }
    }

    private companion object {
        const val MAX_BODY = 16 * 1024
        const val MAX_LINE = 8 * 1024
    }
}

/**
 * What the page's requests lead to: signs in, asks for the second factor and the passphrase of an encrypted account in
 * between, and reports problems in words. [unlock]: this account is signed in already, only its passphrase is missing.
 * [onUnused]: signed in, but the page was left before it was finished.
 */
internal class PageSignIn(
    private val words: (SignInError) -> String,
    private val unlock: Account? = null,
    private val onUnused: (Account) -> Unit = {},
    private val onDone: (Account, AccountKey?) -> Unit,
) {
    private var code: SignInStep.Code? = null

    /** Signed in, waiting for the passphrase. */
    private var locked: Account? = unlock
    private var finished = false
    private var closed = false

    suspend fun answer(request: PageRequest): PageAnswer {
        // One code signs in once; the page may ask again if the first answer did not reach it.
        if (finished) return PageAnswer("done")
        val waiting = code
        return try {
            val account = locked
            when {
                account != null -> when {
                    request.passphrase.isNotEmpty() -> done(account, unlockAccount(Api(account.server, account.token), request.passphrase))
                    request.skip && unlock == null -> done(account, null)
                    else -> PageAnswer("passphrase")
                }
                request.code.isNotEmpty() && waiting != null -> signedIn(signInCode(waiting, request.code))
                request.token.isNotEmpty() -> signedIn(signInToken(request.server, request.token))
                else -> when (val step = signIn(request.server, request.email, request.password)) {
                    is SignInStep.Done -> signedIn(step.account)
                    is SignInStep.Code -> { code = step; PageAnswer("code") }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Sign-in failed", e)
            val again = when {
                locked != null -> "passphrase"
                waiting != null && signInError(e) == SignInError.CODE -> "code"
                else -> "error"
            }
            if (again == "error") code = null
            PageAnswer(again, words(signInError(e)))
        }
    }

    private suspend fun signedIn(account: Account): PageAnswer {
        hold(account)
        val encrypted = try {
            Api(account.server, account.token).me().encrypted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Signed in all the same; the app asks for the passphrase once it knows.
            log("Not known whether encrypted", e)
            false
        }
        return if (encrypted) PageAnswer("passphrase") else done(account, null)
    }

    @Synchronized private fun hold(account: Account) {
        if (closed) onUnused(account) else locked = account
    }

    @Synchronized private fun done(account: Account, key: AccountKey?): PageAnswer {
        if (closed) throw CancellationException("closed")
        finished = true
        onDone(account, key)
        return PageAnswer("done")
    }

    /** Nobody waits for the page any more. */
    @Synchronized fun close() {
        if (closed) return
        closed = true
        if (!finished && unlock == null) locked?.let(onUnused)
    }
}

/** Fills {{name}} in the page; everything is escaped, the texts for the script come as JSON. */
internal fun fillPage(html: String, texts: Map<String, String>, lang: String): String {
    val script = AppJson.encodeToString(kotlinx.serialization.serializer<Map<String, String>>(), texts).replace("<", "\\u003c")
    return Regex("""\{\{(\w+)\}\}""").replace(html) { match ->
        when (val name = match.groupValues[1]) {
            "texts" -> script
            "lang" -> lang
            else -> texts.getValue(name).replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        }
    }
}
