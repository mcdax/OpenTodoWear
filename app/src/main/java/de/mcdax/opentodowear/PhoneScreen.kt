package de.mcdax.opentodowear

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val WIFI_WAIT_MS = 20_000L

/** A code left on the screen should not work for ever. */
private const val CODE_VALID_MS = 5 * 60_000L

/** What the phone is asked for, and what happens with it. */
internal sealed interface PhoneTask {
    val session: Session

    data class SignIn(override val session: Session) : PhoneTask

    /** Only the passphrase of [account]. */
    data class Unlock(override val session: Session, val repo: Repository, val account: Account, val onDone: () -> Unit) : PhoneTask
}

/** Shows a QR code that opens the page on the phone, and finishes by itself once the phone has sent what is needed. */
@Composable
internal fun PhoneScreen(task: PhoneTask, onWatch: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val texts = rememberTexts()
    var attempt by remember { mutableIntStateOf(0) }
    var url by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf<Int?>(null) }

    // The page is only served while the code is on screen; coming back shows a new one.
    LaunchedEffect(attempt, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            failed = null
            try {
                withWifi(context) { address ->
                    failed = if (address == null) R.string.phone_no_wifi else {
                        servePage(context, task, address, texts) { url = it }
                        R.string.phone_expired
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotStored) {
                failed = R.string.not_saved
            } catch (e: Exception) {
                // The Wi-Fi may be gone again before its address could be used.
                log("Page not served", e)
                failed = R.string.phone_no_wifi
            }
        }
    }

    val current = url
    if (current != null) CodePage(current) else {
        val wait = stringResource(R.string.phone_wait)
        val problem = failed?.let { stringResource(it) }
        val title = stringResource(if (task is PhoneTask.Unlock) R.string.unlock else R.string.sign_in_phone)
        val again = stringResource(R.string.try_again)
        val watch = stringResource(if (task is PhoneTask.Unlock) R.string.unlock_watch else R.string.sign_in_watch)
        Page {
            title(title)
            note(problem ?: wait, "state", live = true)
            if (problem != null) {
                button(again, icon = R.drawable.ic_sync) { attempt++ }
                button(watch, icon = R.drawable.ic_keyboard, onClick = onWatch)
            }
        }
    }
}

/** Shows a code with [onUrl] until the phone has finished with it or it has expired. */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun servePage(context: Context, task: PhoneTask, address: InetAddress, texts: Texts, onUrl: (String?) -> Unit) = coroutineScope {
    val finished = CompletableDeferred<Pair<Account, AccountKey?>>()
    var used = false
    val unlock = task as? PhoneTask.Unlock
    val session = task.session
    // Finished on the phone just as this screen was left.
    fun late(account: Account, key: AccountKey?) {
        if (unlock == null) session.unused(account) else unlock.repo.launch { unlock.repo.unlock(key) }
    }
    val signIn = PageSignIn(texts::error, unlock?.account, session::unused) { account, key ->
        if (!finished.complete(account to key)) late(account, key)
    }
    val page = withContext(Dispatchers.IO) { page(context, unlock != null).encodeToByteArray() }
    val server = withContext(Dispatchers.IO) { SignInServer(address, page, signIn::answer) }
    val job = launch { server.serve() }
    if (BuildConfig.DEBUG) android.util.Log.i(LOG, "sign-in page: ${server.url}")
    onUrl(server.url)
    try {
        val (account, key) = withTimeoutOrNull(CODE_VALID_MS) { finished.await() } ?: return@coroutineScope
        used = true
        // The phone was told that it is done: not to be stopped any more.
        withContext(NonCancellable) {
            // The page still has to get its answer before this screen and the server disappear.
            delay(700)
            if (unlock == null) session.start(account, key) else {
                unlock.repo.unlock(key)
                unlock.onDone()
            }
        }
    } finally {
        onUrl(null)
        job.cancel()
        server.close()
        signIn.close()
        finished.cancel()
        if (!used && !finished.isCancelled) finished.getCompleted().let { (account, key) -> late(account, key) }
    }
}

/**
 * Asks for Wi-Fi, which a watch next to its phone usually keeps switched off, and holds it while [block] runs.
 * [block] gets the watch's address there, or null.
 */
private suspend fun withWifi(context: Context, block: suspend kotlinx.coroutines.CoroutineScope.(InetAddress?) -> Unit) = coroutineScope {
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

private fun page(context: Context, unlock: Boolean): String {
    val names = mapOf(
        "page_title" to if (unlock) R.string.page_unlock_title else R.string.page_title,
        "page_intro" to if (unlock) R.string.page_unlock else R.string.page_intro, "page_done" to R.string.page_done,
        "page_lost" to R.string.page_lost, "page_key" to R.string.page_key, "server" to R.string.server,
        "server_example" to R.string.server_example, "email" to R.string.email, "password" to R.string.password,
        "api_token" to R.string.api_token, "code_why" to R.string.code_why, "sign_in" to R.string.sign_in,
        "signing_in" to R.string.signing_in, "use_token" to R.string.use_token, "use_password" to R.string.use_password,
        "page_unlock" to R.string.page_unlock, "passphrase" to R.string.passphrase, "unlock" to R.string.unlock,
        "unlocking" to R.string.unlocking, "later" to R.string.later,
    ).mapValues { context.getString(it.value) } + ("step" to if (unlock) "passphrase" else "account")
    val html = context.assets.open("signin.html").use { it.readBytes().decodeToString() }
    return fillPage(html, names, context.resources.configuration.locales[0].language)
}

@Composable
private fun CodePage(url: String) {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val matrix = remember(url) { qrMatrix(url) }
    val round = LocalConfiguration.current.isScreenRound
    val density = LocalDensity.current
    val title = stringResource(R.string.phone_scan)
    val status = stringResource(R.string.phone_wifi)
    val titleStyle = MaterialTheme.typography.titleSmall
    val statusStyle = MaterialTheme.typography.bodyExtraSmall
    val measurer = rememberTextMeasurer()
    val titleSize = remember(title, titleStyle) { measurer.measure(title, titleStyle, maxLines = 1).size }
    val statusHeight = remember(status, statusStyle) { measurer.measure(status, statusStyle, maxLines = 1).size.height * 2 }
    // The clock would sit on the title.
    ScreenScaffold(timeText = {}) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val layout = with(density) {
                qrLayout(
                    constraints.maxWidth, constraints.maxHeight, round, matrix.size,
                    titleHeight = titleSize.height, titleMinWidth = titleSize.width, statusHeight = statusHeight,
                    gap = 5.dp.roundToPx(), margin = 4.dp.roundToPx(),
                )
            }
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
        }
    }
}
