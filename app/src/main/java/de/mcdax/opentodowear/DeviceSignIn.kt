package de.mcdax.opentodowear

import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.UUID

/*
 * Signing in on the server's own page, in the browser of the phone: the watch gets a code from the server, a person
 * approves it there, with single sign-on if the server has it, and the watch asks until that has happened (RFC 8628).
 */

/** Approved only for reading, or not for all workspaces: the app needs both. */
class LimitedAccess : Exception("limited access")

/**
 * How one can sign in to [server]. [browser]: on its own page. [sso]: what its single sign-on is called, null without.
 * [password]: with e-mail and password, which a server can switch off in favour of single sign-on.
 */
internal data class Ways(val server: HttpUrl, val browser: Boolean, val sso: String?, val password: Boolean)

internal suspend fun waysOf(server: HttpUrl): Ways {
    suspend fun read(path: String) = request(server, "GET", path).body as? JsonObject ?: throw NotOpenTodo()
    val browser = read("health").text("device_sign_in") == "true"
    val oidc = (read("auth/status")["oidc"] as? JsonObject)?.takeIf { it.text("enabled") == "true" }
    return Ways(server, browser, oidc?.let { it.text("displayName").orEmpty().ifBlank { "SSO" } }, oidc?.text("ssoOnly") != "true")
}

/** The address of a server for somebody to read. */
internal fun shownAddress(server: HttpUrl) = server.toString().removePrefix("https://").trimEnd('/')

/** How the watch is called in the web app's list of what has access. */
internal fun deviceName() = "OpenTodoWear (${Build.MODEL ?: "watch"})"

/** Begins a sign-in on the page of [server]. */
internal suspend fun deviceCode(
    server: HttpUrl, now: () -> Long = SystemClock::elapsedRealtime, pause: suspend (Long) -> Unit = { delay(it) },
): DeviceCode {
    val answer = request(server, "POST", "device/sign-in", buildJsonObject {
        put("device", deviceName())
        put("scope", "full")
    }).body as? JsonObject ?: throw NotOpenTodo()
    fun field(name: String) = answer.text(name)?.ifEmpty { null } ?: throw NotOpenTodo()
    val page = field("verification_uri_complete").toHttpUrlOrNull() ?: throw NotOpenTodo()
    // The server may name another address than the one typed in, and a password is entered there.
    if (!page.isHttps && !localHost(page.host)) throw AddressException(AddressProblem.INSECURE)
    return DeviceCode(
        server, field("user_code"), page.toString(), field("device_code"),
        (answer.long("interval") ?: 5) * 1_000, now() + (answer.long("expires_in") ?: 600) * 1_000, now, pause,
    )
}

/** A sign-in that waits for a person: [page] is where to approve it, and [code] what that page shows as well. */
internal class DeviceCode(
    val server: HttpUrl, val code: String, val page: String, private val secret: String, private var interval: Long, val until: Long,
    private val now: () -> Long, private val pause: suspend (Long) -> Unit,
) {
    /** Null if the account is not the one wanted on this watch, which [confirm] decides. [unused] gets one that came to nothing. */
    suspend fun signIn(created: (Account) -> Unit, unused: (Account) -> Unit, confirm: suspend (Account) -> Boolean): Account? {
        val account = signIn(created)
        var wanted = false
        try {
            wanted = confirm(account)
        } finally {
            if (!wanted) unused(account)
        }
        return account.takeIf { wanted }
    }

    /**
     * Waits for the approval and finds out whose account it is. [created] gets the access before its first use; if it
     * comes to nothing after that, the access is ended.
     */
    suspend fun signIn(created: (Account) -> Unit): Account {
        val caller = currentCoroutineContext()
        var next = interval
        while (true) {
            pause(next)
            if (now() >= until) throw ApiError(400, "expired_token", "expired")
            // To the end even if nobody waits any more: otherwise access that nobody knows of would stay valid.
            withContext(NonCancellable) {
                next = interval
                ask { next = it }?.let { pair -> account(pair, created) { caller.ensureActive() } }
            }?.let { return it }
        }
    }

    /** Null while nobody has decided; [later] gets how long to wait if it is longer than usual. */
    private suspend fun ask(later: (Long) -> Unit): TokenPair? {
        try {
            return tokenPair(server, GRANT, "device_code", secret, System::currentTimeMillis)
        } catch (e: ApiError) {
            when {
                e.code == "authorization_pending" || e.status >= 500 -> Unit
                e.code == "slow_down" -> { interval += 5_000; later(interval) }
                e.status == 429 -> later(maxOf(interval, (e.retryAfter ?: 0) * 1_000))
                else -> throw e
            }
        } catch (e: Exception) {
            // No connection for a moment. If this was the answer with the access, the server repeats it.
            if (e !is IOException && e !is NotOpenTodo) throw e
            log("No answer about the approval", e)
        }
        return null
    }

    private suspend fun account(pair: TokenPair, created: (Account) -> Unit, wanted: () -> Unit): Account {
        // The server knows a device by its refresh token; the id is this app's own.
        val account = Account(server, "", pair.token, "device-${UUID.randomUUID()}", userId = "", pair.refresh, pair.expiresAt)
        try {
            try {
                // Writes to the disk.
                withContext(Dispatchers.IO) { created(account) }
            } catch (e: Exception) {
                throw NotStored(e)
            }
            if (!pair.full) throw LimitedAccess()
            val me = patiently { Api(server, account.token).me() }
            if (!me.canWrite) throw LimitedAccess()
            wanted()
            return account.copy(email = me.name, userId = me.id)
        } catch (e: Exception) {
            runCatching { signOutDevice(server, pair.refresh) }
            throw e
        }
    }

    /** Somebody has just approved this: a connection that is gone for a moment must not make them do it again. */
    private suspend fun <T> patiently(block: suspend () -> T): T {
        for (wait in listOf(1_000L, 3_000L, 5_000L)) {
            try {
                return block()
            } catch (e: Exception) {
                if (e !is IOException && !(e is ApiError && (e.status >= 500 || e.status == 429))) throw e
                log("No answer about the account", e)
            }
            pause(wait)
        }
        return block()
    }

    private companion object {
        const val GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    }
}

/**
 * Signs in again on the page of the server that is [known] already: the watch shows the code for it itself, nothing goes
 * through a relay and nothing has to be typed. [finish] stores the account.
 */
internal class SignInAgain(
    private val known: Account,
    private val created: (Account) -> Unit,
    private val unused: (Account) -> Unit,
    private val device: suspend (HttpUrl) -> DeviceCode = { deviceCode(it) },
    private val finish: suspend (Account) -> Unit,
) {
    sealed interface State {
        data object Asking : State
        data class Code(val code: String, val page: String) : State

        /** [why]: null if it was not wanted. */
        data class Stopped(val why: SignInError?) : State

        /** The server has no page for this. */
        data object Other : State
        data object Done : State
    }

    private val current = MutableStateFlow<State>(State.Asking)
    private val asked = MutableStateFlow<Question?>(null)
    val state: StateFlow<State> = current
    val question: StateFlow<Question?> = asked

    /** To the end of one code. */
    suspend fun run() {
        current.value = State.Asking
        current.value = try {
            if (waysOf(known.server).browser) signIn(device(known.server)) else State.Other
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Not signed in again", e)
            State.Stopped(signInError(e))
        }
    }

    private suspend fun signIn(code: DeviceCode): State {
        current.value = State.Code(code.code, code.page)
        // Somebody else may have scanned the code; the same account brings nothing that was not there before.
        val account = code.signIn(created, unused) { it.key == known.key || ask(it) } ?: return State.Stopped(null)
        finish(account)
        return State.Done
    }

    private suspend fun ask(account: Account): Boolean {
        val question = Question(Who(account.email, shownAddress(account.server)))
        asked.value = question
        try {
            return question.answer.await()
        } finally {
            asked.value = null
        }
    }
}
