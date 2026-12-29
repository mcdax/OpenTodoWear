package de.mcdax.opentodowear

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.NumberFormat
import java.time.ZoneId
import java.util.Locale

/** How a habit went on a day; "" while nothing is written down. */
object HabitState {
    const val DONE = "done"
    const val TINY = "tiny"
    const val SKIPPED = "skipped"
    const val SLIPPED = "slipped"
    /** Takes back what is written down. */
    const val CLEAR = "clear"
}

@Serializable
data class HabitText(val title: String = "", val tiny: String = "", val anchor: String = "", val unit: String = "")

/** An open habit as the server counts it. It is also a repeating task with the same [id]. */
@Serializable
data class Habit(
    val id: String = "",
    @SerialName("untrusted_text") val text: HabitText = HabitText(),
    /** "morning", "afternoon", "evening" or "" for any time. */
    @SerialName("day_part") val dayPart: String = "",
    /** The date that is to be done next. */
    @SerialName("current_date") val currentDate: String = "",
    val kept: Int = 0,
    @SerialName("kept_of") val keptOf: Int = 0,
    val streak: Int = 0,
    @SerialName("best_streak") val bestStreak: Int = 0,
    /** So many times per [period] ("week" or "month"), on whatever days; [kept] then counts this period. */
    val target: Int = 0,
    val period: String = "",
    val met: Boolean = false,
    /** So much on every day, in steps of [step]. */
    @SerialName("amount") val goal: Double = 0.0,
    val step: Double = 0.0,
    @SerialName("today_amount") val amount: Double = 0.0,
    val mode: String = "",

    // The watch adds the rest, from the task and from what was closed lately.
    @SerialName("watch_color") val color: String = "",
    @SerialName("watch_time") val time: String = "",
    /** The day that [state] and [amount] belong to. */
    @SerialName("watch_day") val day: String = "",
    @SerialName("watch_state") val state: String = "",
) {
    /** A habit to break: every day counts as kept unless a slip is written down. */
    val avoid get() = mode == "avoid"
    val counted get() = goal > 0
    val canSkip get() = !avoid && !counted && target == 0

    /** This habit on [today], also if the last sync was on another day. */
    fun on(today: String) = if (day == today) this else copy(day = today, state = "", amount = 0.0)

    val isKept get() = if (avoid) state != HabitState.SLIPPED else state == HabitState.DONE || state == HabitState.TINY

    /** Belongs to its [day]: done then or still to do. One that has reached its target rests until the next period. */
    val isToday: Boolean
        get() = when {
            !avoid && isKept -> true
            state == HabitState.SKIPPED || currentDate.isEmpty() || currentDate > day -> false
            else -> avoid || target == 0 || !met
        }

    /** What a tap on its circle does; null if there is more than one answer and its page has to ask. */
    fun tap(): Wish? = when {
        avoid -> null
        counted -> if (amount < goal) stepped(1) else null
        isKept -> Wish(HabitState.CLEAR)
        else -> Wish(HabitState.DONE)
    }

    /** One step more or, with [by] -1, less than now; null if there is nothing to take away. */
    fun stepped(by: Int): Wish? = (amount + by * unitStep).coerceAtLeast(0.0).takeIf { it != amount }?.let { Wish(amount = it) }

    private val unitStep get() = step.takeIf { it > 0 } ?: 1.0

    fun logged(op: Op.Log): Habit {
        if (op.date < day) return this
        val now = on(op.date)
        return when {
            op.amount != null -> now.copy(amount = op.amount, state = if (op.amount >= goal) HabitState.DONE else "")
            op.state != HabitState.CLEAR -> now.copy(state = op.state)
            else -> now.copy(state = "", currentDate = if (avoid || currentDate.isEmpty()) currentDate else minOf(currentDate, op.date))
        }
    }

    /** With the numbers of a newer [answer] of the server. */
    fun counted(answer: Habit) = copy(
        currentDate = answer.currentDate, kept = answer.kept, keptOf = answer.keptOf,
        streak = answer.streak, bestStreak = answer.bestStreak, met = answer.met,
    )
}

/** What is to be written down for a habit: a [HabitState], or the [amount] of the whole day. */
data class Wish(val state: String = "", val amount: Double? = null) {
    /** Whether [habit] already is what this asks for. */
    fun fulfilled(habit: Habit) = when {
        amount != null -> habit.amount == amount
        state == HabitState.CLEAR -> habit.state.isEmpty()
        else -> habit.state == state
    }
}

/** False if the account has switched habits off or has none; they are then tasks like any other. */
val Snapshot.habitsOn: Boolean get() = prefs.habits != "off" && habits.isNotEmpty()

fun Snapshot.habit(id: String): Habit? = if (habitsOn) habits.firstOrNull { it.id == id } else null

internal val Snapshot.habitIds: Set<String> get() = if (habitsOn) habits.mapTo(HashSet()) { it.id } else emptySet()

private val PARTS = listOf("morning", "afternoon", "evening")

internal val habitOrder = compareBy<Habit>({ h -> PARTS.indexOf(h.dayPart).takeIf { it >= 0 } ?: PARTS.size }, { it.time.ifEmpty { "99" } }, { it.text.title })

/** The habits as they are on one day. */
class HabitDay(all: List<Habit>, today: String) {
    private val sorted = all.map { it.on(today) }.sortedWith(habitOrder)
    /** Done or still to do. */
    val now = sorted.filter { it.isToday }
    /** Skipped, resting or not due. */
    val later = sorted.filterNot { it.isToday }
    val kept: Int = now.count { it.isKept }
    val allKept: Boolean get() = kept == now.size
    /** "1/3" */
    val count: String get() = "$kept/${now.size}"

    /**
     * The [n] to show where there is no room for more: those still to do before those done, but in the usual order.
     * The [held] ones stay instead, as long as they are all still there.
     */
    fun first(n: Int, held: List<String> = emptyList()): List<Habit> = now.filter { it.id in held }.takeIf { it.isNotEmpty() && it.size == held.size }
        ?: now.sortedBy { it.isKept }.take(n).toSet().let { shown -> now.filter { it in shown } }
}

internal fun Snapshot.habitDay(clock: Clock) = HabitDay(if (habitsOn) habits else emptyList(), clock.today.toString())

/**
 * Adds what the server's list of habits does not say: how today went, according to [done], and what only the task
 * knows. Its texts count too, as the server cannot read those of an encrypted account.
 */
internal fun List<Habit>.complete(tasks: List<Task>, done: List<Done>, dayStart: String, zone: ZoneId): List<Habit> {
    val byId = tasks.associateBy { it.id }
    val records = done.filter { it.series.isNotEmpty() }.groupBy { it.series }
    return map { habit ->
        val task = byId[habit.id]
        val known = if (task == null) habit else habit.copy(
            text = HabitText(task.title, task.habitTiny, task.habitAnchor, task.habitUnit),
            color = task.habitColor, time = task.due?.time.orEmpty(),
        )
        val today = parseDate(habit.day) ?: return@map known
        known.copy(state = habit.stateFrom(records[habit.id].orEmpty(), startOfDay(today, dayStart, zone)))
    }
}

private fun Habit.stateFrom(records: List<Done>, dayStart: Long): String {
    records.firstOrNull { it.day == day }?.let { return it.state }
    // An overdue date that was done today is written down under its own date and moves the habit past today. One from
    // before that was only added today leaves today open.
    if (avoid || currentDate.isEmpty() || currentDate <= day) return ""
    return records.filter { it.at >= dayStart }.maxByOrNull { it.at }?.state.orEmpty()
}

/** Under which date the server has written down what was done on [date], see [stateFrom]. */
internal fun List<Done>.recordOf(id: String, date: String, dayStart: String, zone: ZoneId): String {
    val own = filter { it.series == id }
    if (own.any { it.day == date }) return date
    val from = parseDate(date)?.let { startOfDay(it, dayStart, zone) } ?: return date
    return own.filter { it.at >= from && it.day.isNotEmpty() && it.day < date }.maxByOrNull { it.at }?.day ?: date
}

/** "7.5", but "8" instead of "8.0". */
internal fun amountText(amount: Double, locale: Locale): String =
    NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 }.format(amount)
