package de.mcdax.opentodowear

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import java.io.IOException

/** What the server wants next after e-mail and password. */
sealed interface SignInStep {
    data class Done(val account: Account) : SignInStep

    /** The account has a second factor: a code from the authenticator app, or a recovery code. */
    data class Code(val server: HttpUrl, val email: String, val challenge: String) : SignInStep
}

/** Why signing in failed, for a message the user can act on. */
enum class SignInError { ADDRESS, INSECURE, OFFLINE, NOT_OPENTODO, CREDENTIALS, CODE, LOCKED, TOKEN, READ_ONLY, STORAGE, PASSPHRASE, KEY_SET, REFUSED, EXPIRED, LIMITED, DEMO, OTHER }

/** The access token may not change anything, so ticking off could never work. */
class ReadOnlyToken : Exception("read-only token")

/** The account could not be written to the watch. */
class NotStored(cause: Throwable) : Exception(cause)

internal fun signInError(e: Throwable): SignInError = when {
    e is AddressException -> if (e.problem == AddressProblem.INSECURE) SignInError.INSECURE else SignInError.ADDRESS
    e is NotOpenTodo -> SignInError.NOT_OPENTODO
    e is InsecureConnection -> SignInError.INSECURE
    e is ReadOnlyToken -> SignInError.READ_ONLY
    e is LimitedAccess -> SignInError.LIMITED
    e is NotStored -> SignInError.STORAGE
    e is WrongPassphrase -> SignInError.PASSPHRASE
    e is UnusableKeySet -> SignInError.KEY_SET
    e is IOException -> SignInError.OFFLINE
    e is ApiError -> when {
        e.code == "invalid_credentials" -> SignInError.CREDENTIALS
        e.code == "mfa_code_invalid" -> SignInError.CODE
        e.code == "access_denied" -> SignInError.REFUSED
        e.code == "expired_token" || e.code == "invalid_grant" -> SignInError.EXPIRED
        e.code == "demo_restricted" -> SignInError.DEMO
        e.status == 429 -> SignInError.LOCKED
        e.status == 401 -> SignInError.TOKEN
        // Rejected before the password was even looked at, e.g. an e-mail address that is none.
        e.status == 400 -> SignInError.CREDENTIALS
        else -> SignInError.OTHER
    }
    else -> SignInError.OTHER
}

/**
 * Signs in with e-mail and password. Those only open a short session in which the watch creates an API token for
 * itself; the session is closed right after, the password is not kept. [created] gets the token as soon as it exists.
 */
internal suspend fun signIn(address: String, email: String, password: String, created: (Account) -> Unit): SignInStep {
    val server = serverAddress(address).getOrThrow()
    val answer = request(server, "POST", "auth/login", buildJsonObject {
        put("email", email.trim())
        put("password", password)
    })
    val body = answer.body as? JsonObject ?: throw NotOpenTodo()
    if (body.text("mfaRequired") == "true") {
        return SignInStep.Code(server, email.trim(), body.text("challenge") ?: throw NotOpenTodo())
    }
    return SignInStep.Done(newToken(server, email.trim(), answer.cookie ?: throw NotOpenTodo(), created))
}

/** Second step of [signIn]. Six digits are a code from the app, anything else is a recovery code. */
internal suspend fun signInCode(step: SignInStep.Code, input: String, created: (Account) -> Unit): Account {
    val code = input.filterNot { it.isWhitespace() }
    val answer = request(step.server, "POST", "auth/mfa", buildJsonObject {
        put("challenge", step.challenge)
        put(if (code.length == 6 && code.all { it.isDigit() }) "code" else "recoveryCode", code)
    })
    return newToken(step.server, step.email, answer.cookie ?: throw NotOpenTodo(), created)
}

/** Signs in with an API token created in the web app; that one stays valid after signing out. */
internal suspend fun signInToken(address: String, token: String): Account {
    val server = serverAddress(address).getOrThrow()
    val me = Api(server, token.trim()).me()
    if (!me.canWrite) throw ReadOnlyToken()
    return Account(server, me.name, token.trim(), tokenId = "", userId = me.id)
}

private suspend fun newToken(server: HttpUrl, email: String, cookie: String, created: (Account) -> Unit): Account {
    val caller = currentCoroutineContext()
    // To the end even if nobody waits any more: otherwise a token that nobody knows of would stay valid.
    return withContext(NonCancellable) {
        val auth = "Cookie" to cookie
        try {
            val name = buildJsonObject { put("name", deviceName()) }
            val answer = request(server, "POST", "tokens", name, auth).body as? JsonObject
            val secret = answer?.text("secret") ?: throw NotOpenTodo()
            // Without its id nobody could end this access any more.
            val id = (answer["token"] as? JsonObject)?.text("id")?.ifEmpty { null } ?: throw NotOpenTodo()
            val api = Api(server, secret)
            try {
                try {
                    // Writes to the disk.
                    withContext(Dispatchers.IO) { created(Account(server, email, secret, id, userId = "")) }
                } catch (e: Exception) {
                    throw NotStored(e)
                }
                val me = api.me()
                if (!me.canWrite) throw ReadOnlyToken()
                caller.ensureActive()
                Account(server, email, secret, id, me.id)
            } catch (e: Exception) {
                runCatching { api.deleteToken(id) }
                throw e
            }
        } finally {
            // The password's session; if this fails, it ends by itself.
            runCatching { request(server, "POST", "auth/logout", auth = auth) }
        }
    }
}
