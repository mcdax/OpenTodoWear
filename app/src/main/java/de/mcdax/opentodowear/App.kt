package de.mcdax.opentodowear

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.ConfirmationDialog
import androidx.wear.compose.material3.ConfirmationDialogDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeSource
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.TimeTextDefaults
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.LocalTime

/** Addresses of the screens; ids come from the server and are escaped. */
internal object Routes {
    const val HOME = "home"
    const val MENU = "menu"
    const val SETTINGS = "settings"
    const val LOOK = "look"
    const val FOCUS = "focus"
    const val HABITS = "habits"
    const val UNLOCK = "unlock"
    fun startFocus(id: String) = "startfocus/${Uri.encode(id)}"
    fun list(ref: ListRef) = "list/${ref.kind}?id=${Uri.encode(ref.id)}"
    fun browse(what: Browse) = "browse/$what"
    fun task(id: String) = "task/${Uri.encode(id)}"
    fun habit(id: String) = "habit/${Uri.encode(id)}"
    fun comments(id: String) = "comments/${Uri.encode(id)}"
    /** Not for an account that is locked, whose tasks nobody is to see; a notification may still ask for it. */
    fun showsTask(route: String) = listOf("task/", "comments/", "startfocus/", "habit/", HABITS).any(route::startsWith)
    fun add(ref: ListRef, parent: String? = null, line: String? = null, dictate: Boolean = false) =
        "add/${ref.kind}?id=${Uri.encode(ref.id)}&parent=${Uri.encode(parent.orEmpty())}&line=${Uri.encode(line.orEmpty())}&dictate=${if (dictate) 1 else 0}"
}

/** [open]: a screen a tile or complication asked for; reset once it is shown. */
@Composable
internal fun App(session: Session, open: MutableStateFlow<String?>) {
    val settings by session.settings.flow.collectAsState()
    val ready by session.ready.collectAsState()
    val repo by session.repository.collectAsState()
    val switching by session.switching.collectAsState()
    WristTheme(settings.look) {
        AppScaffold(timeText = { if (settings.showTime) Clock() }) {
            val current = repo
            when {
                // Behind the splash screen.
                !ready -> Unit
                current == null -> {
                    // What a tap asked for before signing in must not open, or even listen, long after it.
                    val wanted by open.collectAsState()
                    LaunchedEffect(wanted) { open.value = null }
                    SignInNav(session)
                }
                // Another account starts at its own menu, not on a page of the one before.
                else -> key(current) { SignedIn(session, current, open) }
            }
            SwitchDialog(session, switching)
            SignedInDialog(session)
        }
    }
}

/** Signed in as somebody else while changes of the account before have not been sent: they would be lost. */
@Composable
private fun SwitchDialog(session: Session, switching: Switching?) {
    val shown = remember(switching != null) { switching }
    val waiting = (switching ?: shown)?.waiting ?: 0
    AlertDialog(
        visible = switching != null,
        onDismissRequest = session::keepAccount,
        title = { Text(stringResource(R.string.switch_question), textAlign = TextAlign.Center) },
        text = { Text(pluralStringResource(R.plurals.sign_out_pending, waiting, waiting), textAlign = TextAlign.Center) },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = session::switchAccount) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = session::keepAccount) },
    )
}

/** The time at the top: along the edge of a round display, in a straight line on any other, where [TimeText] would be curved as well. */
@Composable
private fun Clock() {
    // The clock of a screenshot.
    val fixed = FixedTime.time
    val source = if (fixed == null) TimeTextDefaults.rememberTimeSource(TimeTextDefaults.timeFormat()) else object : TimeSource {
        @Composable override fun currentTime() = fixed.toString()
    }
    if (LocalConfiguration.current.isScreenRound) TimeText(timeSource = source) else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val colors = MaterialTheme.colorScheme
        Text(
            source.currentTime(),
            // Dark behind it, as it comes back over a scrolled list. Not for TalkBack, like [TimeText].
            Modifier.clearAndSetSemantics {}.padding(top = 2.dp).background(colors.background.copy(alpha = 0.85f), CircleShape).padding(horizontal = 8.dp, vertical = 1.dp),
            color = colors.onBackground, style = MaterialTheme.typography.labelMedium, maxLines = 1,
        )
    }
}

/** After a sign-in in the browser, where nobody was looking at the watch. */
@Composable
private fun SignedInDialog(session: Session) {
    val account by session.signedIn.collectAsState()
    val shown = remember(account != null) { account }
    ConfirmationDialog(
        visible = account != null,
        onDismissRequest = session::welcome,
        text = {
            Text(stringResource(R.string.signed_in), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
            (account ?: shown)?.let {
                Text(it.email, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Text(
                    shownAddress(it.server), textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) { Icon(iconPainter(R.drawable.ic_check), contentDescription = null, Modifier.size(ConfirmationDialogDefaults.SmallIconSize)) }
}

@Composable
private fun SignInNav(session: Session) {
    val nav = rememberSwipeDismissableNavController()
    SwipeDismissableNavHost(nav, startDestination = "welcome") {
        composable("welcome") { WelcomeScreen(onPhone = { nav.navigate("phone") }, onWatch = { nav.navigate("watch") }) }
        composable("watch") { SignInScreen(session) }
        composable("phone") { PhoneScreen(PhoneTask.SignIn(session), onWatch = { nav.navigate("watch") }, onDone = {}) }
    }
}

@Composable
private fun SignedIn(session: Session, repo: Repository, open: MutableStateFlow<String?>) {
    val nav = rememberSwipeDismissableNavController()
    val current = repo.state.collectAsState()
    val state by current
    val wanted by open.collectAsState()
    val settings by session.settings.flow.collectAsState()
    // Whoever opens the app from a tile or a notification is after something else.
    val calledFor = remember { wanted != null }
    LaunchedEffect(wanted, state.loaded) {
        val asked = wanted ?: return@LaunchedEffect
        // Only then it is known whether the account is locked.
        if (!state.loaded) return@LaunchedEffect
        val route = if (state.halted && Routes.showsTask(asked)) Routes.HOME else asked
        nav.popBackStack(Routes.HOME, inclusive = false)
        if (route != Routes.HOME && (route != Routes.list(ListRef(ListKind.TODAY)) || !settings.startToday || state.halted || state.problem == Problem.SIGNED_OUT)) {
            nav.navigate(route)
        }
        open.value = null
    }
    LaunchedEffect(state.halted) {
        if (state.halted && nav.currentDestination?.route?.let(Routes::showsTask) == true) nav.popBackStack(Routes.HOME, inclusive = false)
    }
    Box(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalUndoRoom provides if (state.undo != null) 40.dp else 0.dp) { AppNav(nav, session, repo, current) }
        UndoBar(state.undo, Modifier.align(Alignment.BottomCenter)) { undo -> repo.launch { repo.undo(undo.opIds.last()) } }
    }
    // The first sync tells whether the account is locked; without the passphrase there is nothing to remind of.
    AllowScreen(repo, session.settings, ready = !calledFor && state.data.syncedAt != 0L && !state.halted && state.problem != Problem.SIGNED_OUT)
    val refused = state.refused
    val shown = remember(refused != null) { refused }
    AlertDialog(
        visible = refused != null,
        onDismissRequest = { repo.launch { repo.seenRefused() } },
        title = { Text(stringResource(R.string.refused), textAlign = TextAlign.Center) },
        text = { Text((refused ?: shown)?.title.orEmpty().ifEmpty { stringResource(R.string.focus) }, textAlign = TextAlign.Center) },
        edgeButton = { AlertDialogDefaults.EdgeButton(onClick = { repo.launch { repo.seenRefused() } }) },
    )
    AlertDialog(
        visible = state.notSaved,
        onDismissRequest = repo::seenNotSaved,
        title = { Text(stringResource(R.string.not_saved), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.not_saved_why), textAlign = TextAlign.Center) },
        edgeButton = { AlertDialogDefaults.EdgeButton(onClick = repo::seenNotSaved) },
    )
    AlertDialog(
        visible = state.unreadable,
        onDismissRequest = repo::seenUnreadable,
        title = { Text(stringResource(R.string.unreadable), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.unreadable_why), textAlign = TextAlign.Center) },
        edgeButton = { AlertDialogDefaults.EdgeButton(onClick = repo::seenUnreadable) },
    )
}

/**
 * [current] and not its value: an open page keeps the content it was opened with and only follows what it reads
 * itself.
 */
@Composable
private fun AppNav(nav: NavHostController, session: Session, repo: Repository, current: State<AppState>) {
    fun open(ref: ListRef) = nav.navigate(Routes.list(ref))
    fun openTask(id: String) = nav.navigate(Routes.task(id))
    val settings by session.settings.flow.collectAsState()
    fun menu() = nav.navigate(Routes.MENU) { launchSingleTop = true }
    fun habits() = nav.navigate(Routes.HABITS)
    @Composable fun Menu() {
        HomeScreen(
            repo, current.value, rememberTransformingLazyColumnState(),
            onAdd = { nav.navigate(Routes.add(ListRef(ListKind.INBOX))) },
            onList = ::open,
            onBrowse = { nav.navigate(Routes.browse(it)) },
            onSettings = { nav.navigate(Routes.SETTINGS) },
            onFocus = { nav.navigate(Routes.FOCUS) },
            onHabits = ::habits,
            onSignIn = { nav.navigate("signin") },
            onUnlock = { nav.navigate(Routes.UNLOCK) },
        )
    }
    SwipeDismissableNavHost(nav, startDestination = Routes.HOME) {
        composable(Routes.HOME) {
            val state = current.value
            if (settings.startToday && !state.halted && state.problem != Problem.SIGNED_OUT) {
                val ref = ListRef(ListKind.TODAY)
                ListScreen(repo, state, ref, rememberTransformingLazyColumnState(), ::openTask,
                    onAdd = { nav.navigate(Routes.add(ref)) }, onMenu = ::menu, onFocus = { nav.navigate(Routes.FOCUS) }, onHabits = ::habits,
                    habitsLast = settings.habitsLast)
            } else Menu()
        }
        composable(Routes.MENU) { Menu() }
        composable("browse/{what}") { entry ->
            BrowseScreen(repo, current.value, Browse.valueOf(entry.arguments?.getString("what") ?: Browse.PROJECTS.name), ::open)
        }
        composable("list/{kind}?id={id}") { entry ->
            val ref = entry.ref()
            ListScreen(repo, current.value, ref, rememberTransformingLazyColumnState(), ::openTask, onAdd = { nav.navigate(Routes.add(ref)) }, onHabits = ::habits,
                habitsLast = settings.habitsLast)
        }
        composable("task/{id}") { entry ->
            TaskScreen(
                repo, current.value, entry.arguments?.getString("id").orEmpty(), rememberTransformingLazyColumnState(),
                onTask = ::openTask,
                onFocus = { running -> nav.navigate(if (running) Routes.FOCUS else Routes.startFocus(entry.arguments?.getString("id").orEmpty())) },
                onComments = { nav.navigate(Routes.comments(it)) },
                onAddSubtask = { nav.navigate(Routes.add(ListRef(ListKind.INBOX), parent = it)) },
                onGone = { if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack() },
            )
        }
        composable(Routes.HABITS) {
            HabitsScreen(repo, current.value, rememberTransformingLazyColumnState()) { nav.navigate(Routes.habit(it)) }
        }
        composable("habit/{id}") { entry ->
            HabitScreen(repo, current.value, entry.arguments?.getString("id").orEmpty(), rememberTransformingLazyColumnState(), ::openTask) {
                if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack()
            }
        }
        composable("comments/{id}") { entry ->
            CommentsScreen(repo, current.value, entry.arguments?.getString("id").orEmpty(), rememberTransformingLazyColumnState()) {
                if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack()
            }
        }
        composable("add/{kind}?id={id}&parent={parent}&line={line}&dictate={dictate}") { entry ->
            val parent = entry.arguments?.getString("parent")?.takeIf { it.isNotEmpty() }
            val line = entry.arguments?.getString("line")?.takeIf { it.isNotEmpty() }
            AddScreen(repo, current.value, entry.ref(), parent, line, dictate = entry.arguments?.getString("dictate") == "1", onDone = { if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack() })
        }
        composable(Routes.FOCUS) { entry ->
            FocusScreen(
                repo, current.value, rememberTransformingLazyColumnState(),
                onStart = { nav.navigate(Routes.startFocus(it)) },
                onGone = { if (nav.currentBackStackEntry?.id == entry.id) nav.popBackStack() },
            )
        }
        composable("startfocus/{id}") { entry ->
            FocusStartScreen(repo, current.value, entry.arguments?.getString("id").orEmpty(), rememberTransformingLazyColumnState()) {
                if (nav.currentBackStackEntry?.id == entry.id) {
                    // Back from the timer leads to where the choice was made, and never to a second timer.
                    nav.popBackStack()
                    if (!nav.popBackStack(Routes.FOCUS, inclusive = false)) nav.navigate(Routes.FOCUS)
                }
            }
        }
        composable(Routes.SETTINGS) { SettingsScreen(session, repo, current.value, rememberTransformingLazyColumnState(), onLook = { nav.navigate(Routes.LOOK) }) }
        composable(Routes.LOOK) { LookScreen(session, rememberTransformingLazyColumnState()) }
        composable(Routes.UNLOCK) {
            UnlockScreen(repo, onPhone = { nav.navigate("unlockphone") }, onDone = { nav.popBackStack(Routes.HOME, inclusive = false) })
        }
        composable("unlockphone") {
            val task = remember { session.account?.let { PhoneTask.Unlock(session, repo, it) } }
            if (task != null) PhoneScreen(
                task, onWatch = { nav.popBackStack(Routes.UNLOCK, inclusive = false) }, onDone = { nav.popBackStack(Routes.HOME, inclusive = false) },
            )
        }
        // The server no longer accepts this watch (token removed there); what is stored stays until signed in again.
        composable("signin") {
            SignInAgainScreen(session, onOther = { nav.navigate("signinother") }) {
                WelcomeScreen(onPhone = { nav.navigate("signinphone") }, onWatch = { nav.navigate("signinwatch") })
            }
        }
        composable("signinother") {
            WelcomeScreen(onPhone = { nav.navigate("signinphone") }, onWatch = { nav.navigate("signinwatch") })
        }
        composable("signinwatch") { SignInScreen(session) }
        composable("signinphone") {
            PhoneScreen(PhoneTask.SignIn(session), onWatch = { nav.navigate("signinwatch") }, onDone = {})
        }
    }
}

private fun androidx.navigation.NavBackStackEntry.ref() = ListRef(
    ListKind.entries.firstOrNull { it.name == arguments?.getString("kind") } ?: ListKind.TODAY,
    arguments?.getString("id").orEmpty(),
)

/** Darkens the list behind "Undo", from top to bottom, so that the button stands out while the tasks stay readable. */
internal fun undoVeil(back: Color) = listOf(back.copy(alpha = 0f), back.copy(alpha = 0.6f), back.copy(alpha = 0.6f))

/** "Undo" for a few seconds after ticking off, above whatever screen is shown. */
@Composable
private fun UndoBar(undo: Undo?, modifier: Modifier, onUndo: (Undo) -> Unit) {
    // Keeps its text while it fades out.
    var last by remember { mutableStateOf(undo) }
    if (undo != null) last = undo
    val what = stringResource(if (last?.deleted == true) R.string.undo_delete else R.string.undo_task, last?.title.orEmpty())
    AnimatedVisibility(undo != null, modifier, enter = fadeIn() + slideInVertically { it / 2 }, exit = fadeOut() + slideOutVertically { it / 2 }) {
        Box(
            Modifier.fillMaxWidth().background(Brush.verticalGradient(undoVeil(MaterialTheme.colorScheme.background))).padding(top = 18.dp, bottom = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            CompactButton(
                onClick = { last?.let(onUndo) },
                shape = cardShape(),
                modifier = Modifier.semantics { contentDescription = what; liveRegion = LiveRegionMode.Polite },
                icon = { Icon(iconPainter(R.drawable.ic_undo), contentDescription = null, Modifier.size(16.dp)) },
            ) { Text(stringResource(R.string.undo), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}
