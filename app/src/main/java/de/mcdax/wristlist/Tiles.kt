package de.mcdax.wristlist

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.DeviceParametersBuilders.DeviceParameters
import androidx.wear.protolayout.DimensionBuilders.ContainerDimension
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.weight
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.LayoutElement
import androidx.wear.protolayout.ModifiersBuilders.Background
import androidx.wear.protolayout.ModifiersBuilders.Clickable
import androidx.wear.protolayout.ModifiersBuilders.Corner
import androidx.wear.protolayout.ModifiersBuilders.Modifiers
import androidx.wear.protolayout.ModifiersBuilders.Semantics
import androidx.wear.protolayout.ResourceBuilders.AndroidImageResourceByResId
import androidx.wear.protolayout.ResourceBuilders.ImageResource
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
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
import androidx.wear.protolayout.modifiers.contentDescription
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
private const val IMAGES_VERSION = "1"
private const val ADD_ICON = "add"
private val images = mapOf(ADD_ICON to R.drawable.ic_add)

/** Screens lower than this get the low layouts. */
private const val SMALL_DP = 210
private const val BAR_DP = 6f

abstract class WristTile : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal abstract fun MaterialScope.main(progress: Progress): LayoutElement

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    override fun onTileRequest(requestParams: TileRequest): ListenableFuture<Tile> = CallbackToFutureAdapter.getFuture { completer ->
        scope.launch {
            try {
                completer.set(tile(requestParams.deviceConfiguration))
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

    private suspend fun tile(device: DeviceParameters): Tile {
        val progress = currentProgress(this)
        // The app's own accent, not the watch face's colours: it is the same list in the app and here.
        val colors = tileColors(wristColors(SettingsStore.get(this).flow.value.accent))
        val layout = materialScope(this, device, allowDynamicTheme = false, defaultColorScheme = colors) {
            if (progress == null) signedOut() else primaryLayout(
                titleSlot = { text(leftToday(progress).layoutString, maxLines = 1) },
                mainSlot = { main(progress) },
                bottomSlot = {
                    iconEdgeButton(
                        onClick = open(add = true),
                        modifier = LayoutModifier.contentDescription(getString(R.string.add_task)),
                        iconContent = { icon(ADD_ICON) },
                    )
                },
                onClick = open(ListKind.TODAY),
            )
        }
        return Tile.Builder().setResourcesVersion(IMAGES_VERSION).setFreshnessIntervalMillis(FRESH_MS).setTileTimeline(Timeline.fromLayoutElement(layout)).build()
    }

    private fun leftToday(progress: Progress): String =
        if (progress.leftToday == 0) getString(R.string.all_done) else resources.getQuantityString(R.plurals.left_today, progress.leftToday, progress.leftToday)

    private fun MaterialScope.signedOut() = primaryLayout(
        titleSlot = { text(getString(R.string.app_name).layoutString) },
        mainSlot = { text(getString(R.string.tile_signed_out).layoutString, typography = Typography.BODY_LARGE, maxLines = 4) },
        bottomSlot = { textEdgeButton(onClick = open()) { text(getString(R.string.sign_in).layoutString) } },
    )

    private fun open(list: ListKind? = null, add: Boolean = false): Clickable {
        val activity = ActionBuilders.AndroidActivity.Builder().setPackageName(packageName).setClassName(MainActivity::class.java.name)
        if (list != null) activity.addKeyToExtraMapping(MainActivity.EXTRA_LIST, ActionBuilders.stringExtra(list.name))
        if (add) activity.addKeyToExtraMapping(MainActivity.EXTRA_ADD, ActionBuilders.stringExtra("1"))
        val launch = ActionBuilders.LaunchAction.Builder().setAndroidActivity(activity.build()).build()
        return Clickable.Builder().setId(if (add) "add" else list?.name ?: "open").setOnClick(launch).build()
    }

    /** On the smallest watches the space between title and button is too low for numbers inside a ring. */
    internal val MaterialScope.small get() = deviceConfiguration.screenHeightDp < SMALL_DP

    internal fun MaterialScope.ring(value: Int, goal: Int, stroke: Float, description: String) = circularProgressIndicator(
        staticProgress = share(value, goal),
        modifier = LayoutModifier.contentDescription(description),
        strokeWidth = stroke,
        colors = ProgressIndicatorColors(colorScheme.primary, colorScheme.surfaceContainerHigh),
    )

    /** [value] with [below] under it. */
    internal fun MaterialScope.numbers(value: Int, below: String, large: Boolean): LayoutElement = LayoutElementBuilders.Column.Builder()
        .addContent(text(value.toString().layoutString, typography = if (large) Typography.NUMERAL_MEDIUM else Typography.NUMERAL_SMALL, color = colorScheme.onSurface))
        .addContent(text(below.layoutString, typography = if (large) Typography.BODY_MEDIUM else Typography.BODY_SMALL, color = colorScheme.onSurfaceVariant, maxLines = 1))
        .build()

    /** A ring that fills up, with the numbers inside. */
    internal fun MaterialScope.numbersInRing(value: Int, goal: Int, below: String, large: Boolean, description: String): LayoutElement =
        fill().addContent(ring(value, goal, if (large) 8f else 6f, description)).addContent(numbers(value, below, large)).build()

    /** The low form of [numbersInRing]: numbers, a bar that fills up, a label. */
    internal fun MaterialScope.bar(value: Int, goal: Int, label: String, description: String): LayoutElement {
        fun line(part: Float, color: LayoutColor) = LayoutElementBuilders.Box.Builder().setWidth(weight(part)).setHeight(dp(BAR_DP))
            .setModifiers(Modifiers.Builder().setBackground(Background.Builder().setColor(color.prop).setCorner(Corner.Builder().setRadius(dp(BAR_DP / 2)).build()).build()).build())
            .build()
        val done = share(value, goal)
        val bar = LayoutElementBuilders.Row.Builder().setWidth(expand())
        if (done > 0f) bar.addContent(line(done, colorScheme.primary))
        if (done > 0f && done < 1f) bar.addContent(space(2f))
        if (done < 1f) bar.addContent(line(1f - done, colorScheme.surfaceContainerHigh))
        return LayoutElementBuilders.Column.Builder()
            .setWidth(expand())
            .setModifiers(Modifiers.Builder().setSemantics(Semantics.Builder().setContentDescription(description).build()).build())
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

    private fun space(size: Float) = LayoutElementBuilders.Spacer.Builder().setWidth(dp(size)).setHeight(dp(size)).build()

    private fun share(value: Int, goal: Int) = if (goal <= 0) 1f else (value.toFloat() / goal).coerceIn(0f, 1f)
}

/** Done of everything planned for today. */
class DayTile : WristTile() {
    override fun MaterialScope.main(progress: Progress): LayoutElement {
        val done = progress.doneToday
        val total = progress.totalToday
        val description = getString(R.string.done_of_today, done, total)
        val of = getString(R.string.of, total)
        return if (small) sideBySide(4f, ring(done, total, 7f, description), numbers(done, of, large = false))
        else numbersInRing(done, total, of, large = true, description)
    }
}

/** Daily and weekly goal side by side, and what is left today. */
class GoalsTile : WristTile() {
    override fun MaterialScope.main(progress: Progress): LayoutElement {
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
