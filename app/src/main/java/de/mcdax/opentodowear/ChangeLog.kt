package de.mcdax.opentodowear

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.time.LocalDate
import java.util.UUID
import kotlin.math.abs

/*
 * The server's change log ("sync"): every field of every entry with the time it was set, the latest one counts. Tasks
 * are read and changed with the simpler REST calls; what those do not offer (preferences, today's focus, the focus
 * timer, encrypted tasks) goes through here.
 */

/** One field set to a new value. [ts] is server time and decides which of two devices was later, [device] settles a tie. */
@Serializable
data class SyncOp(
    val id: String,
    val entity: String,
    val entityId: String,
    val field: String,
    val value: JsonElement,
    val ts: Long,
    val device: String,
)

/** When and where a field was set last. */
@Serializable
data class Stamp(val ts: Long, val device: String) : Comparable<Stamp> {
    override fun compareTo(other: Stamp) = compareValuesBy(this, other, { it.ts }, { it.device })
}

/** Id of the entries every account has exactly one of. */
internal const val ME = "me"
internal const val PREFS = "user_prefs"
internal const val REVIEW = "review"

/** What the watch remembers of the account's preferences. */
private val FOCUS_PREFS = setOf(
    "focus_mode", "focus_work_minutes", "focus_short_break_minutes", "focus_long_break_minutes", "focus_long_break_every",
    "focus_auto_start", "focus_sound", "focus_alert", "focus_presets", "focus_flow_ratio",
)

private val PREF_FIELDS = setOf("favourites", "day_start", "week_start", "focus_run", "away", "reminder_default_timed", "reminder_default_dated", "habits")

/** One more whenever further fields are followed: the log is then read from the start once, as they may have been set long ago. */
internal const val LOG_VERSION = 2

/** True for the fields [with] understands; all others need not be kept. */
internal fun followed(entity: String, id: String, field: String): Boolean = id == ME && when (entity) {
    PREFS -> field in FOCUS_PREFS || field in PREF_FIELDS
    REVIEW -> field == "focus" || field == "focus_date"
    else -> false
}

/** The state after [op], which only counts if nothing later is known. Fields the watch does not follow change nothing. */
internal fun Snapshot.with(op: SyncOp): Snapshot {
    if (op.entity == REMINDER) return copy(reminders = reminders.with(op, Reminder::id, { Reminder(it) }, Reminder::with, Reminder::deletedAt))
    if (op.entity == COMMENT) return copy(comments = comments.with(op, Comment::id, { Comment(it) }, Comment::with, Comment::deletedAt))
    if (!followed(op.entity, op.entityId, op.field)) return this
    val key = "${op.entity}.${op.field}"
    val stamp = Stamp(op.ts, op.device)
    if (stamps[key]?.let { it > stamp } == true) return this
    val text = (op.value as? JsonPrimitive)?.contentOrNull.orEmpty()
    val new = when {
        op.entity == REVIEW -> if (op.field == "focus") copy(focus = text) else copy(focusDate = text)
        op.field == "favourites" -> copy(prefs = prefs.copy(favourites = text))
        op.field == "day_start" -> copy(prefs = prefs.copy(dayStart = text))
        op.field == "week_start" -> copy(prefs = prefs.copy(weekStart = text))
        op.field == "focus_run" -> copy(focusRun = text)
        op.field == "away" -> copy(prefs = prefs.copy(away = text))
        op.field == "reminder_default_timed" -> copy(prefs = prefs.copy(reminderTimed = text))
        op.field == "reminder_default_dated" -> copy(prefs = prefs.copy(reminderDated = text))
        op.field == "habits" -> copy(prefs = prefs.copy(habits = text))
        else -> copy(prefs = prefs.copy(focus = prefs.focus + (op.field to text)))
    }
    return new.copy(stamps = stamps + (key to stamp))
}

/**
 * The entry [op] is about with its new value. These lists are read whole from the server, so only what this watch
 * changes comes in here. A new entry begins with the task it belongs to; one that is not known otherwise is gone.
 */
private fun <T> List<T>.with(op: SyncOp, id: (T) -> String, new: (String) -> T, set: (T, SyncOp) -> T, deleted: (T) -> Long?): List<T> {
    val list = if (op.field == "task_id" && none { id(it) == op.entityId }) this + new(op.entityId) else this
    return list.mapNotNull { if (id(it) != op.entityId) it else set(it, op).takeIf { changed -> deleted(changed) == null } }
}

private val SyncOp.string get() = (value as? JsonPrimitive)?.contentOrNull
private val SyncOp.long get() = (value as? JsonPrimitive)?.longOrNull

private fun Reminder.with(op: SyncOp): Reminder = when (op.field) {
    "task_id" -> copy(taskId = op.string.orEmpty())
    "kind" -> copy(kind = op.string.orEmpty())
    "offset_minutes" -> copy(offset = op.long?.toInt())
    "fire_at" -> copy(fireAt = op.long)
    "repeat_minutes" -> copy(repeat = op.long?.toInt())
    "dismissed_at" -> copy(dismissedAt = op.long)
    "created_at" -> copy(createdAt = op.long ?: 0)
    "deleted_at" -> copy(deletedAt = op.long)
    else -> this
}

private fun Comment.with(op: SyncOp): Comment = when (op.field) {
    "task_id" -> copy(taskId = op.string.orEmpty())
    "author_id" -> copy(authorId = op.string.orEmpty())
    "parent_id" -> copy(parentId = op.string)
    "body" -> copy(body = op.string.orEmpty())
    "created_at" -> copy(createdAt = op.long ?: 0)
    "edited_at" -> copy(editedAt = op.long)
    "deleted_at" -> copy(deletedAt = op.long)
    else -> this
}

/** Forgets everything read from the change log, to read it anew. */
internal fun Snapshot.withoutChangeLog(generation: String) =
    copy(cursor = 0, generation = generation, prefs = AccountPrefs(), focusDate = "", focus = "", focusRun = "", stamps = emptyMap())

/** At most this many tasks are in today's focus. */
internal const val FOCUS_MAX = 3

/** The open tasks chosen as focus of [today], in the order they were chosen. */
internal fun Snapshot.focusOf(today: LocalDate): List<Task> {
    if (focusDate != today.toString() || focus.isEmpty()) return emptyList()
    val byId = tasks.associateBy { it.id }
    return focus.split(',').distinct().mapNotNull(byId::get).take(FOCUS_MAX)
}

/** Several fields set at the same moment. */
internal class Stamper(val ts: Long, val device: String) {
    val ops = ArrayList<SyncOp>()

    fun set(entity: String, id: String, field: String, value: JsonElement) {
        ops += SyncOp(UUID.randomUUID().toString(), entity, id, field, value, ts, device)
    }

    fun set(entity: String, id: String, field: String, value: String) = set(entity, id, field, JsonPrimitive(value))
}

/**
 * The same change [delta] milliseconds later, after the clock of the watch turned out to be wrong: its stamps, and the
 * times inside that this clock gave. A time read from the server is right already.
 */
internal fun Op.Write.moved(delta: Long): Op.Write = copy(changes = changes.map { c ->
    fun fix(at: Long) = if (abs(at - c.ts) < abs(at - (c.ts + delta))) at + delta else at
    fun fix(value: JsonElement?) = (value as? JsonPrimitive)?.longOrNull?.let { JsonPrimitive(fix(it)) }
    fun JsonObject.fixed(vararg names: String) = JsonObject(this + names.mapNotNull { n -> fix(get(n))?.let { n to it } })
    val value = when {
        c.entity == TIME_ENTRY && c.field in ENTRY_TIMES -> fix(c.value) ?: c.value
        c.entity in setOf(REMINDER, COMMENT) && c.field in OWN_TIMES -> fix(c.value) ?: c.value
        c.field == "focus_run" -> runCatching { AppJson.parseToJsonElement((c.value as JsonPrimitive).content).jsonObject }.getOrNull()?.let { run ->
            val ended = (run["ended"] as? JsonObject)?.let { mapOf("ended" to it.fixed("at", "runStartedAt")) }.orEmpty()
            JsonPrimitive(JsonObject(run.fixed("startedAt", "resumedAt") + ended).toString())
        } ?: c.value
        else -> c.value
    }
    c.copy(ts = c.ts + delta, value = value)
})

/** Of a reminder or comment; when a reminder is due does not depend on the clock of the watch. */
private val OWN_TIMES = setOf("created_at", "edited_at", "dismissed_at", "deleted_at")
private val ENTRY_TIMES = setOf("started_at", "created_at", "ended_at", "planned_end_at")

/** The clock of the server as far as it matters: small differences are the time the answer took. */
internal fun serverOffset(serverTime: Long, now: Long): Long = (serverTime - now).takeIf { it > 2_000 || it < -2_000 } ?: 0

/** A stamp this far ahead of the server came from a wrong clock and must not be built on. */
internal const val MAX_AHEAD_MS = 5 * 60_000L
