package de.mcdax.opentodowear

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * The conversation between the page on the phone and the watch, version 1: rounds of one question (phone) and one
 * answer (watch), sealed with a key that only the QR code carries. It runs through a relay on the internet or straight
 * through the Wi-Fi; both follow the same rules. The protocol is described in relay/PROTOCOL.md.
 */

/** Rounds in one conversation; the last one is final whatever the answer is. */
internal const val ROUNDS = 12

/** Exact size of every sealed message, so that its length says nothing. */
internal const val ENVELOPE_BYTES = 4096

/** How long a code and everything that follows from it works. */
internal const val DIALOGUE_MS = 600_000L

private const val NONCE = 12
private const val TAG = 16
private const val PROTOCOL = "opentodowear-signin/v1"

/** What the phone sends. */
@Serializable
internal data class PageRequest(
    /** Made up by the page for one conversation: a second phone with the same code cannot take part in it. */
    val phone: String = "",
    val server: String = "",
    val email: String = "",
    val password: String = "",
    val token: String = "",
    val code: String = "",
    val passphrase: String = "",
    /** The passphrase later, on the watch. */
    val skip: Boolean = false,
    /** How one can sign in to [server]; without one, to the server asked about before. */
    val ways: Boolean = false,
    /** Sign in on the server's own page. */
    val browser: Boolean = false,
    /** How that ends; answered a while later if it has not ended by then. */
    val wait: Boolean = false,
)

/**
 * What the watch answers. [state]: server (ask for it), browser (sign in on the server's page), account (ask for password or token), code (ask
 * for the second factor), passphrase (of an encrypted account) and error go on; done, watch (a question is left on the
 * watch), denied, taken and the ends of a sign-in on the server's page (refused, expired, limited, failed) are the end.
 */
@Serializable
internal data class PageAnswer(
    val state: String,
    val message: String = "",
    /** The server as it is shown. */
    val server: String = "",
    /** What the server's single sign-on is called; empty if it has none. */
    val sso: String = "",
    /** The server's page for this sign-in, and the code it shows, too. */
    val url: String = "",
    val code: String = "",
    /** Whether the server has such a page, and whether it takes passwords. */
    val browser: Boolean = false,
    val password: Boolean = false,
) {
    val last get() = state in setOf("done", "watch", "denied", "taken", "refused", "expired", "limited", "failed")
}

internal fun randomBytes(size: Int) = ByteArray(size).also(SecureRandom()::nextBytes)
internal fun ByteArray.base64Url(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)

/** nonce | AES-128-GCM(length, JSON, zeros) | tag. What it is for is part of what the tag protects. */
internal class Envelopes(private val key: ByteArray, private val sid: String) {
    fun question(round: Int, json: ByteArray, nonce: ByteArray = randomBytes(NONCE)) = seal('q', round, json, nonce)
    fun answer(round: Int, json: ByteArray, nonce: ByteArray = randomBytes(NONCE)) = seal('a', round, json, nonce)

    /** Both throw if the message was not made with this key for this round. */
    fun openQuestion(round: Int, envelope: ByteArray) = open('q', round, envelope)
    fun openAnswer(round: Int, envelope: ByteArray) = open('a', round, envelope)

    private fun seal(kind: Char, round: Int, json: ByteArray, nonce: ByteArray): ByteArray {
        val plain = ByteArray(ENVELOPE_BYTES - NONCE - TAG)
        require(json.size <= plain.size - 2) { "too long" }
        plain[0] = (json.size shr 8).toByte()
        plain[1] = json.size.toByte()
        json.copyInto(plain, 2)
        return nonce + cipher(Cipher.ENCRYPT_MODE, kind, round, nonce).doFinal(plain)
    }

    private fun open(kind: Char, round: Int, envelope: ByteArray): ByteArray {
        require(envelope.size == ENVELOPE_BYTES) { "wrong size" }
        val plain = cipher(Cipher.DECRYPT_MODE, kind, round, envelope.copyOf(NONCE)).doFinal(envelope, NONCE, envelope.size - NONCE)
        val length = (plain[0].toInt() and 255 shl 8) or (plain[1].toInt() and 255)
        require(length <= plain.size - 2) { "wrong length" }
        return plain.copyOfRange(2, 2 + length)
    }

    private fun cipher(mode: Int, kind: Char, round: Int, nonce: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG * 8, nonce))
        updateAAD("$PROTOCOL|$sid|$kind|$round".encodeToByteArray())
    }
}

/** What becomes of a question; the names are those of the relay's answers. */
internal enum class Asked { STORED, TAKEN, UNREADABLE, EXPIRED, ENDED }

/** A sealed answer; [last]: nothing comes after it. */
internal class Sealed(val round: Int, val envelope: ByteArray, val last: Boolean)

/** What the page finds when it looks for the answer of a round. */
internal sealed interface Found {
    class Answer(val envelope: ByteArray) : Found
    data object Waiting : Found
    /** Nobody has asked in this round yet, and it is its turn. */
    data object Next : Found
    data object Other : Found
    data object Expired : Found
    data object Ended : Found
}

/**
 * One conversation, whichever way its messages come. Keeps the open round, so that the same question again gets the same
 * answer and is never acted on twice. [now] must go on while the watch sleeps. [respond] runs in [scope], one at a time.
 */
internal class Dialogue(
    private val scope: CoroutineScope,
    val sid: String,
    private val now: () -> Long,
    val key: ByteArray = randomBytes(16),
    private val respond: suspend (PageRequest) -> PageAnswer,
) {
    private class Round(val number: Int, val digest: ByteArray, val answer: CompletableDeferred<Sealed>, val work: Job?)

    private val envelopes = Envelopes(key, sid)
    private val until = now() + DIALOGUE_MS
    private var open: Round? = null
    private var phone: String? = null
    private var closed = false

    /** The last round whose answer has arrived. */
    private var here = 0
    private val begun = CompletableDeferred<Unit>()
    private val final = CompletableDeferred<PageAnswer>()

    /** The phone has sent its first question. */
    val started: Deferred<Unit> = begun

    /** The answer nothing comes after. Its sealed form may still be on its way. */
    val ended: Deferred<PageAnswer> = final

    /** The final answer has reached the relay or the phone. */
    val delivered = CompletableDeferred<Unit>()

    val expired get() = now() >= until

    /** The answer of [round] has arrived. */
    @Synchronized fun arrived(round: Int) {
        if (open?.number != round || open?.answer?.isCompleted != true) return
        here = round
        if (final.isCompleted) delivered.complete(Unit)
    }

    /** The phone waits for an answer: it is being worked on, or has not arrived yet. */
    val pending: Boolean @Synchronized get() = !closed && (open?.number ?: 0) > here

    @Synchronized fun ask(round: Int, envelope: ByteArray): Asked {
        val current = open
        if (closed) return Asked.ENDED
        if (expired) return Asked.EXPIRED
        val digest = MessageDigest.getInstance("SHA-256").digest(envelope)
        if (round == current?.number) return if (MessageDigest.isEqual(digest, current.digest)) Asked.STORED else Asked.TAKEN
        if (final.isCompleted) return Asked.ENDED
        if (round != (current?.number ?: 0) + 1 || round > ROUNDS || current?.answer?.isCompleted == false) return Asked.TAKEN
        val request = try {
            AppJson.decodeFromString<PageRequest>(envelopes.openQuestion(round, envelope).decodeToString())
        } catch (e: Exception) {
            // Not from somebody who has seen the code; the round stays free.
            return Asked.UNREADABLE
        }
        val answer = CompletableDeferred<Sealed>()
        val first = phone ?: request.phone.also { phone = it }
        if (first != request.phone) {
            open = Round(round, digest, answer, null)
            finish(round, answer, PageAnswer("taken"))
            return Asked.STORED
        }
        begun.complete(Unit)
        // Not started before it is stored: a quick answer looks for it.
        val work = scope.launch(start = CoroutineStart.LAZY) {
            val result = try {
                respond(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Question of the phone not answered", e)
                PageAnswer("error")
            }
            synchronized(this@Dialogue) { if (!closed) finish(round, answer, result) }
        }
        open = Round(round, digest, answer, work)
        work.start()
        return Asked.STORED
    }

    private fun finish(round: Int, answer: CompletableDeferred<Sealed>, result: PageAnswer) {
        val last = result.last || round == ROUNDS
        val json = AppJson.encodeToString(PageAnswer.serializer(), result).encodeToByteArray()
        answer.complete(Sealed(round, envelopes.answer(round, json), last))
        if (last) final.complete(result)
    }

    /** For the page that asks the watch itself. */
    @Synchronized fun find(round: Int): Found {
        val current = open
        return when {
            closed -> Found.Ended
            expired -> Found.Expired
            round == current?.number -> if (current.answer.isCompleted) Found.Answer(sealed(current)) else Found.Waiting
            !final.isCompleted && round == (current?.number ?: 0) + 1 && current?.answer?.isCompleted != false -> Found.Next
            else -> Found.Other
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun sealed(round: Round) = round.answer.getCompleted().envelope

    /** The answer of a [round] that was asked; waits for it. */
    suspend fun answer(round: Int): Sealed {
        val current = synchronized(this) { open }
        if (current == null || current.number != round) throw CancellationException("another round")
        return current.answer.await()
    }

    /** Nothing is answered any more, and what is being worked on stops. */
    @Synchronized fun close() {
        closed = true
        open?.work?.cancel()
        open?.answer?.cancel()
        begun.cancel()
        final.cancel()
    }
}

/** Carries the conversation over the internet; the page knows it by [id]. [page] opens on the phone and has the same host as the relay. */
internal class Relay(val id: Char, val url: String, val page: String)

/** Tried in order: Cloudflare, then the maintainer's server. */
internal val RELAYS = listOf(
    Relay('a', "https://relay01.opentodowear.mcdax.de", "https://signin.opentodowear.mcdax.de/"),
    Relay('b', "https://relay02.opentodowear.mcdax.de", "https://signin2.opentodowear.mcdax.de/"),
)

/** Only the watch and the relay know the token; the public id of the session is made from it. */
internal class RelayToken(private val bytes: ByteArray = randomBytes(32)) {
    val text: String = bytes.base64Url()
    val sid: String = MessageDigest.getInstance("SHA-256").digest("opentodowear-signin-sid-v1".encodeToByteArray() + bytes).copyOf(16).base64Url()
}

/** The part of the address browsers do not send. [relay]: null in the Wi-Fi, where there is only one conversation. */
internal fun codeFragment(dialogue: Dialogue, relay: Relay?, unlock: Boolean, language: String): String =
    (if (relay == null) "" else "${relay.id}${dialogue.sid}") + markedKey(dialogue.key) + (if (unlock) "u" else "") +
        (if (language == "en") "" else ".$language")

/**
 * The key, and that this watch can tell the page how one signs in to a server; apps up to 0.5.0 cannot. The last of the 22
 * characters has four bits to spare, which are zero in theirs. Everybody who decodes the key drops them, and the code stays
 * as small as it was.
 */
private fun markedKey(key: ByteArray) = key.base64Url().let { it.dropLast(1) + (it.last() + 1) }
