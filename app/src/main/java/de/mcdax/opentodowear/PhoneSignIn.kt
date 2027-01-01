package de.mcdax.opentodowear

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

/** Until a page that waits for the end of a sign-in on the server's page hears that it goes on; longer every time, as there are only [ROUNDS]. */
private const val HOLD_MS = 20_000L

/** Whom the phone wants to sign in, for the question on the watch. [name]: null for an API token, which does not say whose it is. */
internal data class Who(val name: String?, val server: String)

/**
 * What the phone's questions lead to: signs in, asks for the second factor and the passphrase of an encrypted account in
 * between, and reports problems in words. [unlock]: this account is signed in already, only its passphrase is missing.
 * [confirm] asks on the watch whether to go on; somebody who only saw the code cannot answer that. [valid]: the code still
 * works. [finish] stores the account and returns whether the watch has a question left. [onCreated]: the server has given
 * access that is not in use yet. [onUnused]: signed in, but it came to nothing.
 *
 * A sign-in on the server's own page runs in [scope] next to the questions: its end does not depend on the phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PageSignIn(
    private val scope: CoroutineScope,
    private val words: (SignInError) -> String,
    private val unlock: Account? = null,
    private val confirm: suspend (Who) -> Boolean,
    private val valid: () -> Boolean = { true },
    private val onCreated: (Account) -> Unit = {},
    private val onUnused: (Account) -> Unit = {},
    private val api: (Account) -> Api = { Api(it.server, it.token) },
    private val device: suspend (HttpUrl) -> DeviceCode = { deviceCode(it) },
    private val holdMs: Long = HOLD_MS,
    private val finish: suspend (Account, AccountKey?) -> Boolean,
) {
    private class Denied : Exception()

    private val confirmed = HashSet<Who>()
    private var code: SignInStep.Code? = null

    /** Signed in, waiting for the passphrase. */
    @Volatile private var locked: Account? = unlock
    @Volatile private var closed = false

    /** What the server that was asked about can do. */
    private var ways: Ways? = null
    private var browser: Browser? = null

    /** A sign-in on the server's page; [end] is what the phone is told then. */
    private class Browser(val code: DeviceCode, val end: Deferred<PageAnswer>) {
        var waits = 0
    }

    private val shown = MutableStateFlow<String?>(null)
    private val over = CompletableDeferred<PageAnswer>()

    /** The code to compare with the one on the server's page, while somebody is to approve it there. */
    val comparing: StateFlow<String?> = shown

    /** The last answer, if a sign-in on the server's page has led to it. The phone may not have asked for it yet. */
    val settled: Deferred<PageAnswer> = over

    suspend fun answer(request: PageRequest): PageAnswer {
        val waiting = code
        return try {
            if (request.wait) browser?.let { return waitFor(it) }
            if (!request.ways && !request.browser) {
                // Another way was chosen, unless this one has just come to its end.
                browser?.end?.run { cancel(); join() }
                browser = null
            }
            if (over.isCompleted) return over.getCompleted()
            val account = locked
            when {
                account != null -> when {
                    request.passphrase.isNotEmpty() -> done(account, unlockAccount(api(account), request.passphrase))
                    request.skip && unlock == null -> done(account, null)
                    else -> PageAnswer("passphrase")
                }
                request.ways -> {
                    if (request.server.isNotEmpty()) look(request.server)
                    offer(ways ?: return PageAnswer("server"))
                }
                request.browser || request.wait -> ways?.let { onPage(it) } ?: PageAnswer("server")
                request.code.isNotEmpty() && waiting != null -> signedIn(signInCode(waiting, request.code, onCreated))
                request.token.isNotEmpty() -> {
                    // Whose it is only the server knows, and that must not learn of it before somebody has said yes.
                    ask(Who(null, address(request.server)))
                    signedIn(signInToken(request.server, request.token))
                }
                else -> {
                    // An address that cannot be used is reported before anybody is asked about it.
                    ask(Who(request.email.trim(), address(request.server)))
                    when (val step = signIn(request.server, request.email, request.password, onCreated)) {
                        is SignInStep.Done -> signedIn(step.account)
                        is SignInStep.Code -> { code = step; PageAnswer("code") }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Denied) {
            PageAnswer("denied")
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

    private fun address(server: String) = shownAddress(serverAddress(server).getOrThrow())

    /** Asks the server what it can do. Nobody has said yes to this one yet, but it learns no more than that somebody is there. */
    private suspend fun look(server: String) {
        browser?.end?.cancel()
        browser = null
        ways = null
        ways = waysOf(serverAddress(server).getOrThrow())
    }

    /** Single sign-on only works on the server's page, so that comes first; otherwise it is one of the other ways. */
    private suspend fun offer(ways: Ways): PageAnswer {
        val others = PageAnswer("account", server = shownAddress(ways.server), browser = ways.browser, password = ways.password)
        if (!ways.browser || ways.sso == null && browser == null) return others
        return try {
            onPage(ways)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("No sign-in on the server's page", e)
            others.copy(message = words(signInError(e)))
        }
    }

    private suspend fun onPage(ways: Ways): PageAnswer {
        val running = browser?.takeUnless { it.end.isCancelled } ?: device(ways.server).let { code ->
            shown.value = code.code
            // Begun at once, so that it also tidies up if it is cancelled at once.
            Browser(code, scope.async(start = CoroutineStart.UNDISPATCHED) { end(code) }).also { if (closed) it.end.cancel() else browser = it }
        }
        return PageAnswer(
            "browser", server = shownAddress(ways.server), sso = ways.sso.orEmpty(), url = running.code.page, code = running.code.code,
            browser = true, password = ways.password,
        )
    }

    private suspend fun waitFor(browser: Browser): PageAnswer =
        withTimeoutOrNull(holdMs * ++browser.waits) { browser.end.await() } ?: onPage(checkNotNull(ways))

    /** From the approval to the last answer, or to the passphrase. */
    private suspend fun end(code: DeviceCode): PageAnswer {
        val answer = try {
            // Somebody else may have scanned the code first, and would bring an account of their own.
            val account = code.signIn(onCreated, onUnused) { confirm(Who(it.email, shownAddress(it.server))) }
            if (account != null) signedIn(account) else PageAnswer("denied")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Sign-in on the server's page failed", e)
            val error = signInError(e)
            val state = when (error) {
                SignInError.REFUSED -> "refused"
                SignInError.EXPIRED -> "expired"
                SignInError.LIMITED -> "limited"
                else -> "failed"
            }
            PageAnswer(state, words(error))
        } finally {
            shown.value = null
        }
        if (answer.last) over.complete(answer)
        return answer
    }

    /** Once for every account and server; a mistyped password does not ask again. */
    private suspend fun ask(who: Who) {
        if (who in confirmed) return
        if (!confirm(who)) throw Denied()
        confirmed += who
    }

    private suspend fun signedIn(account: Account): PageAnswer {
        hold(account)
        val encrypted = try {
            api(account).me().encrypted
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

    private suspend fun done(account: Account, key: AccountKey?): PageAnswer {
        // From here on it is up to [finish] what becomes of the account, also if it cannot be stored.
        synchronized(this) {
            if (closed || !valid()) throw CancellationException("too late")
            locked = unlock
        }
        // To the end, so that it is known how it ended.
        return PageAnswer(if (withContext(NonCancellable) { finish(account, key) }) "watch" else "done")
    }

    /** Nobody waits for the phone any more. */
    @Synchronized fun close() {
        if (closed) return
        closed = true
        browser?.end?.cancel()
        if (unlock == null) locked?.let(onUnused)
        locked = null
    }
}
