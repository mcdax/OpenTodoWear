package de.mcdax.opentodowear

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonColors
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.sqrt

/** The session at the moment [now], in server time. */
internal data class FocusNow(val view: FocusView?, val now: Long)

/** Follows the session, once a second while it runs and can be seen. */
@Composable
internal fun rememberFocus(repo: Repository, state: AppState): State<FocusNow> {
    fun look() = FocusNow(repo.focusView(), repo.serverNow())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState(remember { look() }, state.data.focusRun, state.data.prefs, state.data.tasks, state.locked) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = look()
                val run = value.view?.run ?: break
                if (!run.running) {
                    // A phase that is over leaves the start screen after a while.
                    val left = HOME_MS - (value.now - (run.ended?.at ?: break))
                    if (run.active || left <= 0) break
                    delay(left + 1)
                    continue
                }
                // Until the number on the display changes.
                val left = run.remaining(value.now)
                delay(if (left != null) left % 1000 + 1 else 1000 - run.elapsed(value.now) % 1000)
            }
        }
    }
}

/** Whether the start screen shows the session: while it lasts, and for a while after a phase has ended. */
internal fun FocusNow.onHome(): Boolean {
    val run = view?.run ?: return false
    return run.active || run.ended.let { it != null && it.kind != EndKind.COMPLETE && now - it.at < HOME_MS }
}

private const val HOME_MS = 60 * 60_000L

/** What the session is doing: "Focus 2/4", "Short break", "Focus over". */
@Composable
private fun headline(run: FocusRun, prefs: FocusPrefs): String = when {
    !run.active -> stringResource(if (run.ended?.kind == EndKind.BREAK) R.string.break_over else R.string.focus_over)
    run.phase == FocusPhase.WORK && run.mode == FocusMode.POMODORO -> "${stringResource(R.string.focus)} ${run.cycle}/${prefs.longBreakEvery}"
    else -> stringResource(phaseName(run))
}

private fun color(run: FocusRun): Color = if (run.phase == FocusPhase.BREAK || run.ended?.kind == EndKind.BREAK && !run.active) TodayColor else FocusColor

private val FocusColor = Color(0xFFFFB4A2)

/** The session in the menu. Only this entry follows the clock, not the list around it. */
internal fun PageScope.focusEntry(focus: State<FocusNow>, prefs: FocusPrefs, onClick: () -> Unit) = entry("focus") { modifier, transformation ->
    val (view, now) = focus.value
    val run = view?.run ?: return@entry
    Button(
        onClick = onClick, modifier = modifier, shape = cardShape(), colors = quietColors(), transformation = transformation,
        icon = {
            Icon(
                iconPainter(if (run.active && !run.running) R.drawable.ic_pause else R.drawable.ic_timer),
                contentDescription = if (run.active && !run.running) stringResource(R.string.focus_held) else null,
                Modifier.size(ButtonDefaults.IconSize), tint = color(run),
            )
        },
        secondaryLabel = view.task?.let { { Text(it.title, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
    ) {
        // "Short break" does not fit beside the time.
        val title = if (run.active && run.phase == FocusPhase.BREAK) stringResource(R.string.on_break) else headline(run, prefs)
        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (run.active) Text(focusTime(run.shown(now)), Modifier.padding(start = 6.dp), maxLines = 1)
    }
}

/** The timer: a ring and the time while a phase lasts, what to do next once it is over. */
@Composable
internal fun FocusScreen(repo: Repository, state: AppState, list: TransformingLazyColumnState, onStart: (String) -> Unit, onGone: () -> Unit) {
    val focus = rememberFocus(repo, state)
    val (view, now) = focus.value
    val run = view?.run
    val prefs = remember(state.data.prefs) { FocusPrefs(state.data.prefs.focus) }
    if (state.loaded && (run == null || run.ended?.kind == EndKind.COMPLETE && !run.active)) LaunchedEffect(Unit) { onGone() }
    if (view == null || run == null) return
    if (run.active) Running(repo, view, now, prefs) else Over(repo, view, now, prefs, list, onStart)
}

@Composable
private fun Running(repo: Repository, view: FocusView, now: Long, prefs: FocusPrefs) {
    val run = view.run
    val haptics = LocalHapticFeedback.current
    fun step(change: (FocusRun, Long, FocusPrefs) -> FocusRun) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        repo.launch { repo.focusOn(run.mark, change) }
    }
    val color = color(run)
    val quiet = IconButtonDefaults.filledTonalIconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface)
    ScreenScaffold {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val planned = run.plannedMs
            // Open at the top, where the time of day is. Without an end there is nothing to fill it with.
            if (planned != null && planned > 0) {
                CircularProgressIndicator(
                    progress = { run.shown(now).toFloat() / planned },
                    modifier = Modifier.fillMaxSize().padding(RING_EDGE),
                    startAngle = 300f, endAngle = 240f, strokeWidth = RING_WIDTH,
                    colors = ProgressIndicatorDefaults.colors(indicatorColor = color, trackColor = color.copy(alpha = 0.2f)),
                )
            }
            val work = run.phase == FocusPhase.WORK
            val spots = focusSpots(minOf(maxWidth, maxHeight).value / 2, two = !work)
            val above = maxHeight / 2 + (spots.sideY - spots.side / 2).dp - CLOCK - TEXT_GAP
            Box(
                Modifier.align(Alignment.TopCenter).padding(top = CLOCK).height(above).padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        if (run.running) headline(run, prefs) else stringResource(R.string.focus_held),
                        style = MaterialTheme.typography.titleSmall, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    val time = focusTime(run.shown(now))
                    Text(time, style = digits(above, long = time.length > 5), maxLines = 1)
                    Text(
                        view.task?.title.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                    )
                }
            }
            if (work) Small(R.drawable.ic_break, stringResource(R.string.take_break), Modifier.offset((-spots.sideX).dp, spots.sideY.dp).size(spots.side.dp), quiet) {
                step { r, at, p -> r.takeBreak(at, p) }
            }
            FilledIconButton(
                onClick = { step { r, at, _ -> if (r.running) r.pause(at) else r.resume(at) } },
                Modifier.offset(spots.mainX.dp, spots.mainY.dp).size(spots.main.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = color, contentColor = MaterialTheme.colorScheme.surfaceContainerLow),
            ) {
                Icon(
                    iconPainter(if (run.running) R.drawable.ic_pause else R.drawable.ic_play),
                    stringResource(if (run.running) R.string.focus_hold else R.string.focus_resume),
                )
            }
            Small(R.drawable.ic_stop, stringResource(if (work) R.string.focus_stop else R.string.break_stop), Modifier.offset(spots.sideX.dp, spots.sideY.dp).size(spots.side.dp), quiet) {
                step { r, at, _ -> r.stop(at) }
            }
        }
    }
}

/** The largest digits that leave the lines above and below them their full height within [room]. */
@Composable
private fun digits(room: Dp, long: Boolean): TextStyle {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val type = MaterialTheme.typography
    return remember(measurer, density, type, room, long) {
        // Measured, as the lines come out higher than the styles say. From an hour on the big digits are too wide.
        fun height(style: TextStyle) = measurer.measure("0", style).size.height
        val left = with(density) { room.roundToPx() } - height(type.titleSmall) - height(type.bodySmall)
        val largest = if (long) type.numeralSmall else type.numeralMedium
        val sizes = generateSequence(largest.fontSize.value) { it - 2 }.takeWhile { it >= MIN_DIGITS }
            .map { largest.copy(fontSize = it.sp, lineHeight = it.sp) }
        sizes.firstOrNull { height(it) <= left } ?: sizes.last()
    }
}

private const val MIN_DIGITS = 24f
private val RING_EDGE = 2.dp
private val RING_WIDTH = 6.dp
/** Between the ring and every button. */
private val RING_GAP = 8.dp
private val CLOCK = 26.dp
/** Between the task and the buttons below it. */
private val TEXT_GAP = 4.dp

/** Where the buttons of the running timer sit, in dp from the middle of the screen: sizes and centres. */
internal class FocusSpots(val main: Float, val mainX: Float, val mainY: Float, val side: Float, val sideX: Float, val sideY: Float)

/** The buttons follow the ring, as a straight row of three would run into it on a small watch. A break has only [two]. */
internal fun focusSpots(radius: Float, two: Boolean): FocusSpots {
    val room = radius - RING_EDGE.value - RING_WIDTH.value - RING_GAP.value
    val main = if (radius < 104) 48f else 52f
    val side = if (radius < 104) 44f else 48f
    // Higher on a small watch: the three would touch each other otherwise.
    val sideY = radius * if (two) 0.42f else if (radius < 104) 0.33f else 0.36f
    fun reach(size: Float, y: Float) = sqrt((room - size / 2).let { it * it } - y * y)
    if (two) return FocusSpots(main, -main / 2 - 3, sideY, main, main / 2 + 3, sideY)
    return FocusSpots(main, 0f, room - main / 2, side, reach(side, sideY), sideY)
}

@Composable
private fun Small(@DrawableRes icon: Int, label: String, modifier: Modifier, colors: IconButtonColors, onClick: () -> Unit) =
    FilledTonalIconButton(onClick = onClick, modifier, colors = colors) { Icon(iconPainter(icon), label, Modifier.size(IconButtonDefaults.SmallIconSize)) }

@Composable
private fun Over(repo: Repository, view: FocusView, now: Long, prefs: FocusPrefs, list: TransformingLazyColumnState, onStart: (String) -> Unit) {
    val run = view.run
    val work = run.ended?.kind == EndKind.WORK
    val title = headline(run, prefs)
    val takeBreak = stringResource(R.string.take_break)
    val more = stringResource(R.string.more_minutes, MORE_MINUTES)
    val complete = stringResource(R.string.complete)
    val start = stringResource(R.string.focus_start)
    val gone = stringResource(R.string.focus_task_gone)
    Page(list) {
        head { modifier ->
            Column(modifier.padding(start = topTextPadding(), end = topTextPadding(), bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = color(run), textAlign = TextAlign.Center)
                if (work) Text(focusTime(run.shown(now)), style = MaterialTheme.typography.numeralSmall)
                Text(
                    view.task?.title ?: gone, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (work) button(takeBreak, icon = R.drawable.ic_break, colors = { ButtonDefaults.buttonColors() }) {
            repo.launch { repo.focusOn(run.mark) { r, at, p -> r.takeBreak(at, p) } }
        }
        if (run.canExtend(now)) button(more, icon = R.drawable.ic_add) { repo.launch { repo.focusOn(run.mark) { r, at, _ -> r.extend(MORE_MINUTES, at) } } }
        val task = view.task ?: return@Page
        if (!work) button(start, icon = R.drawable.ic_play, colors = { ButtonDefaults.buttonColors() }) { repo.launch { repo.startFocus(task.id, run.mode) } }
        button(complete, icon = R.drawable.ic_check) { repo.launch { repo.complete(task.id) } }
        if (work) button(start, icon = R.drawable.ic_play) { onStart(task.id) }
    }
}

/** How long to work on a task: first the way the account is set to, then the others. */
@Composable
internal fun FocusStartScreen(repo: Repository, state: AppState, id: String, list: TransformingLazyColumnState, onStarted: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val prefs = remember(state.data.prefs) { FocusPrefs(state.data.prefs.focus) }
    val other = remember(state.data) { repo.focusView()?.run?.takeIf { it.active && it.taskId != repo.currentId(id) } }
    // The answer does not matter for the timer itself.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // The session started before the answer and could not be shown on the watch face yet.
        FocusAlarm.update(context, repo)
        onStarted()
    }
    val silent = remember { !FocusAlarm.canNotify(context) }
    val screen = rememberCoroutineScope()
    var starting by remember { mutableStateOf(false) }
    fun start(mode: FocusMode, minutes: Int? = null) {
        if (starting) return
        starting = true
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        repo.launch {
            try {
                repo.startFocus(id, mode, minutes)
                // Only now: the timer closes itself as long as there is no session.
                screen.launch {
                    if (silent && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ask.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else onStarted()
                }
            } finally {
                screen.launch { starting = false }
            }
        }
    }
    val title = stringResource(R.string.focus_start)
    val pomodoro = stringResource(R.string.pomodoro)
    val flowtime = stringResource(R.string.flowtime)
    val openEnd = stringResource(R.string.flowtime_what)
    val replaces = stringResource(R.string.focus_replaces)
    val off = stringResource(R.string.notifications_off)
    val allowExact = rememberAllowExactAlarms()
    val exact = stringResource(R.string.allow_exact_alarms)
    val exactWhy = stringResource(R.string.allow_exact_alarms_why)
    val minutes = (prefs.presets + prefs.workMinutes).associateWith { stringResource(R.string.minutes, it) }
    Page(list) {
        title(title)
        if (other != null) note(replaces)
        if (!silent && allowExact != null) button(exact, icon = R.drawable.ic_bell, value = exactWhy, onClick = allowExact)
        for (mode in listOf(prefs.mode) + (FocusMode.entries - prefs.mode)) when (mode) {
            FocusMode.POMODORO -> button(pomodoro, icon = R.drawable.ic_timer, iconColor = FocusColor, value = minutes[prefs.workMinutes]) { start(mode) }
            FocusMode.FLOWTIME -> button(flowtime, icon = R.drawable.ic_play, iconColor = FocusColor, value = openEnd) { start(mode) }
            FocusMode.COUNTDOWN -> prefs.presets.forEach { m ->
                button(minutes.getValue(m), key = "preset $m", icon = R.drawable.ic_timer) { start(mode, m) }
            }
        }
        if (silent) note(off)
    }
}
