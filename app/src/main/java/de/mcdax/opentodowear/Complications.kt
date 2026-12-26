package de.mcdax.opentodowear

import android.graphics.drawable.Icon
import androidx.annotation.DrawableRes
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

internal val COMPLICATIONS = listOf(
    DayProgressComplication::class.java,
    DailyGoalComplication::class.java,
    WeeklyGoalComplication::class.java,
    NextTaskComplication::class.java,
    ShortcutComplication::class.java,
)

private fun text(text: String) = PlainComplicationText.Builder(text).build()

abstract class WristComplication : SuspendingComplicationDataSourceService() {
    /** For the preview while choosing a complication. */
    private val example = Progress(doneToday = 3, leftToday = 5, overdue = 0, doneWeek = 14, upNext = emptyList())

    internal abstract fun build(type: ComplicationType, progress: Progress): ComplicationData?

    override fun getPreviewData(type: ComplicationType) = build(type, example)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val type = request.complicationType
        val repo = Session.get(this).repository()?.also { it.load() } ?: return closed(type, R.string.sign_in)
        return when {
            repo.state.value.locked -> closed(type, R.string.unlock)
            repo.state.value.data.syncedAt == 0L -> closed(type, R.string.loading)
            else -> build(type, repo.progress())
        }
    }

    /** Signed out or locked: a dash that opens the app. */
    private fun closed(type: ComplicationType, why: Int): ComplicationData? {
        val what = text(getString(why))
        val open = Surfaces.open(this)
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(text("–"), what).setMonochromaticImage(icon(R.drawable.ic_check)).setTapAction(open).build()
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(what, what).setMonochromaticImage(icon(R.drawable.ic_check)).setTapAction(open).build()
            ComplicationType.RANGED_VALUE ->
                RangedValueComplicationData.Builder(0f, 0f, 1f, what).setText(text("–")).setMonochromaticImage(icon(R.drawable.ic_check)).setTapAction(open).build()
            else -> null
        }
    }

    protected fun icon(@DrawableRes id: Int) = MonochromaticImage.Builder(Icon.createWithResource(this, id)).build()

    /** [value] of [goal] as an arc or as "3/8". */
    internal fun ratio(type: ComplicationType, value: Int, goal: Int, @DrawableRes icon: Int, description: String): ComplicationData? {
        val tap = Surfaces.open(this, ListKind.TODAY)
        val what = text(description)
        return when (type) {
            ComplicationType.SHORT_TEXT ->
                ShortTextComplicationData.Builder(text(if (value > 99 || goal > 99) "$value" else "$value/$goal"), what)
                    .setMonochromaticImage(icon(icon)).setTapAction(tap).build()
            ComplicationType.RANGED_VALUE ->
                RangedValueComplicationData.Builder(value.coerceAtMost(goal).toFloat(), 0f, goal.coerceAtLeast(1).toFloat(), what)
                    .setText(text("$value")).setMonochromaticImage(icon(icon)).setTapAction(tap).build()
            else -> null
        }
    }
}

/** Done of everything planned for today. */
class DayProgressComplication : WristComplication() {
    override fun build(type: ComplicationType, progress: Progress) =
        ratio(type, progress.doneToday, progress.totalToday, R.drawable.ic_check, getString(R.string.done_of_today, progress.doneToday, progress.totalToday))
}

class DailyGoalComplication : WristComplication() {
    override fun build(type: ComplicationType, progress: Progress): ComplicationData? {
        val goal = SettingsStore.get(this).flow.value.dailyGoal
        return ratio(type, progress.doneToday, goal, R.drawable.ic_goal, getString(R.string.daily_goal_of, progress.doneToday, goal))
    }
}

class WeeklyGoalComplication : WristComplication() {
    override fun build(type: ComplicationType, progress: Progress): ComplicationData? {
        val goal = SettingsStore.get(this).flow.value.weeklyGoal
        return ratio(type, progress.doneWeek, goal, R.drawable.ic_upcoming, getString(R.string.weekly_goal_of, progress.doneWeek, goal))
    }
}

/** The next task of today and how many are left. */
class NextTaskComplication : WristComplication() {
    override fun build(type: ComplicationType, progress: Progress): ComplicationData? {
        val tap = Surfaces.open(this, ListKind.TODAY)
        val left = resources.getQuantityString(R.plurals.tasks_left, progress.leftToday, progress.leftToday)
        return when (type) {
            ComplicationType.LONG_TEXT -> {
                val task = progress.next?.title ?: if (progress.leftToday == 0) getString(R.string.empty_today) else getString(R.string.task_example_short)
                LongTextComplicationData.Builder(text(task), text("$task, $left")).setTitle(text(left)).setMonochromaticImage(icon(R.drawable.ic_today)).setTapAction(tap).build()
            }
            ComplicationType.SHORT_TEXT ->
                ShortTextComplicationData.Builder(text("${progress.leftToday}"), text(left)).setMonochromaticImage(icon(R.drawable.ic_today)).setTapAction(tap).build()
            else -> null
        }
    }
}

/** Only an icon that opens the app. */
class ShortcutComplication : SuspendingComplicationDataSourceService() {
    override fun getPreviewData(type: ComplicationType) = build(type)
    override suspend fun onComplicationRequest(request: ComplicationRequest) = build(request.complicationType)

    private fun build(type: ComplicationType): ComplicationData? {
        val image = MonochromaticImage.Builder(Icon.createWithResource(this, R.drawable.ic_check)).build()
        val name = text(getString(R.string.app_name))
        val tap = Surfaces.open(this, dictate = SettingsStore.get(this).flow.value.shortcutSpeech)
        return when (type) {
            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(image, name).setTapAction(tap).build()
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(text(getString(R.string.tasks_short)), name).setMonochromaticImage(image).setTapAction(tap).build()
            else -> null
        }
    }
}
