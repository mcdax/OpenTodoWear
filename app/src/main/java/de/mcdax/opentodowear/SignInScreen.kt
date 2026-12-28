package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Choice between the phone, where typing is easy, and the watch. */
@Composable
internal fun WelcomeScreen(onPhone: () -> Unit, onWatch: () -> Unit) {
    val name = stringResource(R.string.app_name)
    val what = stringResource(R.string.welcome)
    val phone = stringResource(R.string.sign_in_phone)
    val watch = stringResource(R.string.sign_in_watch)
    Page {
        title(name)
        note(what)
        button(phone, icon = R.drawable.ic_phone, colors = { ButtonDefaults.buttonColors() }, onClick = onPhone)
        button(watch, icon = R.drawable.ic_keyboard, onClick = onWatch)
    }
}

/** The passphrase of an encrypted account, typed on the phone or here. */
@Composable
internal fun UnlockScreen(repo: Repository, onPhone: () -> Unit, onDone: () -> Unit) {
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<SignInError?>(null) }
    val scope = rememberCoroutineScope()
    val list = rememberTransformingLazyColumnState()
    val texts = rememberTexts()
    val input = rememberTextInput(trim = false, prose = false) { typed ->
        error = null
        busy = true
        scope.launch {
            try {
                repo.unlock(typed)
                onDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Not unlocked", e)
                error = signInError(e)
            } finally {
                busy = false
            }
        }
    }
    val title = stringResource(R.string.unlock)
    val why = stringResource(R.string.unlock_why)
    val unlocking = stringResource(R.string.unlocking)
    val passphrase = stringResource(R.string.passphrase)
    val phone = stringResource(R.string.unlock_phone)
    val watch = stringResource(R.string.unlock_watch)
    val problem = error?.let(texts::error)
    val red = MaterialTheme.colorScheme.error
    LaunchedEffect(busy, error) { if (busy || error != null) list.animateScrollToItem(0) }
    Page(list) {
        title(title)
        note(if (busy) unlocking else problem ?: why, "state", red.takeIf { problem != null && !busy }, live = true)
        button(phone, icon = R.drawable.ic_phone, enabled = !busy, colors = { ButtonDefaults.buttonColors() }, onClick = onPhone)
        button(watch, icon = R.drawable.ic_keyboard, enabled = !busy) { input.type(passphrase) }
    }
}

/** Server, e-mail and password (or an API token) typed on the watch. */
@Composable
internal fun SignInScreen(session: Session) {
    var server by rememberSaveable { mutableStateOf(session.accounts.lastServer.removePrefix("https://").removeSuffix("/")) }
    var email by rememberSaveable { mutableStateOf(session.accounts.lastEmail.takeIf { '@' in it }.orEmpty()) }
    // Not saved: a password does not belong in the system's saved state.
    var password by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var withToken by rememberSaveable { mutableStateOf(false) }
    var code by remember { mutableStateOf<SignInStep.Code?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<SignInError?>(null) }
    val scope = rememberCoroutineScope()
    val list = rememberTransformingLazyColumnState()
    val texts = rememberTexts()

    fun run(block: suspend () -> Unit) {
        error = null
        busy = true
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Sign-in failed", e)
                error = signInError(e)
                // An expired challenge cannot be answered any more: back to the password.
                if (e is ApiError && e.status == 401 && e.code != "mfa_code_invalid") code = null
            } finally {
                busy = false
            }
        }
    }

    val serverInput = rememberTextInput(prose = false) { server = it.filterNot(Char::isWhitespace); error = null }
    val emailInput = rememberTextInput(prose = false) { email = it.filterNot(Char::isWhitespace); error = null }
    val passwordInput = rememberTextInput(trim = false, prose = false) { password = it; error = null }
    val tokenInput = rememberTextInput(prose = false) { token = it.filterNot(Char::isWhitespace); error = null }
    val codeInput = rememberTextInput(prose = false) { typed -> code?.let { step -> run { session.start(signInCode(step, typed, session.accounts::keepSpare)) } } }

    val title = stringResource(R.string.sign_in)
    val serverTitle = stringResource(R.string.server)
    val serverExample = stringResource(R.string.server_example)
    val emailTitle = stringResource(R.string.email)
    val passwordTitle = stringResource(R.string.password)
    val tokenTitle = stringResource(R.string.api_token)
    val none = stringResource(R.string.not_set)
    val switch = stringResource(if (withToken) R.string.use_password else R.string.use_token)
    val again = stringResource(R.string.try_again)
    val signingIn = stringResource(R.string.signing_in)
    val codeTitle = stringResource(R.string.code)
    val codeWhy = stringResource(R.string.code_why)
    val problem = error?.let(texts::error)
    val red = MaterialTheme.colorScheme.error

    if (code != null) {
        Page {
            title(codeTitle)
            note(if (busy) signingIn else problem ?: codeWhy, "state", red.takeIf { problem != null && !busy }, live = true)
            button(codeTitle, key = "code", icon = R.drawable.ic_keyboard, enabled = !busy, colors = { ButtonDefaults.buttonColors() }) { codeInput.type(codeTitle) }
        }
        return
    }
    val ready = server.isNotEmpty() && if (withToken) token.isNotEmpty() else email.isNotEmpty() && password.isNotEmpty()
    fun submit() = run {
        if (withToken) session.start(signInToken(server, token))
        else when (val step = signIn(server, email, password, session.accounts::keepSpare)) {
            is SignInStep.Done -> session.start(step.account)
            is SignInStep.Code -> code = step
        }
    }
    // Nothing to correct: the same entries may work the next time.
    val retry = error in setOf(SignInError.OFFLINE, SignInError.LOCKED, SignInError.STORAGE, SignInError.OTHER)
    // The button is at the end, the answer at the top.
    LaunchedEffect(busy, error) { if (busy || error != null) list.animateScrollToItem(0) }
    Page(list, edge = {
        EdgeAction(title, enabled = ready && !busy) { submit() }
    }) {
        title(title)
        if (busy) note(signingIn, "state", live = true) else if (problem != null) note(problem, "state", red, live = true)
        if (retry && ready && !busy) button(again, icon = R.drawable.ic_sync) { submit() }
        button(serverTitle, icon = R.drawable.ic_server, value = server.ifEmpty { serverExample }, enabled = !busy) { serverInput.type(serverTitle) }
        if (withToken) {
            button(tokenTitle, icon = R.drawable.ic_key, value = if (token.isEmpty()) none else "••••••••", enabled = !busy) { tokenInput.type(tokenTitle) }
        } else {
            button(emailTitle, icon = R.drawable.ic_mail, value = email.ifEmpty { none }, enabled = !busy) { emailInput.type(emailTitle) }
            button(passwordTitle, icon = R.drawable.ic_key, value = if (password.isEmpty()) none else "••••••••", enabled = !busy) { passwordInput.type(passwordTitle) }
        }
        // Without a surface of its own, and further from the edge button than from the row above: 7 dp lower is the middle.
        button(switch, key = "switch", colors = { ButtonDefaults.childButtonColors() }, enabled = !busy, lower = 7.dp) { withToken = !withToken; error = null }
    }
}
