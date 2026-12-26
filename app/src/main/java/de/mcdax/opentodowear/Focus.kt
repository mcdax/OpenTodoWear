@file:OptIn(ExperimentalSerializationApi::class)

package de.mcdax.opentodowear

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.Locale
import kotlin.math.roundToLong

/*
 * The focus timer. All devices of an account share one session, [FocusRun]: whoever starts, pauses or ends it writes
 * it down, and every device works out by itself what the clock has made of it since ([at]). All times are server
 * time. The rules are those of OpenTodo's web app.
 */

@Serializable
enum class FocusMode {
    @SerialName("pomodoro") POMODORO,
    @SerialName("flowtime") FLOWTIME,
    @SerialName("countdown") COUNTDOWN,
}

@Serializable
enum class FocusPhase {
    @SerialName("idle") IDLE,
    @SerialName("work") WORK,
    @SerialName("break") BREAK,
    @SerialName("done") DONE,
}

@Serializable
enum class BreakKind {
    @SerialName("short") SHORT,
    @SerialName("long") LONG,
}

@Serializable
enum class EndKind {
    @SerialName("work") WORK,
    @SerialName("break") BREAK,
    @SerialName("complete") COMPLETE,
}

/** How the last phase ended. */
@Serializable
data class FocusEnded(
    val kind: EndKind,
    val workedMs: Long,
    val at: Long,
    val runStartedAt: Long,
    /** The break that is due now. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val nextBreak: BreakKind? = null,
    /** The task that was completed. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val taskId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val elsewhere: Boolean? = null,
    /** The next phase started by itself. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val auto: Boolean? = null,
)

/** The session as it is stored in the account. No defaults: an entry that lacks one of these is from another version. */
@Serializable
data class FocusRun(
    val v: Int,
    /** New with every change, so that a device recognises what it wrote itself. */
    val rev: String,
    val taskId: String,
    val mode: FocusMode,
    val phase: FocusPhase,
    val startedAt: Long,
    /** Since when the clock runs; null = paused or over. */
    val resumedAt: Long?,
    /** What had passed before [resumedAt]. */
    val accumulatedMs: Long,
    /** Length of this phase, null = open end. */
    val plannedMs: Long?,
    /** The how many-th pomodoro before the long break this is. */
    val cycle: Int,
    val breakKind: BreakKind?,
    /** The running time entry of this phase. */
    val entryId: String?,
    val ended: FocusEnded?,
) {
    /** In a phase, running or paused. */
    val active get() = phase == FocusPhase.WORK || phase == FocusPhase.BREAK
    val running get() = active && resumedAt != null

    fun elapsed(now: Long): Long = if (!active) 0 else accumulatedMs + (resumedAt?.let { maxOf(0, now - it) } ?: 0)

    fun remaining(now: Long): Long? = if (!active) null else plannedMs?.let { maxOf(0, it - elapsed(now)) }

    /** When this phase is over if nobody touches it. */
    val plannedEnd: Long? get() = if (!active || resumedAt == null || plannedMs == null) null else resumedAt + plannedMs - accumulatedMs

    /**
     * What a button outside the app was made for. It is there longer than the phase it belongs to, and must not touch
     * the next one. Not [rev]: a phase that starts by itself writes nothing down, and one that is written down later
     * is still the same.
     */
    val mark: String get() = "$taskId/$phase/$startedAt/$resumedAt"

    /** The time to show: what is left, what has passed if there is no end, what was worked once it is over. */
    fun shown(now: Long): Long = when {
        phase == FocusPhase.DONE -> ended?.workedMs ?: 0
        else -> remaining(now) ?: elapsed(now)
    }

    /** More time can be added for a moment after a work phase has ended by itself. */
    fun canExtend(now: Long): Boolean {
        val end = ended ?: return false
        return mode != FocusMode.FLOWTIME && end.kind == EndKind.WORK && now - end.at < EXTEND_MS &&
            (phase == FocusPhase.DONE || phase == FocusPhase.BREAK && end.auto == true && startedAt == end.at)
    }

    val canBreak: Boolean get() = phase == FocusPhase.WORK || phase == FocusPhase.DONE && ended?.kind == EndKind.WORK

    companion object {
        const val VERSION = 1

        /** Null for an empty entry and for one this version does not understand; it is then left alone. */
        fun read(text: String): FocusRun? = if (text.isEmpty()) null else
            runCatching { RunJson.decodeFromString<FocusRun>(text) }.getOrNull()?.takeIf { it.v == VERSION && it.rev.isNotEmpty() }
    }
}

/** Unlike [AppJson]: null must be written, and an unknown phase must not turn into another one. */
private val RunJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

internal fun FocusRun.write(): String = RunJson.encodeToString(FocusRun.serializer(), this)

private const val MINUTE = 60_000L
private const val EXTEND_MS = 10 * MINUTE

/** The account's settings for the timer; what cannot be read counts as not set. */
internal class FocusPrefs(private val prefs: Map<String, String>) {
    private fun number(name: String, default: Int, range: IntRange) = prefs[name]?.toDoubleOrNull()?.toInt()?.takeIf { it in range } ?: default

    val mode = FocusMode.entries.firstOrNull { it.name.equals(prefs["focus_mode"], ignoreCase = true) } ?: FocusMode.POMODORO
    val workMinutes = number("focus_work_minutes", 25, 1..180)
    val shortBreakMinutes = number("focus_short_break_minutes", 5, 1..180)
    val longBreakMinutes = number("focus_long_break_minutes", 15, 1..180)
    val longBreakEvery = number("focus_long_break_every", 4, 1..12)
    val autoBreak = prefs["focus_auto_start"] in setOf("breaks", "both")
    val autoWork = prefs["focus_auto_start"] in setOf("work", "both")

    /** Lengths offered for a countdown, in minutes. */
    val presets = (prefs["focus_presets"]?.split(',').orEmpty().mapNotNull { it.trim().toIntOrNull() }.filter { it in 5..180 })
        .distinct().take(4).ifEmpty { listOf(10, 20, 40) }

    /** Minutes of work per minute of break after an open-ended session. */
    val flowRatio = number("focus_flow_ratio", 5, 1..6)
}

/** A new work phase; [minutes]: the length of a countdown. The count of pomodoros goes on from [before]. */
internal fun startFocus(before: FocusRun?, taskId: String, mode: FocusMode, minutes: Int?, now: Long, prefs: FocusPrefs) = FocusRun(
    v = FocusRun.VERSION, rev = "", taskId = taskId, mode = mode, phase = FocusPhase.WORK,
    startedAt = now, resumedAt = now, accumulatedMs = 0,
    plannedMs = when (mode) {
        FocusMode.POMODORO -> prefs.workMinutes * MINUTE
        FocusMode.COUNTDOWN -> (minutes ?: prefs.presets.first()) * MINUTE
        FocusMode.FLOWTIME -> null
    },
    cycle = before?.cycle ?: 1, breakKind = null, entryId = null, ended = null,
)

/** The same open-ended session goes on with another task. */
internal fun FocusRun.carryOn(taskId: String, now: Long) =
    copy(taskId = taskId, accumulatedMs = elapsed(now), resumedAt = resumedAt?.let { now }, entryId = null)

internal fun FocusRun.pause(now: Long) = if (running) copy(accumulatedMs = elapsed(now), resumedAt = null, entryId = null) else this

internal fun FocusRun.resume(now: Long) = if (active && resumedAt == null) copy(resumedAt = now) else this

private fun FocusRun.breakDue(prefs: FocusPrefs) =
    if (mode == FocusMode.POMODORO && cycle >= prefs.longBreakEvery) BreakKind.LONG else BreakKind.SHORT

private fun FocusRun.breakFrom(at: Long, kind: BreakKind, workedMs: Long, ended: FocusEnded?, prefs: FocusPrefs) = copy(
    phase = FocusPhase.BREAK, startedAt = at, resumedAt = at, accumulatedMs = 0, breakKind = kind, entryId = null, ended = ended,
    plannedMs = MINUTE * when {
        mode == FocusMode.FLOWTIME -> maxOf(1, (workedMs / MINUTE.toDouble() / prefs.flowRatio).roundToLong())
        kind == BreakKind.LONG -> prefs.longBreakMinutes.toLong()
        else -> prefs.shortBreakMinutes.toLong()
    },
)

private fun FocusRun.breakOver(at: Long) = copy(
    phase = FocusPhase.DONE, resumedAt = null, accumulatedMs = 0, breakKind = null, entryId = null,
    cycle = if (breakKind == BreakKind.LONG) 1 else cycle + 1,
    ended = FocusEnded(EndKind.BREAK, 0, at, startedAt),
)

/** The phase has reached its end; what follows by itself starts at that moment and not when somebody looks. */
private fun FocusRun.finish(prefs: FocusPrefs): FocusRun {
    val at = plannedEnd ?: return this
    if (phase == FocusPhase.WORK) {
        val worked = plannedMs ?: 0
        val due = breakDue(prefs).takeIf { mode == FocusMode.POMODORO }
        val end = FocusEnded(EndKind.WORK, worked, at, startedAt, nextBreak = due)
        return if (prefs.autoBreak && due != null) breakFrom(at, due, worked, end.copy(auto = true), prefs)
        else copy(phase = FocusPhase.DONE, resumedAt = null, accumulatedMs = worked, entryId = null, ended = end)
    }
    val over = breakOver(at)
    return if (prefs.autoWork && mode == FocusMode.POMODORO) startFocus(over, taskId, mode, null, at, prefs).copy(rev = rev, ended = over.ended) else over
}

/** What has become of the stored session until [now]. */
internal fun FocusRun.at(now: Long, prefs: FocusPrefs): FocusRun = phases(now, prefs).last()

/** The stored session and every phase that has followed by itself until [now]. */
private fun FocusRun.phases(now: Long, prefs: FocusPrefs): List<FocusRun> {
    val phases = mutableListOf(this)
    // They can follow each other for hours; far more than that is a clock gone wrong.
    while (phases.size <= MAX_PHASES && now >= (phases.last().plannedEnd ?: Long.MAX_VALUE)) phases += phases.last().finish(prefs)
    return phases
}

/** The work phases that started and ended by themselves until [now], which nobody has written down. */
internal fun FocusRun.missed(now: Long, prefs: FocusPrefs): List<FocusRun> =
    if (now - startedAt > MAX_MISSED_MS) emptyList() else phases(now, prefs).drop(1).dropLast(1).filter { it.phase == FocusPhase.WORK }

/** Enough for [MAX_MISSED_MS] of the shortest phases there are. */
private const val MAX_PHASES = 1_500

/** More than a day at it without a sync: rather a wrong clock than work. */
private const val MAX_MISSED_MS = 24 * 60 * MINUTE

/** Ends the phase before its time. */
internal fun FocusRun.stop(now: Long) = when (phase) {
    FocusPhase.WORK -> elapsed(now).let {
        copy(phase = FocusPhase.DONE, resumedAt = null, accumulatedMs = it, entryId = null, ended = FocusEnded(EndKind.WORK, it, now, startedAt))
    }
    FocusPhase.BREAK -> breakOver(now)
    else -> this
}

/** From work or after it into the break. */
internal fun FocusRun.takeBreak(now: Long, prefs: FocusPrefs): FocusRun = when {
    phase == FocusPhase.WORK -> elapsed(now).let { breakFrom(now, breakDue(prefs), it, FocusEnded(EndKind.WORK, it, now, startedAt), prefs) }
    phase == FocusPhase.DONE && canBreak -> breakFrom(now, ended?.nextBreak ?: breakDue(prefs), ended?.workedMs ?: 0, null, prefs)
    else -> this
}

/** The task is done or gone, and with it the session. */
internal fun FocusRun.complete(now: Long): FocusRun {
    val worked = if (phase == FocusPhase.WORK) elapsed(now) else 0
    return copy(
        phase = FocusPhase.DONE, resumedAt = null, accumulatedMs = worked, plannedMs = null, breakKind = null, entryId = null,
        ended = FocusEnded(EndKind.COMPLETE, worked, now, startedAt, taskId = taskId),
    )
}

/** [minutes] more for a work phase that has just ended. */
internal fun FocusRun.extend(minutes: Int, now: Long) = if (!canExtend(now)) this else copy(
    phase = FocusPhase.WORK, startedAt = now, resumedAt = now, accumulatedMs = 0, plannedMs = minutes * MINUTE, breakKind = null, entryId = null, ended = null,
)

/** "24:59", from an hour on "1:05:00". */
internal fun focusTime(ms: Long): String {
    val s = maxOf(0, ms) / 1000
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

/** The session of a [Snapshot] at a moment. */
data class FocusView(
    val run: FocusRun,
    /** Null if it is not among the open tasks. */
    val task: Task?,
    /** This watch did the last thing to it, so it is this watch that says when time is up. */
    val own: Boolean,
)

internal const val FOCUS_RUN = "focus_run"
internal const val TIME_ENTRY = "time_entry"

internal fun Snapshot.focusView(now: Long, device: String): FocusView? {
    val run = FocusRun.read(focusRun)?.at(now, FocusPrefs(prefs.focus)) ?: return null
    if (run.phase == FocusPhase.IDLE) return null
    return FocusView(run, tasks.firstOrNull { it.id == run.taskId }, stamps["$PREFS.$FOCUS_RUN"]?.device == device)
}
