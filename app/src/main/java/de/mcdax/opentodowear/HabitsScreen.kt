package de.mcdax.opentodowear

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ProgressIndicatorDefaults
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text

/** Its own colour, else that of its project; null if neither has one. */
internal fun Snapshot.habitColor(habit: Habit): Color? {
    val project = tasks.firstOrNull { it.id == habit.id }?.projectId
    return listColor(habit.color) ?: projects.firstOrNull { it.id == project }?.let { listColor(it.color) }
}

/** The way to the habits, with how many of today's are done. */
internal fun PageScope.habitsEntry(label: String, day: HabitDay, onHabits: () -> Unit) = button(
    label, key = "habits", icon = R.drawable.ic_habit, iconColor = HabitsColor,
    trailing = day.count.takeIf { day.now.isNotEmpty() }, onClick = onHabits,
)

/** The habits of today. What is done keeps its place, so that it can be taken back and the streak be seen. */
@Composable
internal fun HabitsScreen(repo: Repository, state: AppState, list: TransformingLazyColumnState, onHabit: (String) -> Unit) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val data = state.data
    val day = remember(data, clock) { data.habitDay(clock) }
    val title = stringResource(R.string.habits)
    val empty = stringResource(R.string.no_habits_today)
    val notToday = stringResource(R.string.not_today)
    Page(list) {
        head { modifier -> Progress(title, day, modifier) }
        if (day.now.isEmpty()) note(empty, "empty")
        fun rows(habits: List<Habit>) = habits.forEach { habit ->
            entry(habit.id) { modifier, transformation ->
                HabitRow(repo, habit, data.habitColor(habit), texts, modifier.animateItem(), transformation) { onHabit(habit.id) }
            }
        }
        rows(day.now)
        if (day.later.isNotEmpty()) {
            heading(notToday, "not today")
            rows(day.later)
        }
    }
}

/** How a title of one line fits: with the ring [beside] it or else below, and how much smaller its letters have to be. */
internal class TitleFit(val beside: Boolean, val scale: Float)

/** All widths in pixels. The title is one word in many languages, and half a word says less than a smaller one. */
internal fun titleFit(title: Int, ring: Int, room: Int): TitleFit =
    TitleFit(beside = title + ring <= room, scale = if (title <= room) 1f else 0.97f * room / title)

/** The title, with a ring that closes as the habits of the day are done. */
@Composable
private fun Progress(title: String, day: HabitDay, modifier: Modifier) {
    val spoken = if (day.now.isEmpty()) title else title + ", " + stringResource(R.string.habits_done, day.kept, day.now.size)
    val style = MaterialTheme.typography.titleMedium
    val measurer = rememberTextMeasurer()
    val width = remember(measurer, title, style) { measurer.measure(title, style, maxLines = 1, softWrap = false).size.width }
    BoxWithConstraints(
        modifier.padding(start = topTextPadding(), end = topTextPadding(), bottom = 6.dp).clearAndSetSemantics {
            heading()
            contentDescription = spoken
        },
        contentAlignment = Alignment.Center,
    ) {
        val ring = if (day.now.isEmpty()) 0.dp else RING + RING_GAP
        val density = LocalDensity.current
        val fit = with(density) { titleFit(width, ring.roundToPx(), constraints.maxWidth) }
        // By way of pixels, since large fonts do not grow evenly.
        val size = if (fit.scale == 1f) style.fontSize else with(density) { (style.fontSize.toPx() * fit.scale).toSp() }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(RING_GAP, Alignment.CenterHorizontally),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            val drawn = @Composable { if (day.now.isNotEmpty()) Ring(day.kept.toFloat() / day.now.size, MaterialTheme.colorScheme.tertiary, Modifier.size(RING)) }
            Row(horizontalArrangement = Arrangement.spacedBy(RING_GAP), verticalAlignment = Alignment.CenterVertically) {
                if (fit.beside) drawn()
                Text(title, style = style, fontSize = size, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (day.now.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(RING_GAP), verticalAlignment = Alignment.CenterVertically) {
                if (!fit.beside) drawn()
                Text(day.count, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private val RING = 20.dp
private val RING_GAP = 6.dp

@Composable
private fun Ring(progress: Float, color: Color, modifier: Modifier) = CircularProgressIndicator(
    progress = { progress.coerceIn(0f, 1f) }, modifier = modifier, strokeWidth = 3.dp,
    colors = ProgressIndicatorDefaults.colors(indicatorColor = color, trackColor = MaterialTheme.colorScheme.surfaceContainerHigh),
)

/** One habit: the circle writes it down or takes it back, the rest opens it. */
@Composable
private fun HabitRow(
    repo: Repository, habit: Habit, color: Color?, texts: Texts, modifier: Modifier, transformation: SurfaceTransformation, onOpen: () -> Unit,
) {
    val kept = habit.isToday && habit.isKept
    val scheme = MaterialTheme.colorScheme
    val text = if (kept) scheme.onTertiaryContainer else scheme.onSurface
    val quiet = if (kept) scheme.onTertiaryContainer else scheme.onSurfaceVariant
    Card(
        onClick = onOpen,
        modifier = modifier.heightIn(min = 52.dp),
        contentPadding = PaddingValues(0.dp),
        colors = if (kept) CardDefaults.cardColors(containerColor = scheme.tertiaryContainer, contentColor = text) else CardDefaults.cardColors(),
        transformation = transformation,
    ) {
        Row(Modifier.height(IntrinsicSize.Min).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
            HabitCircle(repo, habit, kept, color ?: scheme.onSurfaceVariant, texts, Modifier.fillMaxHeight(), onOpen)
            Column(Modifier.weight(1f).padding(top = 8.dp, bottom = 8.dp, end = 14.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(habit.text.title, style = MaterialTheme.typography.labelMedium, color = text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val style = MaterialTheme.typography.bodySmall
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    listOfNotNull(texts.habitState(habit), texts.habitTime(habit), texts.habitCount(habit)).forEach {
                        Text(it, style = style, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (habit.streak > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(iconPainter(R.drawable.ic_habit), stringResource(R.string.streak), Modifier.size(12.dp), tint = if (kept) quiet else HabitsColor)
                        Text(texts.streak(habit, habit.streak), style = style, color = quiet, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun HabitCircle(
    repo: Repository, habit: Habit, kept: Boolean, color: Color, texts: Texts, modifier: Modifier, onOpen: () -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val scheme = MaterialTheme.colorScheme
    val ring = color.seenOn(scheme.surfaceContainer)
    val label = stringResource(R.string.complete_task, habit.text.title)
    val state = texts.habitCount(habit).takeIf { habit.counted } ?: stringResource(if (kept) R.string.is_done else R.string.is_open)
    val wish = habit.tap()
    Box(
        modifier
            .width(48.dp)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = if (wish == null || habit.counted) Role.Button else Role.Checkbox) {
                if (wish == null) return@clickable onOpen()
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                repo.launch { repo.log(habit.id, habit.day, wish) }
            }
            .semantics {
                contentDescription = label
                stateDescription = state
                if (wish != null && !habit.counted) toggleableState = ToggleableState(kept)
            },
        contentAlignment = Alignment.Center,
    ) {
        when {
            kept -> Box(Modifier.size(22.dp).background(scheme.onTertiaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                Icon(iconPainter(R.drawable.ic_check), contentDescription = null, Modifier.size(16.dp), tint = scheme.tertiaryContainer)
            }
            // Every tap adds a step.
            habit.counted -> {
                Ring((habit.amount / habit.goal).toFloat(), ring, Modifier.size(26.dp))
                Icon(iconPainter(R.drawable.ic_add), contentDescription = null, Modifier.size(14.dp), tint = ring)
            }
            else -> Box(Modifier.size(22.dp).border(2.dp, ring, CircleShape))
        }
    }
}

/** One habit: every way it can go today, and how long it has been kept. */
@Composable
internal fun HabitScreen(
    repo: Repository, state: AppState, id: String, list: TransformingLazyColumnState, onTask: (String) -> Unit, onGone: () -> Unit,
) {
    val texts = rememberTexts()
    val clock = rememberClock(repo, state)
    val haptics = LocalHapticFeedback.current
    val data = state.data
    val found = data.habit(repo.currentId(id))?.on(clock.today.toString())
    // Keeps its content while the screen slides away.
    var last by remember { mutableStateOf(found) }
    if (found != null) last = found
    if (state.loaded && found == null) LaunchedEffect(Unit) { onGone() }
    val habit = last ?: return

    val complete = stringResource(R.string.complete)
    val undo = stringResource(R.string.undo)
    val tiny = stringResource(R.string.tiny_version)
    val skip = stringResource(R.string.habit_skip)
    val slip = stringResource(R.string.log_slip)
    val clearSlip = stringResource(R.string.clear_slip)
    val less = stringResource(R.string.less)
    val more = stringResource(R.string.more_of)
    val streak = stringResource(R.string.streak)
    val best = stringResource(R.string.best_streak)
    val open = stringResource(R.string.open_as_task)

    fun log(wish: Wish) {
        haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        repo.launch { repo.log(habit.id, habit.day, wish) }
    }
    val done = stringResource(R.string.is_done)
    val now = listOfNotNull(
        // Of a habit to break only the slip is news.
        texts.habitState(habit) ?: done.takeIf { habit.isKept && !habit.avoid && !habit.counted },
        texts.habitCount(habit),
    ).joinToString(" · ")
    Page(list) {
        head { modifier ->
            Column(modifier.padding(start = topTextPadding(), end = topTextPadding(), bottom = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    habit.text.title, Modifier.semantics { heading() }, textAlign = TextAlign.Center,
                    style = if (largeText()) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                )
                listOf(habit.text.anchor, now).filter { it.isNotEmpty() }.forEach {
                    Text(
                        it, Modifier.padding(top = 2.dp), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        val clear = Wish(HabitState.CLEAR)
        when {
            habit.avoid ->
                if (habit.isKept) button(slip, key = "slip", icon = R.drawable.ic_clear) { log(Wish(HabitState.SLIPPED)) }
                else button(clearSlip, key = "slip", icon = R.drawable.ic_undo) { log(clear) }
            habit.counted -> pair(
                "amount",
                Action(less, R.drawable.ic_remove) { habit.stepped(-1)?.let(::log) },
                Action(more, R.drawable.ic_add) { habit.stepped(1)?.let(::log) },
            )
            habit.state.isNotEmpty() -> button(undo, key = "done", icon = R.drawable.ic_undo) { log(clear) }
            else -> {
                button(complete, key = "done", icon = R.drawable.ic_check, colors = { ButtonDefaults.buttonColors() }) { log(Wish(HabitState.DONE)) }
                if (habit.text.tiny.isNotBlank()) button(tiny, key = "tiny", icon = R.drawable.ic_check, value = habit.text.tiny) { log(Wish(HabitState.TINY)) }
                if (habit.canSkip) button(skip, key = "skip", icon = R.drawable.ic_next) { log(Wish(HabitState.SKIPPED)) }
            }
        }
        card(streak, texts.streak(habit, habit.streak) + "  ·  " + best + ": " + texts.streak(habit, habit.bestStreak), "streak")
        if (data.tasks.any { it.id == habit.id }) button(open, key = "task", icon = R.drawable.ic_notes) { onTask(habit.id) }
    }
}
