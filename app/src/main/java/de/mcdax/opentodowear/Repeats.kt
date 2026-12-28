package de.mcdax.opentodowear

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/*
 * The dates of a repeating task ("every 2 weeks on saturday"). The server moves tasks on; the watch only needs the
 * dates in between, to remind of one that comes while the last one is still open. The rules are those of OpenTodo
 * (internal/recurrence there), checked against its own test vectors.
 */

/** When a series comes round. */
internal sealed interface Rhythm {
    /** Every [n] days, weeks, months or years, counted from the date of the task. */
    data class Step(val n: Int, val unit: ChronoUnit) : Rhythm

    /** On [days] of every [n]th week. */
    data class Weekly(val days: Set<DayOfWeek>, val n: Int = 1) : Rhythm

    /** On certain days of every [n]th month, or only of [month]. */
    data class Monthly(val on: DayOfMonth, val n: Int = 1, val month: Month? = null) : Rhythm
}

internal sealed interface DayOfMonth {
    /** Numbers; the 31st is the last day of a shorter month. */
    data class Numbers(val days: Set<Int>) : DayOfMonth
    data object Last : DayOfMonth

    /** The [nth] Monday to Friday; [LAST]: counted from the end. */
    data class Workday(val nth: Int) : DayOfMonth
    data class Weekday(val nth: Int, val day: DayOfWeek) : DayOfMonth
}

private const val LAST = -1

/** Nothing repeats less often than this many months or weeks. */
private const val MAX_STEPS = 1_000

/** A repetition as OpenTodo writes it. [until]: no date after it, [times]: ends after so many. */
internal data class Repeats private constructor(
    private val rhythm: Rhythm,
    /** Counts from the day it was done; there is no next date before that. */
    val afterCompletion: Boolean = false,
    val until: LocalDate? = null,
    val times: Int? = null,
) {
    /** The first date after [day] in the series that [anchor] belongs to. The end of the series is up to the caller. */
    fun after(anchor: LocalDate, day: LocalDate): LocalDate? = when (rhythm) {
        is Rhythm.Step -> {
            // Always counted from the start: a series from the 31st is back on the 31st after February.
            var k = if (day < anchor) 0L else rhythm.unit.between(anchor, day) / rhythm.n
            while (anchor.plus(k * rhythm.n, rhythm.unit) <= day) k++
            anchor.plus(k * rhythm.n, rhythm.unit)
        }
        is Rhythm.Weekly -> {
            val first = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val week = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            generateSequence(week) { it.plusWeeks(1) }.take(MAX_STEPS)
                .filter { ChronoUnit.WEEKS.between(first, it) % rhythm.n == 0L }
                .flatMap { w -> rhythm.days.sorted().map { w.plusDays(it.ordinal.toLong()) } }
                .firstOrNull { it > day }
        }
        is Rhythm.Monthly -> {
            val first = YearMonth.from(anchor)
            generateSequence(YearMonth.from(day)) { it.plusMonths(1) }.take(MAX_STEPS)
                .filter { ChronoUnit.MONTHS.between(first, it) % rhythm.n == 0L && (rhythm.month == null || it.month == rhythm.month) }
                .flatMap { rhythm.on.dates(it) }
                .firstOrNull { it > day }
        }
    }

    /** The last date after [due] that is not after [target], or null if there is none. */
    fun latest(due: LocalDate, target: LocalDate): LocalDate? {
        if (afterCompletion) return null
        val end = if (until != null && until < target) until else target
        return generateSequence(after(due, due)) { after(due, it) }.takeWhile { it <= end }.lastOrNull()
    }

    companion object {
        /** Null if the rule is not one the watch understands. */
        fun parse(text: String): Repeats? {
            if (text.length > 200) return null
            val words = text.lowercase().replace(",", " , ").split(Regex("\\s+")).filter { it.isNotEmpty() }
            return Parser(words).rule()
        }
    }

    private class Parser(private val words: List<String>) {
        private var at = 0

        private fun peek() = words.getOrNull(at)
        private fun take(word: String) = (peek() == word).also { if (it) at++ }
        private fun <T : Any> take(read: (String) -> T?): T? = peek()?.let(read)?.also { at++ }

        fun rule(): Repeats? {
            if (!take("every")) return null
            val rhythm = rhythm() ?: return null
            val done = rhythm is Rhythm.Step && take("after")
            if (done && !take("completion")) return null
            var until: LocalDate? = null
            var times: Int? = null
            if (take("until")) until = take(::parseDate) ?: return null
            else if (take("for")) {
                times = take { number(it, 10_000) } ?: return null
                if (!take("times") && !(take("time"))) return null
            }
            return Repeats(rhythm, done, until, times).takeIf { at == words.size }
        }

        private fun rhythm(): Rhythm? {
            val n = take { number(it, 999) }
            val word = peek() ?: return null
            val unit = UNITS[if (n == null) word else word.removeSuffix("s")]
            if (unit != null) {
                at++
                val on = (unit == ChronoUnit.WEEKS || unit == ChronoUnit.MONTHS) && take("on")
                return when {
                    !on -> Rhythm.Step(n ?: 1, unit)
                    unit == ChronoUnit.WEEKS -> list(DAYS::get)?.let { Rhythm.Weekly(it, n ?: 1) }
                    else -> {
                        take("the")
                        // Plain numbers and a certain month are not part of this form.
                        (last() ?: nth())?.let { Rhythm.Monthly(it, n ?: 1) }
                    }
                }
            }
            if (n != null) return null
            if (take("weekday") || take("weekdays")) return Rhythm.Weekly(DayOfWeek.entries.filterTo(LinkedHashSet()) { it <= DayOfWeek.FRIDAY })
            if (word in DAYS) return list(DAYS::get)?.let { Rhythm.Weekly(it) }
            (last() ?: nth())?.let { on ->
                if (on !is DayOfMonth.Weekday || !take("of") && !take("in")) return Rhythm.Monthly(on)
                return take(MONTHS::get)?.let { Rhythm.Monthly(on, month = it) }
            }
            return list(::ordinal)?.let { Rhythm.Monthly(DayOfMonth.Numbers(it)) }
        }

        private fun last(): DayOfMonth? {
            if (peek() != "last" || words.getOrNull(at + 1) != "day") return null
            at += 2
            return DayOfMonth.Last
        }

        /** "2nd tuesday", "last weekday"; reads nothing if it is something else. */
        private fun nth(): DayOfMonth? {
            val nth = peek()?.let { NTH[it] } ?: return null
            val word = words.getOrNull(at + 1)
            val on = if (word == "weekday") DayOfMonth.Workday(nth) else word?.let(DAYS::get)?.let { DayOfMonth.Weekday(nth, it) }
            if (on != null) at += 2
            return on
        }

        /** Separated by commas, "and" or both. */
        private fun <T : Any> list(read: (String) -> T?): Set<T>? {
            val found = LinkedHashSet<T>()
            do {
                found += take(read) ?: return null
                val comma = take(",")
                val more = take("and") || comma
            } while (more)
            return found
        }

        private fun number(word: String, max: Int): Int? =
            word.takeIf { it.isNotEmpty() && it.length <= 5 && it.all { c -> c in '0'..'9' } && it[0] != '0' }?.toInt()?.takeIf { it <= max }

        /** "1st" to "31st" with the right ending. */
        private fun ordinal(word: String): Int? {
            val day = number(word.dropLast(2), 31) ?: return null
            val ending = when {
                day in 11..13 -> "th"
                day % 10 == 1 -> "st"
                day % 10 == 2 -> "nd"
                day % 10 == 3 -> "rd"
                else -> "th"
            }
            return day.takeIf { word.endsWith(ending) }
        }
    }
}

private fun DayOfMonth.dates(month: YearMonth): List<LocalDate> = when (this) {
    is DayOfMonth.Numbers -> days.map { month.atDay(minOf(it, month.lengthOfMonth())) }.distinct().sorted()
    DayOfMonth.Last -> listOf(month.atEndOfMonth())
    is DayOfMonth.Workday -> {
        val days = (1..month.lengthOfMonth()).map(month::atDay).filter { it.dayOfWeek <= DayOfWeek.FRIDAY }
        listOf(if (nth == LAST) days.last() else days[nth - 1])
    }
    is DayOfMonth.Weekday -> listOf(month.atDay(1).with(TemporalAdjusters.dayOfWeekInMonth(nth, day)))
}

private val UNITS = mapOf("day" to ChronoUnit.DAYS, "week" to ChronoUnit.WEEKS, "month" to ChronoUnit.MONTHS, "year" to ChronoUnit.YEARS)
private val NTH = mapOf(
    "1st" to 1, "first" to 1, "2nd" to 2, "second" to 2, "3rd" to 3, "third" to 3, "4th" to 4, "fourth" to 4, "last" to LAST,
)
private val DAYS = DayOfWeek.entries.flatMap { d -> d.name.lowercase().let { listOf(it to d, it.take(3) to d) } }.toMap()
private val MONTHS = Month.entries.flatMap { m -> m.name.lowercase().let { listOf(it to m, it.take(3) to m) } }.toMap() + ("sept" to Month.SEPTEMBER)
