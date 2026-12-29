package de.mcdax.opentodowear

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester

/** What is shown outside the app: tiles and complications. */
internal object Surfaces {
    /** Everything they show; they are only redrawn when it changes. */
    fun content(repo: Repository): Any = listOf(repo.progress(), repo.now().today, repo.state.value.data.habitDay(repo.now()).now, repo.state.value.undo, repo.state.value.locked, repo.state.value.data.syncedAt != 0L)

    fun update(context: Context) {
        for (tile in listOf(TasksTile::class.java, DayTile::class.java, GoalsTile::class.java, HabitsTile::class.java)) {
            runCatching { TileService.getUpdater(context).requestUpdate(tile) }.onFailure { log("Tile not updated", it) }
        }
        for (service in COMPLICATIONS) {
            runCatching {
                ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, service)).requestUpdateAll()
            }.onFailure { log("Complication not updated", it) }
        }
    }

    // The system tells pending intents apart by this number, not by their extras. -1: the start, -2: the timer.
    private const val DICTATE_REQUEST = -3

    /** Opens the app at [list], or at its start. */
    fun open(context: Context, list: ListKind? = null, dictate: Boolean = false): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (list != null) intent.putExtra(MainActivity.EXTRA_LIST, list.name)
        if (dictate) {
            intent.putExtra(MainActivity.EXTRA_ADD, "1")
            intent.putExtra(MainActivity.EXTRA_DICTATE, true)
        }
        // Keep one identity for this shortcut; an existing watch face may still hold the pending intent.
        if (list == null && !dictate) intent.putExtra(MainActivity.EXTRA_HOME, true)
        return PendingIntent.getActivity(context, if (dictate) DICTATE_REQUEST else list?.ordinal ?: -1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
