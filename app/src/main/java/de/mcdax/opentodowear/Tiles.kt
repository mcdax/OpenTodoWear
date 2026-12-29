package de.mcdax.opentodowear

import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.ColorProp
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DimensionBuilders.ContainerDimension
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.weight
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ModifiersBuilders.Clickable
import androidx.wear.protolayout.ModifiersBuilders.ElementMetadata
import androidx.wear.protolayout.ModifiersBuilders.Modifiers
import androidx.wear.protolayout.ModifiersBuilders.Padding
import androidx.wear.protolayout.ModifiersBuilders.SEMANTICS_ROLE_BUTTON
import androidx.wear.protolayout.ResourceBuilders.AndroidImageResourceByResId
import androidx.wear.protolayout.ResourceBuilders.ImageResource
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.expression.VersionBuilders.VersionInfo
import androidx.wear.protolayout.material3.ColorScheme
import androidx.wear.protolayout.material3.MaterialScope
import androidx.wear.protolayout.material3.ProgressIndicatorColors
import androidx.wear.protolayout.material3.Typography
import androidx.wear.protolayout.material3.circularProgressIndicator
import androidx.wear.protolayout.material3.icon
import androidx.wear.protolayout.material3.iconEdgeButton
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.LayoutModifier
import androidx.wear.protolayout.modifiers.background
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.modifiers.clip
import androidx.wear.protolayout.modifiers.contentDescription
import androidx.wear.protolayout.modifiers.padding
import androidx.wear.protolayout.modifiers.semanticsRole
import androidx.wear.protolayout.modifiers.toProtoLayoutModifiers
import androidx.wear.protolayout.types.LayoutColor
import androidx.wear.protolayout.types.argb
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** How long a tile may show old numbers if nothing asks for an update; the app asks after every change. */
private const val FRESH_MS = 30 * 60_000L

/** Raise it whenever [images] changes, otherwise the watch keeps the old ones. */
private const val IMAGES_VERSION = "5"
private const val ADD_ICON = "add"
private const val UNDO_ICON = "undo"
private const val CIRCLE = "circle"
private const val CHECK = "check"
private const val EDGE = "edge"
private val images = mapOf(
    ADD_ICON to R.drawable.ic_add, UNDO_ICON to R.drawable.ic_undo, CIRCLE to R.drawable.ic_circle, CHECK to R.drawable.ic_check,
    EDGE to R.drawable.tile_edge_button,
)

/** Screens lower than this get the low layouts. */
private const val SMALL_DP = 210
private const val BAR_DP = 6f

/** What a finger needs, and the ring to be seen in it. */
private const val CIRCLE_DP = 48f
private const val RING_DP = 22f

/** The button at the lower edge and the space below it. */
private const val EDGE_DP = 46f
private const val EDGE_MARGIN_DP = 3f

/**
 * How large a ring is on a screen of [screenDp]; [half] if it shares the row with something else. Tile renderers
 * before 1.403 (Wear OS 5 and older) cannot fit a ring to its space and would draw it smaller than its numbers.
 */
internal fun ringSize(renderer: VersionInfo, screenDp: Int, half: Boolean): ContainerDimension =
    if (renderer.major > 1 || renderer.major == 1 && renderer.minor >= 403) expand() else dp(screenDp * if (half) 0.4f else 0.5f)

internal fun share(value: Int, goal: Int) = if (goal <= 0) 1f else (value.toFloat() / goal).coerceIn(0f, 1f)

/** How much of a ring is filled. Below 1.403 a full one would be drawn empty, as only what is left after whole rounds counts. */
internal fun ringShare(value: Int, goal: Int) = share(value, goal).coerceAtMost(0.9999f)

/** Whether the renderer draws the button at the lower edge along the curve; before 1.303 (Wear OS 5 and older) it is a pill. */
internal fun drawsEdge(renderer: VersionInfo) = renderer.major > 1 || renderer.major == 1 && renderer.minor >= 303

/** How wide that button is, as in the library. */
internal fun edgeWidth(screenDp: Int) = screenDp * if (screenDp >= 225) 0.48f else 0.52f

/**
 * How many tasks the tile lists: no more than can each be hit with a finger, and one less where a large font would cut
 * off their titles after a word, which does not say what the circle ticks off.
 */
internal fun tileTasks(small: Boolean, fontScale: Float) = if (small && fontScale > 1.1f) TILE_TASKS - 1 else TILE_TASKS

/** Title first: when the row is too short, the time gives way and not the task. */
internal fun tileLine(title: String, late: String?, time: String?) = listOfNotNull(title, late, time).joinToString(" · ")

abstract class WristTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal abstract fun MaterialScope.main(data: Snapshot, progress: Progress, clock: Clock, settings: Settings): LayoutElement

    internal open fun title(data: Snapshot, progress: Progress, clock: Clock): String =
        if (progress.leftToday == 0) getString(R.string.all_done) else resources.getQuantityString(R.plurals.left_today, progress.leftToday, progress.leftToday)

    /** The button at the lower edge; null leaves its room to the tile. */
    internal open fun MaterialScope.edge(settings: Settings): LayoutElement? = iconButton(ADD_ICON, getString(R.string.add_task), open(ListKind.TODAY.takeIf { settings.tileAddToday }, add = true))

    /** Where the tile leads to. */
    internal open fun target(): Clickable = open(ListKind.TODAY)

    /** Something on the tile itself was tapped, not a link into the app. */
    internal open suspend fun tapped(repo: Repository, id: String) = Unit

    /** How long the tile stands as it is before it has to be drawn again. */
    internal open fun freshMs(): Long = FRESH_MS

    /** A task ticked off on this tile can still be taken back. */
    internal open val offersUndo = false

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    override fun onTileRequest(requestParams: TileRequest): ListenableFuture<Tile> = CallbackToFutureAdapter.getFuture { completer ->
        scope.launch {
            try {
                completer.set(tile(requestParams))
            } catch (e: Exception) {
                log("Tile failed", e)
                completer.setException(e)
            }
        }
        "tile"
    }

    // Named images instead of ProtoLayoutScope: older system versions show nothing for images from there.
    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> = CallbackToFutureAdapter.getFuture { completer ->
        val resources = Resources.Builder().setVersion(IMAGES_VERSION)
        for ((name, id) in images) {
            resources.addIdToImageMapping(name, ImageResource.Builder().setAndroidResourceByResId(AndroidImageResourceByResId.Builder().setResourceId(id).build()).build())
        }
        completer.set(resources.build())
        "images"
    }

    private suspend fun tile(request: TileRequest): Tile {
        val device: DeviceParameters = request.deviceConfiguration
        val repo = Session.get(this).repository()?.also { it.load() }
        val tap = request.currentState.lastClickableId
        if (repo != null && Taps.isNew(this, tap)) tapped(repo, tap)
        val progress = repo?.progress()
        val undo = repo?.state?.value?.undo?.takeIf { offersUndo }
        // The app's own accent, not the watch face's colours: it is the same list in the app and here.
        val settings = SettingsStore.get(this).flow.value
        val colors = tileColors(wristColors(settings.look))
        val layout = materialScope(this, device, allowDynamicTheme = false, defaultColorScheme = colors) {
            val data = repo?.state?.value?.data
            val clock = repo?.now()
            if (repo == null || progress == null || data == null || clock == null) closed(R.string.tile_signed_out, R.string.sign_in)
            else if (repo.state.value.locked) closed(R.string.tile_locked, R.string.unlock)
            else if (data.syncedAt == 0L) closed(R.string.loading, R.string.open_app)
            else {
                val bottom = if (undo == null) edge(settings)
                else iconButton(UNDO_ICON, getString(R.string.undo_task, undo.title), tap(TasksTile.undoId(undo.opIds.last())))
                primaryLayout(
                    titleSlot = { text(title(data, progress, clock).layoutString, maxLines = 1) },
                    mainSlot = { main(data, progress, clock, settings) },
                    bottomSlot = bottom?.let { { it } },
                    onClick = target(),
                )
            }
        }
        val fresh = if (undo != null) Session.get(this).undoMs() + 1_000 else freshMs()
        return Tile.Builder().setResourcesVersion(IMAGES_VERSION).setFreshnessIntervalMillis(fresh).setTileTimeline(Timeline.fromLayoutElement(layout)).build()
    }

    /** Nothing to show before the user has done something in the app. */
    private fun MaterialScope.closed(why: Int, what: Int) = primaryLayout(
        titleSlot = { text(getString(R.string.app_name).layoutString) },
        mainSlot = { text(getString(why).layoutString, typography = Typography.BODY_LARGE, color = colorScheme.onSurface, maxLines = 4) },
        bottomSlot = { textButton(getString(what), open()) },
    )

    private fun MaterialScope.iconButton(image: String, description: String, onClick: Clickable): LayoutElement {
        val modifier = LayoutModifier.contentDescription(description)
        return if (drawsEdge(deviceConfiguration.rendererSchemaVersion)) iconEdgeButton(onClick, modifier, iconContent = { icon(image) })
        else drawnEdge(onClick, modifier, icon(image, width = dp(24f), height = dp(24f), tintColor = colorScheme.onPrimary), LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
    }

    private fun MaterialScope.textButton(label: String, onClick: Clickable): LayoutElement {
        if (drawsEdge(deviceConfiguration.rendererSchemaVersion)) return textEdgeButton(onClick) { text(label.layoutString) }
        // At the top, where the shape is still wide.
        val text = LayoutElementBuilders.Box.Builder()
            .setModifiers(LayoutModifier.padding(padding(start = 8f, top = 12f, end = 8f)).toProtoLayoutModifiers())
            .addContent(text(label.layoutString, typography = Typography.LABEL_MEDIUM, color = colorScheme.onPrimary, scalable = false))
        return drawnEdge(onClick, LayoutModifier, text.build(), LayoutElementBuilders.VERTICAL_ALIGN_TOP)
    }

    /**
     * The library's edge button for renderers on which that is a pill. They cannot clip to its shape, so here it is an
     * image. Sizes and margins are the library's.
     */
    private fun MaterialScope.drawnEdge(onClick: Clickable, modifier: LayoutModifier, content: LayoutElement, align: Int): LayoutElement {
        val width = dp(edgeWidth(deviceConfiguration.screenWidthDp))
        val shape = LayoutElementBuilders.Image.Builder().setResourceId(EDGE).setWidth(width).setHeight(dp(EDGE_DP))
            .setContentScaleMode(LayoutElementBuilders.CONTENT_SCALE_MODE_FILL_BOUNDS)
            .setColorFilter(LayoutElementBuilders.ColorFilter.Builder().setTint(ColorProp.Builder(colorScheme.primary.staticArgb).build()).build())
        val button = LayoutElementBuilders.Box.Builder().setWidth(width).setHeight(dp(EDGE_DP)).setVerticalAlignment(align)
            .setModifiers((LayoutModifier.semanticsRole(SEMANTICS_ROLE_BUTTON) then modifier).clickable(onClick).toProtoLayoutModifiers())
            .addContent(shape.build()).addContent(content)
        // The tag is how primaryLayout knows an edge button, which it gives the room down to the edge.
        val room = Modifiers.Builder().setMetadata(ElementMetadata.Builder().setTagData("EB".toByteArray()).build())
            .setPadding(Padding.Builder().setBottom(dp(EDGE_MARGIN_DP)).build())
        return LayoutElementBuilders.Box.Builder().setWidth(dp(deviceConfiguration.screenWidthDp.toFloat())).setHeight(dp(EDGE_DP + EDGE_MARGIN_DP))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_BOTTOM)
            .setModifiers(room.build()).addContent(button.build()).build()
    }

    /** Comes back to this tile as [tapped]. */
    internal fun tap(what: String): Clickable =
        Clickable.Builder().setId(Taps.id(what)).setOnClick(ActionBuilders.LoadAction.Builder().build()).build()

    internal fun open(list: ListKind? = null, add: Boolean = false, task: String? = null, habit: String? = null): Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder().setPackageName(packageName).setClassName(MainActivity::class.java.name)
        if (list != null) activity.addKeyToExtraMapping(MainActivity.EXTRA_LIST, ActionBuilders.stringExtra(list.name))
        if (add) activity.addKeyToExtraMapping(MainActivity.EXTRA_ADD, ActionBuilders.stringExtra("1"))
        if (task != null) activity.addKeyToExtraMapping(MainActivity.EXTRA_TASK, ActionBuilders.stringExtra(task))
        if (habit != null) activity.addKeyToExtraMapping(MainActivity.EXTRA_HABIT, ActionBuilders.stringExtra(habit))
        val launch = ActionBuilders.LaunchAction.Builder().setAndroidActivity(activity.build()).build()
        return Clickable.Builder().setId(if (add) "add" else habit?.let { "habit $it" } ?: task ?: list?.name ?: "open").setOnClick(launch).build()
    }

    /** On the smallest watches the space between title and button is too low for numbers inside a ring. */
    internal val MaterialScope.small get() = deviceConfiguration.screenHeightDp < SMALL_DP

    internal fun MaterialScope.ring(value: Int, goal: Int, stroke: Float, description: String, half: Boolean) = circularProgressIndicator(
        staticProgress = ringShare(value, goal),
        modifier = LayoutModifier.contentDescription(description),
        strokeWidth = stroke,
        // What is left of the track shows as a dot between the ends of a full ring.
        colors = ProgressIndicatorColors(colorScheme.tertiary, if (share(value, goal) < 1f) colorScheme.surfaceContainerHigh else colorScheme.tertiary),
        size = ringSize(deviceConfiguration.rendererSchemaVersion, deviceConfiguration.screenHeightDp, half),
    )

    /** An entry of a list: what the circle in front does, and what the rest does. [end] stays readable behind a long [label]. */
    internal fun MaterialScope.line(
        circle: LayoutElement, tick: Clickable, tickLabel: String, label: String, lines: Int, onClick: Clickable, settings: Settings,
        background: LayoutColor = colorScheme.surfaceContainer, color: LayoutColor = colorScheme.onSurface, end: String? = null,
    ): LayoutElement {
        val front = LayoutElementBuilders.Box.Builder().setWidth(dp(CIRCLE_DP)).setHeight(expand())
            .setModifiers(LayoutModifier.contentDescription(tickLabel).clickable(tick).toProtoLayoutModifiers())
            .addContent(circle)
            .build()
        val title = LayoutElementBuilders.Box.Builder().setWidth(weight(1f)).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_START)
            .setModifiers(LayoutModifier.clickable(onClick).toProtoLayoutModifiers())
            .addContent(text(label.layoutString, typography = Typography.LABEL_MEDIUM, color = color, maxLines = lines, alignment = LayoutElementBuilders.TEXT_ALIGN_START))
            .build()
        val row = LayoutElementBuilders.Row.Builder().setWidth(expand()).setHeight(weight(1f))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(LayoutModifier.background(background).clip(settings.look.corners.dp.coerceAtMost(20).toFloat()).toProtoLayoutModifiers())
            .addContent(front).addContent(title)
        if (end != null) row.addContent(space(4f)).addContent(
            LayoutElementBuilders.Box.Builder().setHeight(expand())
                .setModifiers(LayoutModifier.clickable(onClick).toProtoLayoutModifiers())
                .addContent(text(end.layoutString, typography = Typography.LABEL_MEDIUM, color = color, maxLines = 1))
                .build(),
        )
        return row.addContent(space(if (end == null) 10f else 14f)).build()
    }

    /** [lines] below each other, sharing the height. */
    internal fun list(lines: List<LayoutElement>): LayoutElement {
        val column = LayoutElementBuilders.Column.Builder().setWidth(expand()).setHeight(expand())
        lines.forEachIndexed { i, line ->
            if (i > 0) column.addContent(space(3f))
            column.addContent(line)
        }
        return column.build()
    }

    /** [value] with [below] under it. */
    internal fun MaterialScope.numbers(value: Int, below: String, large: Boolean): LayoutElement = LayoutElementBuilders.Column.Builder()
        .addContent(text(value.toString().layoutString, typography = if (large) Typography.NUMERAL_MEDIUM else Typography.NUMERAL_SMALL, color = colorScheme.onSurface))
        .addContent(text(below.layoutString, typography = if (large) Typography.BODY_MEDIUM else Typography.BODY_SMALL, color = colorScheme.onSurfaceVariant, maxLines = 1))
        .build()

    /** A ring that fills up, with the numbers inside. */
    internal fun MaterialScope.numbersInRing(value: Int, goal: Int, below: String, large: Boolean, description: String): LayoutElement =
        fill().addContent(ring(value, goal, if (large) 8f else 6f, description, half = !large)).addContent(numbers(value, below, large)).build()

    /** The low form of [numbersInRing]: numbers, a bar that fills up, a label. */
    internal fun MaterialScope.bar(value: Int, goal: Int, label: String, description: String): LayoutElement {
        fun line(part: Float, color: LayoutColor) = LayoutElementBuilders.Box.Builder().setWidth(weight(part)).setHeight(dp(BAR_DP))
            .setModifiers(LayoutModifier.background(color).clip(BAR_DP / 2).toProtoLayoutModifiers())
            .build()
        val done = share(value, goal)
        val bar = LayoutElementBuilders.Row.Builder().setWidth(expand())
        if (done > 0f) bar.addContent(line(done, colorScheme.tertiary))
        if (done > 0f && done < 1f) bar.addContent(space(2f))
        if (done < 1f) bar.addContent(line(1f - done, colorScheme.surfaceContainerHigh))
        return LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setModifiers(LayoutModifier.contentDescription(description).toProtoLayoutModifiers())
            .addContent(text("$value/$goal".layoutString, typography = Typography.TITLE_LARGE, color = colorScheme.onSurface, maxLines = 1))
            .addContent(space(3f))
            .addContent(bar.build())
            .addContent(space(3f))
            .addContent(text(label.layoutString, typography = Typography.BODY_SMALL, color = colorScheme.onSurfaceVariant, maxLines = 1))
            .build()
    }

    /** Two halves next to each other. */
    internal fun sideBySide(gap: Float, left: LayoutElement, right: LayoutElement): LayoutElement = LayoutElementBuilders.Row.Builder()
        .setWidth(expand())
        .setHeight(expand())
        .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        .addContent(fill(weight(1f)).addContent(left).build())
        .addContent(space(gap))
        .addContent(fill(weight(1f)).addContent(right).build())
        .build()

    private fun fill(width: ContainerDimension = expand()) = LayoutElementBuilders.Box.Builder().setWidth(width).setHeight(expand())

    internal fun space(size: Float) = LayoutElementBuilders.Spacer.Builder().setWidth(dp(size)).setHeight(dp(size)).build()

}

/**
 * Taps that a tile handles itself. The system repeats the id of the last tap whenever it likes, also after a restart,
 * so every layout has ids of its own and each of them counts once: a repeating task must not be ticked off twice.
 */
internal object Taps {
    private const val USED = "used"

    fun id(what: String) = "$PREFIX${System.currentTimeMillis()}|$what"

    /** What was tapped, or null if [id] is a link into the app. */
    fun what(id: String): String? = id.takeIf { it.startsWith(PREFIX) }?.substringAfter('|')?.substringAfter('|')

    @Synchronized
    fun isNew(context: Context, id: String): Boolean {
        if (madeAt(id) == null) return false
        val prefs = context.getSharedPreferences("taps", Context.MODE_PRIVATE)
        val used = use(id, prefs.getStringSet(USED, null).orEmpty(), System.currentTimeMillis()) ?: return false
        return prefs.edit().putStringSet(USED, used).commit()
    }

    /** [used] with [id] in it and without what is too old to come again; null if the tap does not count. */
    fun use(id: String, used: Set<String>, now: Long): Set<String>? {
        fun current(id: String) = madeAt(id)?.let { now - it <= MAX_AGE_MS } == true
        return if (id in used || !current(id)) null else used.filterTo(HashSet(), ::current).apply { add(id) }
    }

    private fun madeAt(id: String): Long? = id.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)?.substringBefore('|')?.toLongOrNull()

    private const val PREFIX = "tap|"

    /** Older layouts are redrawn long before; whatever still comes from one is not a tap of now. */
    private const val MAX_AGE_MS = 24 * 60 * 60_000L
}

/** The first tasks of today; the circle in front of each ticks it off. */
class TasksTile : WristTile() {
    override val offersUndo = true

    override suspend fun tapped(repo: Repository, id: String) {
        val what = Taps.what(id) ?: return
        repo.saved {
            val undo = undoOf(what)
            if (undo != null) repo.undo(undo) else done(what)?.let { (task, date) -> repo.completeOn(task, date) }
        }
    }

    override fun MaterialScope.main(data: Snapshot, progress: Progress, clock: Clock, settings: Settings): LayoutElement {
        val tasks = progress.upNext.take(tileTasks(small, deviceConfiguration.fontScale))
        if (tasks.isEmpty()) return text(getString(R.string.empty_today).layoutString, typography = Typography.BODY_LARGE, maxLines = 3)
        return list(tasks.map { row(it, if (tasks.size == 1) 3 else 2, tileLabel(it, clock, settings), settings) })
    }

    private fun tileLabel(task: Task, clock: Clock, settings: Settings): String {
        if (!settings.tileTimes) return task.title
        // The time of a later day would look like one of today.
        val time = task.due?.moment(clock.zone)?.takeIf { it.date <= clock.today }?.time?.let(Texts(this)::time)
        val late = getString(R.string.tile_overdue).takeIf { task.late(clock) }
        return tileLine(task.title, late, time)
    }

    private fun MaterialScope.row(task: Task, lines: Int, label: String, settings: Settings): LayoutElement {
        val color = priorityColor(task.priority)?.toArgb()?.argb ?: colorScheme.onSurfaceVariant
        return line(
            icon(CIRCLE, width = dp(RING_DP), height = dp(RING_DP), tintColor = color), tap(doneId(task)), getString(R.string.complete_task, task.title),
            label, lines, open(task = task.id), settings,
        )
    }

    companion object {
        private const val UNDO = "undo:"

        /** Names the change: the button may still be there when "Undo" already means the next one. */
        internal fun undoId(opId: String) = UNDO + opId

        internal fun undoOf(id: String): String? = id.takeIf { it.startsWith(UNDO) }?.removePrefix(UNDO)

        /** Names the date as well: the tile may be older than a change made elsewhere. */
        internal fun doneId(task: Task) = "${task.due?.date.orEmpty()}|${task.id}"

        /** The task and date behind [doneId]. */
        internal fun done(id: String): Pair<String, String?>? =
            if ('|' in id) id.substringAfter('|') to id.substringBefore('|').ifEmpty { null } else null
    }
}

/** Habits of today; the circle in front of each writes it down or takes it back. */
class HabitsTile : WristTile() {
    override fun title(data: Snapshot, progress: Progress, clock: Clock): String {
        val day = data.habitDay(clock)
        return if (day.now.isEmpty()) getString(R.string.habits) else getString(R.string.habits) + " " + day.count
    }

    /** A third habit is worth more than a button: the title leads to all of them. */
    override fun MaterialScope.edge(settings: Settings): LayoutElement? = null

    override fun target() = open(habit = "")

    override suspend fun tapped(repo: Repository, id: String) {
        val tap = Taps.what(id)?.let(::tapOf) ?: return
        if (!current(tap, repo.state.value.data)) return
        held = tap.shown
        heldUntil = SystemClock.elapsedRealtime() + HOLD_MS
        repo.saved { repo.log(tap.habit, tap.day, tap.wish) }
    }

    private fun held() = if (SystemClock.elapsedRealtime() < heldUntil) held else emptyList()

    override fun freshMs() = if (held().isEmpty()) super.freshMs() else HOLD_MS + 1_000

    override fun MaterialScope.main(data: Snapshot, progress: Progress, clock: Clock, settings: Settings): LayoutElement {
        val habits = data.habitDay(clock).first(tileTasks(small, deviceConfiguration.fontScale) + 1, held())
        if (habits.isEmpty()) return text(getString(R.string.no_habits_today).layoutString, typography = Typography.BODY_LARGE, maxLines = 3)
        return list(habits.map { row(it, habits.map(Habit::id), data, if (habits.size == 1) 3 else 2, settings) })
    }

    private fun MaterialScope.row(habit: Habit, shown: List<String>, data: Snapshot, lines: Int, settings: Settings): LayoutElement {
        val texts = Texts(this@HabitsTile)
        val open = open(habit = habit.id)
        val wish = habit.tap()
        // A streak in words would push the title out of a narrow line.
        val roomy = !small && deviceConfiguration.fontScale <= 1.1f
        val end = texts.shortCount(habit) ?: habit.streak.takeIf { it > 0 && roomy }?.let { texts.streak(habit, it) }
        val color = data.habitColor(habit)?.toArgb()?.argb ?: colorScheme.onSurfaceVariant
        val circle = when {
            habit.isKept -> LayoutElementBuilders.Box.Builder().setWidth(dp(RING_DP)).setHeight(dp(RING_DP))
                .setModifiers(LayoutModifier.background(colorScheme.onTertiaryContainer).clip(RING_DP / 2).toProtoLayoutModifiers())
                .addContent(icon(CHECK, width = dp(16f), height = dp(16f), tintColor = colorScheme.tertiaryContainer))
                .build()
            // Every tap adds a step.
            habit.counted -> icon(ADD_ICON, width = dp(RING_DP), height = dp(RING_DP), tintColor = color)
            else -> icon(CIRCLE, width = dp(RING_DP), height = dp(RING_DP), tintColor = color)
        }
        val tick = if (wish == null) open else tap(tapId(HabitTap(habit.id, habit.day, wish, shown)))
        val tickLabel = listOf(getString(R.string.complete_task, habit.text.title), getString(if (habit.isKept) R.string.is_done else R.string.is_open)).joinToString(", ")
        return if (habit.isKept) line(circle, tick, tickLabel, habit.text.title, lines, open, settings, colorScheme.tertiaryContainer, colorScheme.onTertiaryContainer, end)
        else line(circle, tick, tickLabel, habit.text.title, lines, open, settings, end = end)
    }

    /** What a circle asks for: [wish] for [habit] on the [day] the tile showed, next to the others [shown]. */
    internal data class HabitTap(val habit: String, val day: String, val wish: Wish, val shown: List<String>)

    companion object {
        /** After a tap the lines keep their places for a while, or the next tap would hit another habit. */
        private const val HOLD_MS = 10_000L

        @Volatile private var held = emptyList<String>()
        @Volatile private var heldUntil = 0L

        internal fun tapId(tap: HabitTap) = (listOf("${tap.day}|${tap.wish.state}|${tap.wish.amount ?: ""}|${tap.habit}") + tap.shown).joinToString("\n")

        /** The tile may be older than a change made elsewhere, and must not undo it. */
        internal fun current(tap: HabitTap, data: Snapshot) = data.habit(tap.habit)?.on(tap.day)?.tap() == tap.wish

        internal fun tapOf(id: String): HabitTap? {
            val lines = id.split('\n')
            return lines[0].split('|', limit = 4).takeIf { it.size == 4 }
                ?.let { (day, state, amount, habit) -> HabitTap(habit, day, Wish(state, amount.toDoubleOrNull()), lines.drop(1)) }
        }
    }
}

/** Done of everything planned for today. */
class DayTile : WristTile() {
    override fun MaterialScope.main(data: Snapshot, progress: Progress, clock: Clock, settings: Settings): LayoutElement {
        val done = progress.doneToday
        val total = progress.totalToday
        val description = getString(R.string.done_of_today, done, total)
        val of = getString(R.string.of, total)
        return if (small) sideBySide(4f, ring(done, total, 7f, description, half = true), numbers(done, of, large = false))
        else numbersInRing(done, total, of, large = true, description)
    }
}

/** Daily and weekly goal side by side, and what is left today. */
class GoalsTile : WristTile() {
    override fun MaterialScope.main(data: Snapshot, progress: Progress, clock: Clock, settings: Settings): LayoutElement {
        val settings = SettingsStore.get(this@GoalsTile).flow.value
        val day = getString(R.string.daily_goal_of, progress.doneToday, settings.dailyGoal)
        val week = getString(R.string.weekly_goal_of, progress.doneWeek, settings.weeklyGoal)
        return if (small) sideBySide(
            14f,
            bar(progress.doneToday, settings.dailyGoal, getString(R.string.day), day),
            bar(progress.doneWeek, settings.weeklyGoal, getString(R.string.week), week),
        ) else sideBySide(
            6f,
            numbersInRing(progress.doneToday, settings.dailyGoal, getString(R.string.day_of, settings.dailyGoal), false, day),
            numbersInRing(progress.doneWeek, settings.weeklyGoal, getString(R.string.week_of, settings.weeklyGoal), false, week),
        )
    }
}

private fun tileColors(c: androidx.wear.compose.material3.ColorScheme): ColorScheme {
    fun Color.layout() = toArgb().argb
    return ColorScheme(
        primary = c.primary.layout(), primaryDim = c.primaryDim.layout(), primaryContainer = c.primaryContainer.layout(),
        onPrimary = c.onPrimary.layout(), onPrimaryContainer = c.onPrimaryContainer.layout(),
        secondary = c.secondary.layout(), secondaryDim = c.secondaryDim.layout(), secondaryContainer = c.secondaryContainer.layout(),
        onSecondary = c.onSecondary.layout(), onSecondaryContainer = c.onSecondaryContainer.layout(),
        tertiary = c.tertiary.layout(), tertiaryDim = c.tertiaryDim.layout(), tertiaryContainer = c.tertiaryContainer.layout(),
        onTertiary = c.onTertiary.layout(), onTertiaryContainer = c.onTertiaryContainer.layout(),
        surfaceContainerLow = c.surfaceContainerLow.layout(), surfaceContainer = c.surfaceContainer.layout(), surfaceContainerHigh = c.surfaceContainerHigh.layout(),
        onSurface = c.onSurface.layout(), onSurfaceVariant = c.onSurfaceVariant.layout(), outline = c.outline.layout(), outlineVariant = c.outlineVariant.layout(),
        background = c.background.layout(), onBackground = c.onBackground.layout(),
    )
}
