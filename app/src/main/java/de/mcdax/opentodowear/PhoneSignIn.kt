package de.mcdax.opentodowear

import kotlinx.coroutines.CancellationException

/** Whom the phone wants to sign in, for the question on the watch. [name]: null for an API token, which does not say whose it is. */
internal data class Who(val name: String?, val server: String)

/**
 * What the phone's questions lead to: signs in, asks for the second factor and the passphrase of an encrypted account in
 * between, and reports problems in words. [unlock]: this account is signed in already, only its passphrase is missing.
 * [confirm] asks on the watch whether to go on; somebody who only saw the code cannot answer that. [valid]: the code still
 * works. [finish] stores the account and returns whether the watch has a question left. [onCreated]: the server has given
 * access that is not in use yet. [onUnused]: signed in, but it came to nothing.
 */
internal class PageSignIn(
    private val words: (SignInError) -> String,
    private val unlock: Account? = null,
    private val confirm: suspend (Who) -> Boolean,
    private val valid: () -> Boolean = { true },
    private val onCreated: (Account) -> Unit = {},
    private val onUnused: (Account) -> Unit = {},
    private val finish: suspend (Account, AccountKey?) -> Boolean,
) {
    private class Denied : Exception()

    private val confirmed = HashSet<Who>()
    private var code: SignInStep.Code? = null

    /** Signed in, waiting for the passphrase. */
    private var locked: Account? = unlock
    private var closed = false

    suspend fun answer(request: PageRequest): PageAnswer {
        val waiting = code
        return try {
            val account = locked
            when {
                account != null -> when {
                    request.passphrase.isNotEmpty() -> done(account, unlockAccount(Api(account.server, account.token), request.passphrase))
                    request.skip && unlock == null -> done(account, null)
                    else -> PageAnswer("passphrase")
                }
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

    private fun address(server: String) = serverAddress(server).getOrThrow().toString().removePrefix("https://").trimEnd('/')

    /** Once for every account and server; a mistyped password does not ask again. */
    private suspend fun ask(who: Who) {
        if (who in confirmed) return
        if (!confirm(who)) throw Denied()
        confirmed += who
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

    private suspend fun done(account: Account, key: AccountKey?): PageAnswer {
        // From here on it is up to [finish] what becomes of the account, also if it cannot be stored.
        synchronized(this) {
            if (closed || !valid()) throw CancellationException("too late")
            locked = unlock
        }
        return PageAnswer(if (finish(account, key)) "watch" else "done")
    }

    /** Nobody waits for the phone any more. */
    @Synchronized fun close() {
        if (closed) return
        closed = true
        if (unlock == null) locked?.let(onUnused)
        locked = null
    }
}
