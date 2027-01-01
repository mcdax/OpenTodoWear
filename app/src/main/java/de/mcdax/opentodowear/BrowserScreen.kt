package de.mcdax.opentodowear

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Keeps the sign-in while the screen is built anew, and ends it when the user goes back. */
internal class AgainModel(session: Session, known: Account) : ViewModel() {
    val signIn = SignInAgain(known, session.accounts::keepSpare, session::unused) { session.start(it) }
    private var job: Job? = null

    init {
        start()
    }

    /** With a new code. */
    fun start() {
        job?.cancel()
        job = viewModelScope.launch { signIn.run() }
    }
}

/** The access has ended, but the server is known: the code opens its page right away. [other] is shown if it has none. */
@Composable
internal fun SignInAgainScreen(session: Session, onOther: () -> Unit, other: @Composable () -> Unit) {
    val known = session.account ?: return other()
    val model = viewModel { AgainModel(session, known) }
    val state by model.signIn.state.collectAsState()
    val question by model.signIn.question.collectAsState()
    val current = state
    val asked = question
    if (BuildConfig.DEBUG) {
        val context = LocalContext.current
        LaunchedEffect(current) { DebugRelay.show(context, (current as? SignInAgain.State.Code)?.page) }
    }
    if (asked != null || current is SignInAgain.State.Code) KeepScreenOn()
    when {
        asked != null -> QuestionPage(asked)
        current is SignInAgain.State.Code -> key(current) {
            CodePage(
                current.page, stringResource(R.string.sign_in_again), current.code,
                MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace), stringResource(R.string.sign_in_other), onOther = onOther,
            )
        }
        current == SignInAgain.State.Other -> other()
        else -> StoppedPage(current as? SignInAgain.State.Stopped, model::start, onOther)
    }
}

/** [stopped]: null while the server is asked. */
@Composable
private fun StoppedPage(stopped: SignInAgain.State.Stopped?, start: () -> Unit, onOther: () -> Unit) {
    val context = LocalContext.current
    val error = stopped?.why
    val title = stringResource(if (error == SignInError.LIMITED) R.string.error_limited_title else R.string.sign_in_again)
    val text = when {
        stopped == null -> stringResource(R.string.phone_connecting)
        error == null -> stringResource(R.string.phone_denied)
        else -> Texts(context).error(error)
    }
    val new = stringResource(R.string.phone_new_code)
    val other = stringResource(R.string.sign_in_other)
    Page {
        title(title)
        note(text, "state", live = true)
        if (stopped != null) button(new, icon = R.drawable.ic_sync, colors = { ButtonDefaults.buttonColors() }, onClick = start)
        button(other, icon = R.drawable.ic_phone, onClick = onOther)
    }
}
