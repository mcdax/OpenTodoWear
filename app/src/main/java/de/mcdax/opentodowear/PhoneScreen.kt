package de.mcdax.opentodowear

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress

private const val WIFI_WAIT_MS = 20_000L

/** What the phone is asked for, and what happens with it. */
internal sealed interface PhoneTask {
    val session: Session

    data class SignIn(override val session: Session) : PhoneTask

    /** Only the passphrase of [account]. */
    data class Unlock(override val session: Session, val repo: Repository, val account: Account) : PhoneTask
}

/** Keeps the conversation with the phone while the screen is built anew, and ends it when the user goes back. */
internal class PhoneModel(task: PhoneTask) : ViewModel() {
    private val session = task.session
    private val context = session.context
    private val texts = Texts(context)

    val controller = PhoneController(
        session.scope, DebugRelay.relays ?: RELAYS,
        unlock = task is PhoneTask.Unlock,
        language = context.getString(R.string.page_language),
        now = SystemClock::elapsedRealtime,
        signIn = { confirm, valid ->
            when (task) {
                is PhoneTask.SignIn -> PageSignIn(session.scope, texts::error, null, confirm, valid, session.accounts::keepSpare, session::unused) { account, key ->
                    session.start(account, key)
                    session.switching.value?.account?.token == account.token
                }
                is PhoneTask.Unlock -> PageSignIn(session.scope, texts::error, task.account, confirm, valid, api = session::apiOf) { _, key ->
                    task.repo.unlock(key)
                    false
                }
            }
        },
        wifi = { block -> withWifi(context, block) },
        file = { name -> context.assets.open("signin/$name").use { it.readBytes() } },
    )

    override fun onCleared() = controller.close()
}

/** Shows a QR code that opens the page on the phone, and follows what happens there. [onDone]: nothing is left to do. */
@Composable
internal fun PhoneScreen(task: PhoneTask, onWatch: () -> Unit, onDone: () -> Unit) {
    val model = viewModel { PhoneModel(task) }.controller
    val owner = LocalLifecycleOwner.current
    val state by model.state.collectAsState()
    val question by model.question.collectAsState()
    DisposableEffect(model, owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) model.show(true) else if (event == Lifecycle.Event.ON_STOP) model.show(false)
        }
        model.enter()
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            model.leave()
        }
    }
    val current = state
    val asked = question
    if (BuildConfig.DEBUG) {
        val context = LocalContext.current
        LaunchedEffect(current) { DebugRelay.show(context, (current as? PhoneState.Code)?.url) }
    }
    LaunchedEffect(current) { if (current == PhoneState.Done) onDone() }
    if (asked != null || current is PhoneState.Code || current == PhoneState.OnPhone || current is PhoneState.Compare) KeepScreenOn()
    if (current is PhoneState.Code) NoScreenshots()
    val unlock = task is PhoneTask.Unlock
    when {
        asked != null -> QuestionPage(asked)
        current is PhoneState.Code -> key(current) {
            val local = current.way == Way.WIFI
            CodePage(
                current.url, stringResource(R.string.phone_scan), stringResource(if (local) R.string.phone_wifi else R.string.phone_any_network),
                MaterialTheme.typography.bodyExtraSmall, stringResource(if (local) R.string.phone_over_internet else R.string.phone_on_wifi),
                statusLines = if (local) 2 else 1,
            ) { model.start(if (local) Way.INTERNET else Way.WIFI) }
        }
        current is PhoneState.Compare -> ComparePage(current.code)
        else -> StatePage(current, unlock, onWatch, model::start)
    }
}

/** The app is still the one that decides; the phone cannot answer this. */
@Composable
internal fun QuestionPage(question: Question) {
    val title = stringResource(R.string.phone_question)
    val name = question.who.name
    val who = if (name == null) stringResource(R.string.phone_question_token, question.who.server)
    else stringResource(R.string.phone_question_who, name, question.who.server)
    val yes = stringResource(R.string.sign_in)
    val no = stringResource(R.string.phone_question_no)
    // Whoever is about to touch the screen for something else must not say yes by accident.
    var ready by remember(question) { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(question) {
        // Everybody looks at the phone at this moment.
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        delay(500)
        ready = true
    }
    Page {
        title(title)
        note(who, "who", live = true)
        button(yes, icon = R.drawable.ic_check, colors = { ButtonDefaults.buttonColors() }) { if (ready) question.answer.complete(true) }
        button(no, icon = R.drawable.ic_clear) { if (ready) question.answer.complete(false) }
    }
}

/** While somebody is on the server's page. That the codes are the same is what tells this watch from somebody else's device. */
@Composable
private fun ComparePage(code: String) {
    val title = stringResource(R.string.compare)
    val why = stringResource(R.string.compare_why)
    Page {
        title(title)
        entry("code") { modifier, transformation ->
            BasicText(
                code, modifier.fading(transformation), maxLines = 1, softWrap = false,
                // Always on one line, whatever font size is set: it has to be compared at a glance.
                autoSize = TextAutoSize.StepBased(minFontSize = 14.sp, maxFontSize = 30.sp),
                style = MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onBackground, textAlign = TextAlign.Center,
                ),
            )
        }
        note(why, live = true)
    }
}

@Composable
private fun StatePage(state: PhoneState, unlock: Boolean, onWatch: () -> Unit, start: (Way) -> Unit) {
    val title = stringResource(if (state == PhoneState.OnPhone) R.string.phone_continue else if (state == PhoneState.Stopped(Stop.LIMITED)) R.string.error_limited_title else if (unlock) R.string.unlock else R.string.sign_in_phone)
    val stopped = (state as? PhoneState.Stopped)?.why
    val text = (state as? PhoneState.Stopped)?.message?.ifEmpty { null } ?: stringResource(
        when (state) {
            is PhoneState.Connecting -> if (state.way == Way.WIFI) R.string.phone_wait else R.string.phone_connecting
            is PhoneState.Stopped -> when (state.why) {
                Stop.NO_RELAY -> R.string.phone_no_relay
                Stop.NO_WIFI -> R.string.phone_no_wifi
                Stop.EXPIRED -> R.string.phone_expired
                Stop.DENIED -> R.string.phone_denied
                Stop.TAKEN -> R.string.phone_taken
                Stop.FAILED -> R.string.phone_failed
                Stop.LIMITED -> R.string.error_limited
            }
            PhoneState.Done -> R.string.phone_done
            else -> if (unlock) R.string.phone_unlock_why else R.string.phone_continue_why
        },
    )
    val again = stringResource(R.string.try_again)
    val new = stringResource(R.string.phone_new_code)
    val wifi = stringResource(if (unlock) R.string.phone_unlock_wifi else R.string.phone_show_wifi)
    val trusted = stringResource(R.string.phone_trusted)
    val internet = stringResource(R.string.phone_over_internet)
    val watch = stringResource(if (unlock) R.string.unlock_watch else R.string.sign_in_watch)
    Page {
        title(title)
        note(text, "state", live = true)
        when (stopped) {
            null -> if (state == PhoneState.OnPhone) button(new, icon = R.drawable.ic_sync) { start(Way.INTERNET) }
            Stop.NO_RELAY -> {
                button(again, icon = R.drawable.ic_sync) { start(Way.INTERNET) }
                button(wifi, icon = R.drawable.ic_phone, value = trusted) { start(Way.WIFI) }
            }
            Stop.NO_WIFI -> {
                button(again, icon = R.drawable.ic_sync) { start(Way.WIFI) }
                button(internet, icon = R.drawable.ic_phone) { start(Way.INTERNET) }
            }
            else -> button(new, icon = R.drawable.ic_sync) { start(Way.INTERNET) }
        }
        if (stopped != null) button(watch, icon = R.drawable.ic_keyboard, onClick = onWatch)
    }
}

@Composable
internal fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/** The code has a key in it, which does not belong in a screenshot or a recording. Those of a debug build are for the tests. */
@Composable
private fun NoScreenshots() {
    if (BuildConfig.DEBUG) return
    val window = LocalActivity.current?.window ?: return
    DisposableEffect(window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

/**
 * Asks for Wi-Fi, which a watch next to its phone usually keeps switched off, and holds it while [block] runs.
 * [block] gets the watch's address there, or null.
 */
private suspend fun withWifi(context: Context, block: suspend (InetAddress?) -> Unit) {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val found = CompletableDeferred<InetAddress>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            properties.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.let(found::complete)
        }
    }
    val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        // Also a Wi-Fi without internet will do, a phone in the same one reaches the watch.
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED).build()
    manager.requestNetwork(request, callback)
    try {
        block(withTimeoutOrNull(WIFI_WAIT_MS) { found.await() })
    } finally {
        manager.unregisterNetworkCallback(callback)
    }
}

/** The arrow that shows that the page goes on. */
private val CUE = 14.dp

/** [url] as a QR code, with [title] above and [status] below it, and the way to something [other] further down. */
@Composable
internal fun CodePage(url: String, title: String, status: String, statusStyle: TextStyle, other: String, statusLines: Int = 1, onOther: () -> Unit) {
    val matrix = remember(url) { qrMatrix(url) }
    val round = LocalConfiguration.current.isScreenRound
    val density = LocalDensity.current
    val titleStyle = MaterialTheme.typography.titleSmall
    val measurer = rememberTextMeasurer()
    val titleSize = remember(title, titleStyle) { measurer.measure(title, titleStyle, maxLines = 1).size }
    val statusLine = remember(status, statusStyle) { measurer.measure(status, statusStyle, maxLines = 1, softWrap = false).size }
    val statusHeight = statusLine.height * statusLines
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    // The clock would sit on the title.
    ScreenScaffold(scrollState = scroll, timeText = {}) {
        BoxWithConstraints(
            Modifier.fillMaxSize().requestFocusOnHierarchyActive()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scroll), focus),
        ) {
            val screen = maxHeight

            val layout = with(density) {
                qrLayout(
                    constraints.maxWidth, constraints.maxHeight, round, matrix.size,
                    titleHeight = titleSize.height, titleMinWidth = titleSize.width, statusHeight = statusHeight,
                    gap = 5.dp.roundToPx(), margin = 4.dp.roundToPx(),
                    // In two lines a bit more than half, as the words rarely split evenly.
                    statusMinWidth = if (statusLines > 1) (statusLine.width * 0.6f).toInt() else statusLine.width, below = CUE.roundToPx(),
                )
            }
            Column(Modifier.fillMaxSize().verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally) {
                // As large as the display, so that the code is as easy to scan as if nothing came below it.
                Box(Modifier.fillMaxWidth().height(screen)) {
                    fun Modifier.top(top: Int) = align(Alignment.TopCenter).offset { IntOffset(0, top) }
                    if (layout.titleTop != null) {
                        Text(title, Modifier.top(layout.titleTop).width(with(density) { layout.titleWidth.toDp() }), style = titleStyle, textAlign = TextAlign.Center, maxLines = 1)
                    }
                    Canvas(Modifier.top(layout.codeTop).size(with(density) { layout.side.toDp() }).semantics { contentDescription = title }) {
                        val m = layout.module
                        drawRoundRect(Color.White, size = Size(layout.side.toFloat(), layout.side.toFloat()), cornerRadius = CornerRadius(2f * m))
                        for (y in 0 until matrix.size) for (x in 0 until matrix.size) {
                            if (matrix.dark(x, y)) {
                                drawRect(Color.Black, Offset(((x + QR_QUIET_ZONE) * m).toFloat(), ((y + QR_QUIET_ZONE) * m).toFloat()), Size(m.toFloat(), m.toFloat()))
                            }
                        }
                    }
                    Text(
                        status, Modifier.top(layout.statusTop).width(with(density) { layout.statusWidth.toDp() }),
                        style = statusStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    // There is more below.
                    Icon(
                        iconPainter(R.drawable.ic_expand), contentDescription = null,
                        Modifier.top(layout.statusTop + statusHeight).size(CUE), tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Button(
                    onClick = onOther, modifier = Modifier.fillMaxWidth(0.86f),
                    shape = cardShape(), colors = quietColors(),
                    icon = { Icon(iconPainter(R.drawable.ic_phone), contentDescription = null, Modifier.size(ButtonDefaults.IconSize)) },
                ) { Text(other, maxLines = 3, overflow = TextOverflow.Ellipsis) }
                Spacer(Modifier.height(screen * 0.3f))
            }
        }
    }
}
