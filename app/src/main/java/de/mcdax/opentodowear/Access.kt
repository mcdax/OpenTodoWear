package de.mcdax.opentodowear

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * What [account] shows its server with every request. An API token lasts. The access of a device that was signed in in
 * the browser ends after an hour and is exchanged, with its refresh token, for a new pair; the old refresh token is used
 * up by that, so a pair that gets lost ends the sign-in. Hence one exchange at a time for the whole app, and no use of a
 * new pair before [save] has written it.
 */
class Access internal constructor(
    account: Account,
    private val save: (Account) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val pausesMs: List<Long> = listOf(0, 1_000, 3_000),
) {
    @Volatile var account: Account = account
        private set

    private val lock = Mutex()

    internal val renews: Boolean get() = account.refresh.isNotEmpty()

    /** For the next request. Throws an [ApiError] that is [ApiError.signedOut] if the server has ended the access. */
    internal suspend fun token(): String {
        val account = account
        return if (!renews || now() < account.expiresAt - EARLY_MS) account.token else renew(account.token)
    }

    /** The server no longer takes [used]. Somebody else may have exchanged it already. */
    internal suspend fun renew(used: String): String = lock.withLock {
        val old = account
        if (old.token != used) return@withLock old.token
        // To the end even if nobody waits any more: once the server has answered, only the new pair is of use.
        withContext(NonCancellable) {
            val pair = exchange(old)
            val new = old.copy(token = pair.token, refresh = pair.refresh, expiresAt = pair.expiresAt)
            try {
                withContext(Dispatchers.IO) { save(new) }
            } catch (e: Exception) {
                // Not signed out: the server takes the old refresh token again as long as the new access was not used.
                throw IOException("new access not stored", e)
            }
            account = new
            new.token
        }
    }

    /** When the answer got lost, the server gives a new one to the same request, for a few minutes. */
    private suspend fun exchange(old: Account): TokenPair {
        for (pause in pausesMs) {
            try {
                return once(old)
            } catch (e: IOException) {
                // These have not reached the server, so there is no answer to get.
                if (e is UnknownHostException || e is ConnectException || e is InsecureConnection) throw e
                log("Access not renewed", e)
            }
            delay(pause)
        }
        return once(old)
    }

    private suspend fun once(old: Account): TokenPair = try {
        tokenPair(old.server, "refresh_token", "refresh_token", old.refresh, now)
    } catch (e: ApiError) {
        // The only answer that ends a sign-in; the others pass.
        throw if (e.code == "invalid_grant") ApiError(401, e.code, e.message.orEmpty()) else e
    }

    private companion object {
        const val EARLY_MS = 60_000L
    }
}

/** What a server gives to a device. [full]: for reading and writing, in all workspaces. */
internal class TokenPair(val token: String, val refresh: String, val expiresAt: Long, val full: Boolean)

/** `device/token`: [value], in the field [name], for a new pair. */
internal suspend fun tokenPair(server: HttpUrl, grant: String, name: String, value: String, now: () -> Long): TokenPair {
    val answer = request(server, "POST", "device/token", buildJsonObject {
        put("grant_type", grant)
        put(name, value)
    }).body as? JsonObject ?: throw NotOpenTodo()
    return TokenPair(
        answer.text("access_token") ?: throw NotOpenTodo(),
        answer.text("refresh_token") ?: throw NotOpenTodo(),
        now() + (answer.long("expires_in") ?: throw NotOpenTodo()) * 1_000,
        full = answer.text("scope") == "full" && answer.isNull("workspaces"),
    )
}

/** Ends the access of a device; the server takes a refresh token for this that has been exchanged, too. */
internal suspend fun signOutDevice(server: HttpUrl, refresh: String) {
    request(server, "POST", "device/sign-out", buildJsonObject { put("refresh_token", refresh) })
}
