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
    fun content(repo: Repository): Any = Triple(repo.progress(), repo.now().today, repo.state.value.undo)

    fun update(context: Context) {
        for (tile in listOf(TasksTile::class.java, DayTile::class.java, GoalsTile::class.java)) {
            runCatching { TileService.getUpdater(context).requestUpdate(tile) }.onFailure { log("Tile not updated", it) }
        }
        for (service in COMPLICATIONS) {
            runCatching {
                ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, service)).requestUpdateAll()
            }.onFailure { log("Complication not updated", it) }
        }
    }

    /** Opens the app at [list], or at its start. */
    fun open(context: Context, list: ListKind? = null): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (list != null) intent.putExtra(MainActivity.EXTRA_LIST, list.name)
        return PendingIntent.getActivity(context, list?.ordinal ?: -1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}

/** Progress for a tile or complication, or null while nobody is signed in. */
internal suspend fun currentProgress(context: Context): Progress? {
    val repo = Session.get(context).repository() ?: return null
    repo.load()
    return repo.progress()
}
