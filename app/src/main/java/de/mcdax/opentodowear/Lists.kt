package de.mcdax.opentodowear

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay

@Composable
internal fun rememberTexts(): Texts {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { Texts(context) }
}

/** The current moment, renewed every minute and with every change of the data. */
@Composable
internal fun rememberClock(repo: Repository, state: AppState): Clock {
    val minute by produceState(0) {
        while (true) {
            delay(60_000 - System.currentTimeMillis() % 60_000)
            value++
        }
    }
    return remember(state.data, minute) { repo.now() }
}

private fun icon(ref: ListRef) = when (ref.kind) {
    ListKind.TODAY -> R.drawable.ic_today
    ListKind.INBOX -> R.drawable.ic_inbox
    ListKind.UPCOMING -> R.drawable.ic_upcoming
    ListKind.IMPORTANT -> R.drawable.ic_flag
    ListKind.PROJECT -> R.drawable.ic_project
    ListKind.LABEL -> R.drawable.ic_label
    ListKind.VIEW -> R.drawable.ic_filter
}

private fun color(ref: ListRef, data: Snapshot): Color? = when (ref.kind) {
    ListKind.TODAY -> TodayColor
    ListKind.INBOX -> InboxColor
    ListKind.UPCOMING -> UpcomingColor
    ListKind.IMPORTANT -> priorityColor(1)
    ListKind.PROJECT -> data.projects.firstOrNull { it.id == ref.id }?.let { listColor(it.color) }
    ListKind.LABEL -> data.labels.firstOrNull { it.id == ref.id }?.let { listColor(it.color) }
    ListKind.VIEW -> data.views.firstOrNull { it.id == ref.id }?.let { listColor(it.color) }
}

/** Menu entry of a list with the number of its tasks. */
private fun PageScope.listEntry(ref: ListRef, data: Snapshot, clock: Clock, texts: Texts, section: String, open: (ListRef) -> Unit) {
    val count = rows(ref, data, clock).tasks.size
    button(
        texts.title(ref, data),
        key = "$section ${ref.kind} ${ref.id}",
        icon = icon(ref),
        iconColor = color(ref, data),
        trailing = count.takeIf { it > 0 }?.toString(),
    ) { open(ref) }
}

enum class Browse { PROJECTS, LABELS, FILTERS }

/** Start: add a task, the fixed lists, the favourites, and the way to everything else. */
@Composable
internal fun HomeScreen(
    repo: Repository,
    state: AppState,
    list: TransformingLazyColumnState,
    onAdd: () -> Unit,
    onList: (ListRef) -> Unit,
    onBrowse: (Browse) -> Unit,
    onSettings: () -> Unit,
    onFocus: () -> Unit,
    onSignIn: () -> Unit,
    onUnlock: () -> Unit,
    onMore: (() -> Unit)? = null,
) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val data = state.data
    val favourites = remember(data) { favourites(data) }
    val important = ListRef(ListKind.IMPORTANT)
    val add = stringResource(R.string.add_task)
    val favouritesTitle = stringResource(R.string.favourites)
    val more = stringResource(R.string.more)
    val projects = stringResource(R.string.projects)
    val labels = stringResource(R.string.labels)
    val filters = stringResource(R.string.filters)
    val settings = stringResource(R.string.settings)
    val status = statusText(state)
    val signIn = stringResource(R.string.sign_in_again)
    val signInWhy = stringResource(R.string.sign_in_again_why)
    val unlock = stringResource(R.string.unlock)
    val lockedWhy = stringResource(R.string.unlock_enter)
    val encryptionOff = stringResource(R.string.encryption_off)
    val encryptionOffWhy = stringResource(R.string.encryption_off_why)
    var goOn by remember { mutableStateOf(false) }
    val focus = rememberFocus(repo, state)
    val timer by remember { derivedStateOf { focus.value.onHome() } }
    val focusPrefs = remember(data.prefs) { FocusPrefs(data.prefs.focus) }
    val signedOut = state.problem == Problem.SIGNED_OUT
    val halted = state.halted
    // Comes above what was at the top, where the list would leave it out of sight. Not for someone further down.
    LaunchedEffect(signedOut, halted) { if ((signedOut || halted) && list.layoutInfo.visibleItems.any { it.index <= 1 }) list.animateScrollToItem(0) }
    Page(list) {
        if (signedOut) {
            button(signIn, icon = R.drawable.ic_logout, value = signInWhy, colors = { ButtonDefaults.buttonColors() }, onClick = onSignIn)
        } else if (state.encryptionOff) {
            button(encryptionOff, icon = R.drawable.ic_lock, value = encryptionOffWhy, colors = { ButtonDefaults.buttonColors() }) { goOn = true }
        } else if (state.locked) {
            button(unlock, icon = R.drawable.ic_lock, value = lockedWhy, colors = { ButtonDefaults.buttonColors() }, onClick = onUnlock)
        }
        // Narrow, so that it may sit high in the round display and leaves room for the lists.
        head { modifier ->
            Box(modifier, contentAlignment = Alignment.Center) {
                CompactButton(
                    onClick = onAdd,
                    icon = { Icon(painterResource(R.drawable.ic_add), contentDescription = null, Modifier.size(ButtonDefaults.ExtraSmallIconSize)) },
                ) { Text(add, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
        }
        if (timer) focusEntry(focus, focusPrefs, onFocus)
        // Locked, there is nothing to list.
        if (!state.locked) {
            listEntry(ListRef(ListKind.INBOX), data, clock, texts, "menu", onList)
            listEntry(ListRef(ListKind.TODAY), data, clock, texts, "menu", onList)
            if (rows(important, data, clock).isNotEmpty()) listEntry(important, data, clock, texts, "menu", onList)
        }
        // Below the lists used most: coming and going, it must not move them.
        if (status != null) note(status, "status")
        if (!state.locked && onMore != null) {
            button(more, key = "more", icon = R.drawable.ic_more, onClick = onMore)
        }
        if (!state.locked && onMore == null) {
            if (favourites.isNotEmpty()) {
                heading(favouritesTitle, "favourites")
                favourites.forEach { listEntry(it, data, clock, texts, "favourite", onList) }
            }
            heading(more, "more")
            button(texts.title(ListRef(ListKind.UPCOMING), data), key = "upcoming", icon = R.drawable.ic_upcoming, iconColor = UpcomingColor) {
                onList(ListRef(ListKind.UPCOMING))
            }
            if (data.projects.any { !it.archived }) button(projects, "projects", R.drawable.ic_project) { onBrowse(Browse.PROJECTS) }
            if (data.labels.isNotEmpty()) button(labels, "labels", R.drawable.ic_label) { onBrowse(Browse.LABELS) }
            if (data.views.any { it.kind != DASHBOARD }) button(filters, "filters", R.drawable.ic_filter) { onBrowse(Browse.FILTERS) }
        }
        button(settings, "settings", R.drawable.ic_tune, onClick = onSettings)
    }
    AlertDialog(
        visible = goOn,
        onDismissRequest = { goOn = false },
        title = { Text(stringResource(R.string.encryption_off_question), textAlign = TextAlign.Center) },
        text = { Text(stringResource(R.string.encryption_off_risk), textAlign = TextAlign.Center) },
        confirmButton = { AlertDialogDefaults.ConfirmButton(onClick = { goOn = false; repo.launch { repo.goOnUnencrypted() } }) },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = { goOn = false }) },
    )
}

@Composable
internal fun MoreListsScreen(repo: Repository, state: AppState, onList: (ListRef) -> Unit, onBrowse: (Browse) -> Unit) {
    val data = state.data
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val favourites = remember(data) { favourites(data) }
    val more = stringResource(R.string.more)
    val favouritesTitle = stringResource(R.string.favourites)
    val projects = stringResource(R.string.projects)
    val labels = stringResource(R.string.labels)
    val filters = stringResource(R.string.filters)
    val upcoming = ListRef(ListKind.UPCOMING)
    Page {
        title(more)
        if (!state.locked) {
            button(texts.title(upcoming, data), icon = R.drawable.ic_upcoming, iconColor = UpcomingColor) { onList(upcoming) }
            if (data.projects.any { !it.archived }) button(projects, icon = R.drawable.ic_project) { onBrowse(Browse.PROJECTS) }
            if (data.labels.isNotEmpty()) button(labels, icon = R.drawable.ic_label) { onBrowse(Browse.LABELS) }
            if (data.views.any { it.kind != DASHBOARD }) button(filters, icon = R.drawable.ic_filter) { onBrowse(Browse.FILTERS) }
            if (favourites.isNotEmpty()) {
                heading(favouritesTitle, "favourites")
                favourites.forEach { listEntry(it, data, clock, texts, "favourite", onList) }
            }
        }
    }
}

/** What the user should know about the connection, or null if everything is up to date. */
@Composable
private fun statusText(state: AppState): String? = when {
    state.problem == Problem.OFFLINE && state.pending > 0 ->
        androidx.compose.ui.res.pluralStringResource(R.plurals.offline_pending, state.pending, state.pending)
    state.problem == Problem.OFFLINE -> stringResource(R.string.offline)
    state.problem == Problem.SERVER -> stringResource(R.string.server_problem)
    state.syncing && state.data.syncedAt == 0L -> stringResource(R.string.loading)
    else -> null
}

@Composable
internal fun BrowseScreen(repo: Repository, state: AppState, what: Browse, onList: (ListRef) -> Unit) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val data = state.data
    val title = stringResource(
        when (what) {
            Browse.PROJECTS -> R.string.projects
            Browse.LABELS -> R.string.labels
            Browse.FILTERS -> R.string.filters
        }
    )
    Page {
        title(title)
        when (what) {
            Browse.PROJECTS -> projectTree(data.projects).map { ListRef(ListKind.PROJECT, it.first.id) }
            Browse.LABELS -> data.labels.sortedWith(compareBy({ it.position }, { it.name.lowercase() })).map { ListRef(ListKind.LABEL, it.id) }
            Browse.FILTERS -> data.views.filter { it.kind != DASHBOARD }.sortedBy { it.position }.map { ListRef(ListKind.VIEW, it.id) }
        }.forEach { listEntry(it, data, clock, texts, "browse", onList) }
    }
}

@Composable
internal fun ListScreen(
    repo: Repository,
    state: AppState,
    ref: ListRef,
    list: TransformingLazyColumnState,
    onTask: (String) -> Unit,
    onAdd: () -> Unit,
    onMenu: (() -> Unit)? = null,
    onFocus: () -> Unit = {},
) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val data = state.data
    val rows = remember(data, clock, ref) { rows(ref, data, clock) }
    val start = onMenu != null // the page the app starts with: what the menu says at its top is said here
    val focus = rememberFocus(repo, state)
    val timer by remember { derivedStateOf { focus.value.onHome() } }
    val focusPrefs = remember(data.prefs) { FocusPrefs(data.prefs.focus) }
    if (ref.kind == ListKind.VIEW) {
        DisposableEffect(ref.id) {
            repo.openView = ref.id
            repo.syncSoon()
            onDispose { if (repo.openView == ref.id) repo.openView = null }
        }
    }
    val problem = data.viewProblems[ref.id]?.takeIf { ref.kind == ListKind.VIEW }
    val unknown = ref.kind == ListKind.VIEW && ref.id !in data.viewTasks && problem == null || data.syncedAt == 0L && rows.isEmpty()
    val status = statusText(state).takeIf { !unknown } // else the empty list says it
    LaunchedEffect(state.restored) {
        val id = state.restored ?: return@LaunchedEffect
        val row = rows.indexOfFirst { it is Row.Item && it.task.id == id }
        val at = row + 1 + listOf(start, start && timer, start && status != null).count { it } // after the title and what else is above
        // Left out if it is on screen anyway. Coming back above the first visible task, it would go unnoticed.
        if (row >= 0 && list.layoutInfo.visibleItems.none { it.index == at }) list.animateScrollToItem(at)
        repo.seenRestored()
    }
    // "Add task" was there before the tasks: the list would keep it in place and put them above, out of sight.
    var filled by remember { mutableStateOf(!unknown) }
    LaunchedEffect(unknown) {
        if (!unknown && !filled) list.scrollToItem(0)
        filled = !unknown
    }
    val empty = when {
        state.locked -> stringResource(R.string.locked)
        problem != null -> if (problem.isEmpty()) stringResource(R.string.filter_unknown) else stringResource(R.string.filter_unknown_part, problem)
        unknown && state.problem != null -> stringResource(R.string.needs_connection)
        unknown -> stringResource(R.string.loading)
        ref.kind == ListKind.TODAY -> stringResource(R.string.empty_today)
        ref.kind == ListKind.INBOX -> stringResource(R.string.empty_inbox)
        else -> stringResource(R.string.empty_list)
    }
    val add = stringResource(R.string.add_task)
    val menu = stringResource(R.string.menu)
    val accent = MaterialTheme.colorScheme.primary
    Page(list) {
        title(texts.title(ref, data))
        if (onMenu != null) pair("shortcuts", Action(add, R.drawable.ic_add, onAdd), Action(menu, R.drawable.ic_menu, onMenu))
        if (start && timer) focusEntry(focus, focusPrefs, onFocus)
        if (start && status != null) note(status, "status")
        if (rows.isEmpty()) note(empty, "empty")
        rows.forEachIndexed { i, row ->
            when (row) {
                is Row.Header -> heading(texts.title(row.title, clock.today), "heading $i ${row.title}", first = i == 0)
                is Row.Item -> entry(row.task.id) { modifier, transformation ->
                    TaskRow(repo, row, ref, data, clock, texts, modifier.animateItem(), transformation) { onTask(row.task.id) }
                }
            }
        }
        if (onMenu == null) button(add, key = "add", icon = R.drawable.ic_add, iconColor = accent, onClick = onAdd)
    }
}

/** How far sub-tasks are indented per level; deeper levels stay readable on a small display. */
private const val INDENT_DP = 10
private const val MAX_INDENT = 2

/** How long the tick is shown before the task leaves the list. */
private const val TICK_MS = 350L

/** One task: circle to tick it off on the left, the rest opens it. */
@Composable
internal fun TaskRow(
    repo: Repository,
    row: Row.Item,
    ref: ListRef?,
    data: Snapshot,
    clock: Clock,
    texts: Texts,
    modifier: Modifier,
    transformation: SurfaceTransformation,
    onOpen: () -> Unit,
) {
    val task = row.task
    Card(
        onClick = onOpen,
        // Lower than the card's own minimum, so that more tasks fit on the display.
        modifier = modifier.heightIn(min = 52.dp).padding(start = (row.depth.coerceAtMost(MAX_INDENT) * INDENT_DP).dp),
        contentPadding = PaddingValues(0.dp),
        transformation = transformation,
    ) {
        Row(Modifier.height(IntrinsicSize.Min).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            var ticked by remember(task.id, task.due?.date) { mutableStateOf(false) }
            var saving by remember(task.id) { mutableStateOf(false) }
            CheckCircle(task, ticked, enabled = !ticked && !saving, Modifier.fillMaxHeight()) {
                saving = true
                // Not tied to this screen: leaving it right away must not lose the tick.
                repo.launch {
                    try {
                        repo.complete(task.id, linger = TICK_MS)
                        ticked = true
                    } finally {
                        saving = false
                    }
                }
            }
            // Still here: not saved, or taken back at once.
            if (ticked) LaunchedEffect(Unit) {
                delay(TICK_MS * 4)
                ticked = false
            }
            Column(Modifier.weight(1f).padding(top = 8.dp, bottom = 8.dp, end = 14.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    task.title,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    textDecoration = if (ticked) TextDecoration.LineThrough else null,
                )
                Details(row, ref, data, clock, texts)
            }
        }
    }
}

@Composable
internal fun CheckCircle(task: Task, ticked: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onTick: () -> Unit) {
    val haptics = LocalHapticFeedback.current
    val label = stringResource(R.string.complete_task, task.title)
    val done = stringResource(if (ticked) R.string.is_done else R.string.is_open)
    val state = listOfNotNull(done, rememberTexts().priority(task.priority).takeIf { task.priority < NO_PRIORITY }).joinToString(", ")
    val ring = priorityColor(task.priority)
    val fill by animateColorAsState(if (ticked) ring else ring.copy(alpha = if (task.priority < NO_PRIORITY) 0.18f else 0f), label = "tick")
    Box(
        modifier
            .width(48.dp)
            .clickable(remember { MutableInteractionSource() }, indication = null, enabled = enabled, role = Role.Checkbox) {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                onTick()
            }
            .semantics {
                contentDescription = label
                stateDescription = state
                toggleableState = ToggleableState(ticked)
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(22.dp).background(fill, CircleShape).border(2.dp, ring, CircleShape), contentAlignment = Alignment.Center) {
            if (ticked) Icon(painterResource(R.drawable.ic_check), contentDescription = null, Modifier.size(16.dp), tint = Color.Black)
        }
    }
}

/** Second line: date, repetition, deadline, and where the task belongs unless the list already says so. */
@Composable
private fun Details(row: Row.Item, ref: ListRef?, data: Snapshot, clock: Clock, texts: Texts) {
    val task = row.task
    val moment = task.due?.moment(clock.zone)
    val when_ = when {
        moment == null -> null
        // Under "Today" and a day's heading only the time is news.
        (ref?.kind == ListKind.TODAY && moment.date == clock.today) || ref?.kind == ListKind.UPCOMING -> moment.time?.let(texts::time)
        else -> texts.moment(moment, clock.today)
    }
    val color = moment?.let { dateColor(it, clock) } ?: MaterialTheme.colorScheme.onSurfaceVariant
    val deadline = parseDate(task.deadline)
    val project = task.projectId?.takeIf { ref?.kind != ListKind.PROJECT }?.let { id -> data.projects.firstOrNull { it.id == id } }
    val place = listOfNotNull(row.parent?.let { "↳ $it" }, project?.name).firstOrNull()
    val style = MaterialTheme.typography.bodySmall
    // Whatever fits goes on one line; the project moves to the next one if it does not.
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (when_ != null || task.recurrence != null) Detail {
            if (when_ != null) Text(when_, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (task.recurrence != null) {
                Icon(painterResource(R.drawable.ic_repeat), stringResource(R.string.repeats), Modifier.size(12.dp), tint = color)
            }
        }
        if (deadline != null) Detail {
            val late = if (deadline <= clock.today) LateColor else MaterialTheme.colorScheme.onSurfaceVariant
            Icon(painterResource(R.drawable.ic_deadline), stringResource(R.string.deadline), Modifier.size(12.dp), tint = late)
            Text(texts.day(deadline, clock.today), style = style, color = late, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (place != null) Detail {
            if (row.parent == null) project?.let { p -> listColor(p.color)?.let { Dot(it) } }
            Text(place, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun Detail(content: @Composable RowScope.() -> Unit) =
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), content = content)
