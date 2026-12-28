package de.mcdax.opentodowear

import java.text.Normalizer
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Month
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Reads a typed or spoken line like "Dentist tomorrow at 15:00 p1 @errand" without the server, for encrypted
 * accounts. It follows the rules and words of OpenTodo's internal/quickadd (AGPL-3.0), but knows only English and
 * German and only what people say to a watch. What it does not understand stays in the title, so nothing gets lost.
 */

/** Whether the watch knows the words of this language itself. */
internal fun readsHere(locale: Locale) = locale.language in setOf("en", "de")

/** [today]: the day the account is in, [now]: HH:MM, see [Repository]. */
internal fun readLine(line: String, today: String, now: String, data: Snapshot, locale: Locale): Parsed {
    val languages = if (locale.language == "de") listOf(GERMAN, ENGLISH) else listOf(ENGLISH)
    return QuickAdd(line, LocalDate.parse(today), LocalTime.parse(now), data, languages).read()
}

/** The words of a language, folded with [fold]. A phrase can have several words. */
internal class Words(
    val dayFirst: Boolean,
    val days: Map<String, Int>,
    val evening: List<String>,
    /** From Monday, separated by "|". */
    val weekdays: List<String>,
    /** From January, separated by "|". */
    val months: List<String>,
    /** Belongs to a date that follows. */
    val before: List<String>,
    val deadline: List<String>,
    val by: List<String>,
    val start: List<String>,
    val someday: List<String>,
    val next: List<String>,
    val thisOne: List<String>,
    val inWords: List<String>,
    val counts: Map<String, Int>,
    val minute: List<String>,
    val hour: List<String>,
    val day: List<String>,
    val week: List<String>,
    val month: List<String>,
    val year: List<String>,
    val at: List<String>,
    val oClock: List<String>,
    val times: Map<String, String>,
    val every: List<String>,
    val everyOther: List<String>,
    val everyOne: Map<String, String>,
    val workday: List<String>,
    val ordinals: Map<String, Int>,
    val the: List<String>,
    val ofWords: List<String>,
    val ofTheMonth: List<String>,
    val ofEveryMonth: List<String>,
    val and: List<String>,
    val afterCompletion: List<String>,
    val until: List<String>,
    val timesBefore: List<String>,
    val timesAfter: List<String>,
    val on: List<String>,
    val repeat: List<String>,
    val from: List<String>,
    val remind: List<String>,
)

private val ENGLISH = Words(
    dayFirst = false,
    days = mapOf("today" to 0, "tod" to 0, "tdy" to 0, "tonight" to 0, "tomorrow" to 1, "tmr" to 1, "tmrw" to 1, "day after tomorrow" to 2),
    evening = listOf("tonight", "this evening"),
    weekdays = listOf("monday|mon", "tuesday|tue|tues", "wednesday|wed", "thursday|thu|thur|thurs", "friday|fri", "saturday|sat", "sunday|sun"),
    months = listOf(
        "january|jan", "february|feb", "march|mar", "april|apr", "may", "june|jun", "july|jul", "august|aug",
        "september|sep|sept", "october|oct", "november|nov", "december|dec",
    ),
    before = listOf("on", "by", "due"),
    deadline = listOf("deadline"),
    by = listOf("by"),
    start = listOf("start", "starts"),
    someday = listOf("someday", "some day"),
    next = listOf("next"),
    thisOne = listOf("this"),
    inWords = listOf("in"),
    counts = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11, "twelve" to 12,
    ),
    minute = listOf("minute", "minutes", "min", "mins"),
    hour = listOf("hour", "hours", "hr", "hrs"),
    day = listOf("day", "days"),
    week = listOf("week", "weeks", "wk", "wks"),
    month = listOf("month", "months"),
    year = listOf("year", "years", "yr", "yrs"),
    at = listOf("at"),
    oClock = listOf("o'clock"),
    times = mapOf("noon" to "12:00", "midday" to "12:00", "midnight" to "00:00"),
    every = listOf("every", "each"),
    everyOther = listOf("every other"),
    everyOne = mapOf("daily" to "day", "weekly" to "week", "monthly" to "month", "yearly" to "year", "annually" to "year"),
    workday = listOf("weekday", "weekdays", "workday", "workdays"),
    ordinals = mapOf("first" to 1, "1st" to 1, "second" to 2, "2nd" to 2, "third" to 3, "3rd" to 3, "fourth" to 4, "4th" to 4, "last" to -1),
    the = listOf("the"),
    ofWords = listOf("of", "in"),
    ofTheMonth = listOf("of the month", "of every month", "of each month"),
    ofEveryMonth = listOf("of every month", "of each month"),
    and = listOf("and"),
    afterCompletion = listOf("after completion", "after done"),
    until = listOf("until", "till"),
    timesBefore = listOf("for"),
    timesAfter = listOf("times"),
    on = listOf("on"),
    repeat = listOf(
        "and repeat", "and repeating", "and repeats", "repeat", "repeating", "repeats", "recurring", "and then", "then", "and",
    ),
    from = listOf("starting", "starting on", "starting from", "beginning", "beginning on", "from", "as of"),
    remind = listOf("remind me"),
)

private val GERMAN = Words(
    dayFirst = true,
    days = mapOf("heute" to 0, "heute abend" to 0, "morgen" to 1, "ubermorgen" to 2),
    evening = listOf("heute abend"),
    weekdays = listOf("montag|mo.", "dienstag|di.", "mittwoch|mi.", "donnerstag|do.", "freitag|fr.", "samstag|sonnabend|sa.", "sonntag|so."),
    months = listOf(
        "januar|janner|jan", "februar|feb", "marz|mar|mrz", "april|apr", "mai", "juni|jun", "juli|jul", "august|aug",
        "september|sep|sept", "oktober|okt", "november|nov", "dezember|dez",
    ),
    before = listOf("am", "bis"),
    deadline = listOf("frist", "deadline"),
    by = listOf("bis"),
    start = listOf("start", "beginn", "beginnt"),
    someday = listOf("irgendwann"),
    next = listOf("nachsten", "nachste", "nachstes", "kommenden", "kommende"),
    thisOne = listOf("diesen", "diese", "dieses"),
    inWords = listOf("in"),
    counts = mapOf(
        "einem" to 1, "einer" to 1, "eine" to 1, "ein" to 1, "zwei" to 2, "drei" to 3, "vier" to 4, "funf" to 5,
        "sechs" to 6, "sieben" to 7, "acht" to 8, "neun" to 9, "zehn" to 10, "elf" to 11, "zwolf" to 12,
    ),
    minute = listOf("minute", "minuten", "min"),
    hour = listOf("stunde", "stunden", "std"),
    day = listOf("tag", "tage", "tagen"),
    week = listOf("woche", "wochen"),
    month = listOf("monat", "monate", "monaten"),
    year = listOf("jahr", "jahre", "jahren"),
    at = listOf("um"),
    oClock = listOf("uhr"),
    times = mapOf("mittag" to "12:00", "mittags" to "12:00", "mitternacht" to "00:00"),
    every = listOf("jeden", "jede", "jedes", "alle"),
    everyOther = listOf("jeden zweiten", "jede zweite", "jedes zweite"),
    everyOne = mapOf("taglich" to "day", "wochentlich" to "week", "monatlich" to "month", "jahrlich" to "year", "werktags" to "weekday"),
    workday = listOf("werktag", "werktage", "arbeitstag", "arbeitstage"),
    ordinals = mapOf(
        "ersten" to 1, "erste" to 1, "erster" to 1, "zweiten" to 2, "zweite" to 2, "dritten" to 3, "dritte" to 3,
        "vierten" to 4, "vierte" to 4, "letzten" to -1, "letzte" to -1,
    ),
    the = listOf("den"),
    ofWords = listOf("im"),
    ofTheMonth = listOf("im monat", "des monats", "jeden monats", "jedes monats"),
    ofEveryMonth = listOf("jeden monats", "jedes monats"),
    and = listOf("und"),
    afterCompletion = listOf("nach erledigung", "nach abschluss"),
    until = listOf("bis zum", "bis"),
    timesBefore = emptyList(),
    timesAfter = listOf("mal"),
    on = listOf("am", "jeweils am"),
    repeat = listOf(
        "und wiederholen", "und wiederhole", "wiederholen", "wiederhole", "wiederholt", "und dann", "dann", "und",
    ),
    from = listOf("ab", "ab dem", "beginnend", "beginnend am", "beginnend ab"),
    remind = listOf("erinnere mich", "erinner mich"),
)

private val MARKS = Regex("\\p{M}+")
private val SEPARATORS = Regex("[\\s_-]+")
private val PRIORITY = Regex("p([1-4])")
private val DURATION = Regex("\\+(?:(\\d{1,5})(?:m|min)?|(\\d{1,3}(?:[.,]\\d+)?)h(?:(\\d{1,2})m?)?)")
private val DAY = Regex("(\\d{1,2})(st|nd|rd|th|\\.)?")
private val ISO_DATE = Regex("(\\d{4})-(\\d{1,2})-(\\d{1,2})")
private val DATE = Regex("(\\d{1,2})([./-])(\\d{1,2})(?:([./-])(\\d{4}|\\d{2})?)?")
private val CLOCK = Regex("(\\d{1,2})(?:([:.])(\\d{2}))?(am|pm|a\\.m\\.?|p\\.m\\.?)?")
private const val WEEK_MINUTES = 7 * 24 * 60

/** Lower case, without accents and without a comma at the end. */
private fun fold(text: String) =
    MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFKD), "").lowercase(Locale.ROOT).trimEnd(',', ';')

private class Piece(val text: String, val quoted: Boolean) {
    val word = fold(text)
}

/** What was read and the index of the token after it. */
private data class Match<out T>(val value: T, val end: Int)

/** [bare]: a number that may just as well not be a time ("9"). */
private class ClockTime(val time: LocalTime, val bare: Boolean = false, val half: String? = null)

/** [minutes]: the length of a range, [date]: for "in 10 minutes". */
private class At(val time: LocalTime, val minutes: Int? = null, val date: LocalDate? = null)

/** A repetition: every [every] [unit]s, on [days] of the week, or on the [nth] of [days] or day of a month. */
private data class Rule(
    val every: Int = 1,
    val unit: String = "",
    val days: Set<DayOfWeek> = emptySet(),
    val nth: Int? = null,
    val month: Month? = null,
    val workdays: Boolean = false,
    val afterCompletion: Boolean = false,
    val until: LocalDate? = null,
    val times: Int? = null,
    /** "starting tomorrow". */
    val from: LocalDate? = null,
) {
    /** The first day of the rule that is not before [day]. */
    fun first(day: LocalDate): LocalDate = when {
        nth != null -> generateSequence(day) { it.plusDays(1) }.first { d ->
            if (workdays) d == nthWorkday(d, nth)
            else if (days.isEmpty()) d.dayOfMonth == minOf(nth, d.lengthOfMonth())
            else (month == null || d.month == month) && d == nthWeekday(d, nth, days.first())
        }
        workdays -> generateSequence(day) { it.plusDays(1) }.first { it.dayOfWeek < DayOfWeek.SATURDAY }
        days.isNotEmpty() -> generateSequence(day) { it.plusDays(1) }.first { it.dayOfWeek in days }
        else -> day
    }

    /** As the server writes it, for a task due on [due]. */
    fun text(due: LocalDate): String {
        val names = days.sorted().joinToString(", ") { it.name.lowercase(Locale.ROOT) }
        val main = when {
            nth != null -> "${if (nth < 0) "last" else ordinal(nth)} ${if (workdays) "weekday" else names}".trim() + (month?.let { " of ${it.name.lowercase(Locale.ROOT)}" } ?: "")
            workdays -> "weekday"
            days.isNotEmpty() && every == 1 -> names
            // On its own weekday, "every 2 weeks" says the same, and older clients know it.
            days.isNotEmpty() -> "$every weeks" + if (days == setOf(due.dayOfWeek)) "" else " on $names"
            every == 1 -> unit
            else -> "$every ${unit}s"
        }
        return "every $main" + (if (afterCompletion) " after completion" else "") +
            (until?.let { " until $it" } ?: "") + (times?.let { " for $it times" } ?: "")
    }
}

private fun ordinal(n: Int) = "$n" + when {
    n in 11..13 -> "th"
    n % 10 == 1 -> "st"
    n % 10 == 2 -> "nd"
    n % 10 == 3 -> "rd"
    else -> "th"
}

/** The [n]th [day] in the month of [date], -1 for the last. */
private fun nthWeekday(date: LocalDate, n: Int, day: DayOfWeek): LocalDate =
    date.with(if (n < 0) TemporalAdjusters.lastInMonth(day) else TemporalAdjusters.dayOfWeekInMonth(n, day))

/** The [n]th day from Monday to Friday in the month of [date], -1 for the last. */
private fun nthWorkday(date: LocalDate, n: Int): LocalDate? =
    (1..date.lengthOfMonth()).map(date::withDayOfMonth).filter { it.dayOfWeek < DayOfWeek.SATURDAY }
        .let { if (n < 0) it.last() else it.getOrNull(n - 1) }

internal class QuickAdd(
    line: String,
    private val today: LocalDate,
    private val now: LocalTime,
    private val data: Snapshot,
    private val languages: List<Words>,
) {
    private val tokens = tokens(line)
    private val dayStart = parseTime(data.prefs.dayStart) ?: LocalTime.MIDNIGHT
    private val title = ArrayList<Piece>()
    private val labels = ArrayList<ParsedLabel>()
    private var project: Project? = null
    private var priority: Int? = null
    private var estimate: Int? = null
    private var date: LocalDate? = null
    private var evening = false
    private var time: At? = null
    private var rule: Rule? = null
    private var deadline: LocalDate? = null
    private var start: LocalDate? = null
    private var startTime: LocalTime? = null
    private var reminder = false

    fun read(): Parsed {
        var i = 0
        while (i < tokens.size) {
            // The watch cannot set reminders. Their times must not be taken for that of the task.
            if (one(i) { it.remind } != null) {
                reminder = true
                while (i < tokens.size) title += tokens[i++]
                break
            }
            val next = if (tokens[i].quoted) null else attribute(i) ?: phrase(i)
            if (next == null) title += tokens[i]
            i = next ?: (i + 1)
        }
        val someday = someday()
        val due = due()
        return Parsed(
            title.joinToString(" ") { it.text },
            ParsedFields(
                due = due?.let { Due(it.toString(), time?.time?.truncatedTo(ChronoUnit.MINUTES)?.toString()) },
                priority = priority,
                projectId = project?.id,
                labels = labels.distinct(),
                recurrence = due?.let { rule?.text(it) },
                deadline = deadline?.toString(),
                start = if (someday) SOMEDAY else start?.toString(),
                startTime = startTime?.truncatedTo(ChronoUnit.MINUTES)?.toString(),
                evening = evening,
                estimateMinutes = estimate ?: time?.minutes,
                reminderInTitle = reminder,
            ),
        )
    }

    /** "someday" means something only on a line without any date. */
    private fun someday(): Boolean {
        if (date != null || time != null || rule != null || deadline != null || start != null) return false
        for (i in title.indices) for (language in languages) {
            val n = phraseLength(title, i, language.someday)
            if (n == 0) continue
            repeat(n) { title.removeAt(i) }
            return true
        }
        return false
    }

    private fun due(): LocalDate? {
        date?.let { return it }
        val rule = rule ?: return time?.let { it.date ?: firstDay() }
        return rule.first(rule.from ?: firstDay())
    }

    /** Today, or the first day on which the time is still to come. */
    private fun firstDay(): LocalDate {
        val at = time?.time ?: return today
        if (deadline == today) return today
        // Until the account's day starts, it is still "today" on the next day of the calendar.
        val real = if (now < dayStart) today.plusDays(1) else today
        val moment = LocalDateTime.of(real, now)
        return generateSequence(today) { it.plusDays(1) }.first { LocalDateTime.of(it, at) >= moment }
    }

    private fun attribute(i: Int): Int? {
        val text = tokens[i].text
        val word = tokens[i].word
        when {
            text.length < 2 -> return null
            text[0] == '#' && project == null -> project = projectNamed(text.drop(1).trimEnd(',', ';')) ?: return null
            text[0] == '@' -> {
                val name = text.drop(1).trimEnd(',', ';').ifEmpty { return null }
                labels += ParsedLabel(data.labels.firstOrNull { fold(it.name) == fold(name) }?.id, name)
            }
            priority == null && PRIORITY.matches(word) -> priority = word.drop(1).toInt()
            estimate == null && DURATION.matches(word) -> {
                val (minutes, hours, more) = DURATION.matchEntire(word)!!.destructured
                val rest = more.ifEmpty { "0" }.toInt()
                if (rest > 59) return null
                val all = if (hours.isEmpty()) minutes.toInt() else (hours.replace(',', '.').toDouble() * 60 + rest).roundToInt()
                estimate = all.takeIf { it in 1..WEEK_MINUTES } ?: return null
            }
            else -> return null
        }
        return i + 1
    }

    /** The whole name, "Parent/Child", or how the name of only one project begins. Spaces and dashes do not matter. */
    private fun projectNamed(text: String): Project? {
        fun key(name: String) = SEPARATORS.replace(fold(name), "")
        val open = data.projects.filter { !it.archived }
        val byId = open.associateBy { it.id }
        fun Project.fits(path: List<String>): Boolean =
            key(name) == path.last() && (path.size == 1 || byId[parentId]?.fits(path.dropLast(1)) == true)
        val path = text.split('/').map(::key)
        if ("" in path) return null
        fun depth(project: Project) = generateSequence(project) { byId[it.parentId] }.take(open.size).count()
        val exact = open.filter { it.fits(path) }
        if (exact.isNotEmpty() || path.size > 1) return exact.minWithOrNull(compareBy(::depth, { it.id }))
        return open.filter { key(it.name).startsWith(key(text)) }.singleOrNull()
    }

    /** Takes the longest of what can begin at token [i]. */
    private fun phrase(i: Int): Int? {
        if (deadline == null) deadline(i)?.let { deadline = it.value; return it.end }
        if (start == null) start(i)?.let { start = it.value.first; startTime = it.value.second; return it.end }
        one(i) { it.evening }?.let { end ->
            if (!evening) {
                evening = true
                if (date == null) date = today
                return end
            }
        }
        val rule = if (rule == null) rule(i) else null
        val date = if (date == null) date(i) else null
        val time = if (time == null) time(i) ?: byTime(i) else null
        val end = listOfNotNull(rule?.end, date?.end, time?.end).maxOrNull() ?: return null
        when (end) {
            rule?.end -> this.rule = rule.value
            date?.end -> this.date = date.value
            else -> this.time = time!!.value
        }
        return end
    }

    private fun deadline(i: Int): Match<LocalDate>? {
        one(i) { it.deadline }?.let { at -> date(at, sure = true)?.let { return it } }
        // "by Friday 5pm" has a time, which a deadline cannot have: that is when it is due.
        return one(i) { it.by }?.let { date(it, sure = true) }?.takeIf { time(it.end) == null }
    }

    private fun byTime(i: Int) = one(i) { it.by }?.let(::time)

    /** "start Monday 9:00"; a time alone means today. */
    private fun start(i: Int): Match<Pair<LocalDate, LocalTime?>>? {
        val word = one(i) { it.start } ?: return null
        val day = date(word) ?: Match(today, word)
        val at = time(day.end)
        if (at == null && day.end == word) return null
        // "9 to 11" or "in two hours" is more than a start: such a line keeps its words.
        if (at != null && (at.value.date != null || at.value.minutes != null)) return null
        return Match(day.value to at?.value?.time, at?.end ?: day.end)
    }

    // Dates

    /** [sure]: after a word that a date follows, so that "3-4" is one too. */
    private fun date(i: Int, sure: Boolean = false): Match<LocalDate>? = longest { w ->
        val at = i + phraseLength(tokens, i, w.before)
        plainDate(at, w, sure || at > i) ?: if (at > i) plainDate(i, w, sure) else null
    }

    private fun plainDate(i: Int, w: Words, sure: Boolean): Match<LocalDate>? {
        val token = token(i) ?: return null
        w.days.entries.map { it.value to phraseLength(tokens, i, listOf(it.key)) }.maxBy { it.second }.let { (days, n) ->
            if (n > 0) return Match(today.plusDays(days.toLong()), i + n)
        }
        weekday(i, w)?.let { day ->
            // "Monday, March 3"
            return dayAndMonth(i + 1, w) ?: Match(today.with(TemporalAdjusters.next(day)), i + 1)
        }
        val next = phraseLength(tokens, i, w.next)
        val monday = startOfWeek(today, data.prefs.weekStart, Locale.ROOT).plusWeeks(1)
        if (next > 0) {
            val at = i + next
            weekday(at, w)?.let { day ->
                val nearest = today.with(TemporalAdjusters.next(day))
                return Match(if (nearest < monday) nearest.plusWeeks(1) else nearest, at + 1)
            }
            phraseLength(tokens, at, w.week).let { if (it > 0) return Match(monday, at + it) }
            phraseLength(tokens, at, w.month).let {
                if (it > 0) return Match(today.with(TemporalAdjusters.firstDayOfNextMonth()), at + it)
            }
        }
        phraseLength(tokens, i, w.thisOne).let { n ->
            if (n > 0) weekday(i + n, w)?.let { return Match(today.with(TemporalAdjusters.next(it)), i + n + 1) }
        }
        phraseLength(tokens, i, w.inWords).let { n ->
            val (count, end) = (if (n > 0) count(i + n, w) else null) ?: return@let
            unit(end, w)?.let { (unit, after) -> later(count, unit)?.let { return Match(it, after) } }
        }
        return dayAndMonth(i, w) ?: weekdayOfMonth(i, w) ?: numericDate(token, w, sure)?.let { Match(it, i + 1) }
    }

    private fun later(count: Int, unit: String): LocalDate? = when (unit) {
        "day" -> today.plusDays(count.toLong())
        "week" -> today.plusWeeks(count.toLong())
        "month" -> today.plusMonths(count.toLong())
        "year" -> today.plusYears(count.toLong())
        else -> null
    }

    /** "3 Nov", "3. November 2027", "March 31". */
    private fun dayAndMonth(i: Int, w: Words): Match<LocalDate>? {
        val dayFirst = day(i)
        val month = month(if (dayFirst != null) i + 1 else i, w) ?: return null
        val day = dayFirst ?: day(i + 1) ?: return null
        val year = token(i + 2)?.word?.takeIf { it.length == 4 }?.toIntOrNull()
        return if (year != null) dateOf(year, month.value, day)?.let { Match(it, i + 3) }
        else upcoming(month.value, day)?.let { Match(it, i + 2) }
    }

    /** "second Monday", "last Friday of November". */
    private fun weekdayOfMonth(i: Int, w: Words): Match<LocalDate>? {
        val at = i + phraseLength(tokens, i, w.the)
        val nth = token(at)?.let { w.ordinals[it.word] } ?: return null
        val day = weekday(at + 1, w) ?: return null
        val end = at + 2
        val of = phraseLength(tokens, end, w.ofWords)
        val month = if (of > 0) month(end + of, w) else null
        if (month != null) {
            val year = token(end + of + 1)?.word?.takeIf { it.length == 4 }?.toIntOrNull()
            val found = nthWeekday(LocalDate.of(year ?: today.year, month, 1), nth, day)
            val date = if (year == null && found < today) nthWeekday(LocalDate.of(today.year + 1, month, 1), nth, day) else found
            return Match(date, end + of + if (year == null) 1 else 2)
        }
        val found = nthWeekday(today, nth, day)
        val date = if (found < today) nthWeekday(today.withDayOfMonth(1).plusMonths(1), nth, day) else found
        return Match(date, end + phraseLength(tokens, end, w.ofTheMonth))
    }

    private fun numericDate(token: Piece, w: Words, sure: Boolean): LocalDate? {
        ISO_DATE.matchEntire(token.word)?.destructured?.let { (y, m, d) -> return dateOf(y.toInt(), m.toInt(), d.toInt()) }
        val (first, separator, second, separator2, year) = DATE.matchEntire(token.word)?.destructured ?: return null
        when {
            separator2.isNotEmpty() && separator2 != separator -> return null
            // "1.5" is a number, "3-4" are three or four of something.
            separator == "." && separator2.isEmpty() -> return null
            separator == "-" && year.length != 4 && !(sure && separator2.isEmpty()) -> return null
            separator == "/" && separator2.isNotEmpty() && year.isEmpty() -> return null
        }
        val dayFirst = separator == "." || w.dayFirst
        val (day, month) = if (dayFirst) first.toInt() to second.toInt() else second.toInt() to first.toInt()
        // "30/12" can only mean one thing.
        return numericDate(year, month, day) ?: if (separator == "/") numericDate(year, day, month) else null
    }

    private fun numericDate(year: String, month: Int, day: Int) = when (year.length) {
        0 -> upcoming(month, day)
        2 -> dateOf(2000 + year.toInt(), month, day)
        else -> dateOf(year.toInt(), month, day)
    }

    private fun dateOf(year: Int, month: Int, day: Int): LocalDate? = runCatching { LocalDate.of(year, month, day) }.getOrNull()

    private fun upcoming(month: Int, day: Int) = (0..8).firstNotNullOfOrNull { n -> dateOf(today.year + n, month, day)?.takeIf { it >= today } }

    // Times

    private fun time(i: Int): Match<At>? = longest { w ->
        val at = phraseLength(tokens, i, w.at)
        fun named(from: Int) = w.times.entries.firstNotNullOfOrNull { (word, time) ->
            phraseLength(tokens, from, listOf(word)).takeIf { it > 0 }?.let { Match(At(LocalTime.parse(time)), from + it) }
        }
        named(i + at) ?: soon(i, w) ?: clocks(i + at, w, sure = at > 0)
    }

    /** "in 10 minutes" */
    private fun soon(i: Int, w: Words): Match<At>? {
        val n = phraseLength(tokens, i, w.inWords)
        val (count, end) = (if (n > 0) count(i + n, w) else null) ?: return null
        val (unit, after) = unit(end, w) ?: return null
        val minutes = when (unit) { "minute" -> count; "hour" -> count * 60; else -> return null }
        val real = if (now < dayStart) today.plusDays(1) else today
        val moment = LocalDateTime.of(real, now).plusMinutes(minutes.toLong())
        return Match(At(moment.toLocalTime(), date = moment.toLocalDate()), after)
    }

    /** A time or a range of times. [sure]: after a word like "at", so that a number alone is one too. */
    private fun clocks(i: Int, w: Words, sure: Boolean): Match<At>? {
        val token = token(i) ?: return null
        val parts = token.word.split('-', '–')
        if (parts.size == 2) {
            val to = clock(parts[1], i + 1, w) ?: return null
            val from = clock(parts[0], tokens.size, w)?.value ?: return null
            if (!sure && from.bare && to.value.bare) return null
            return range(from, to)
        }
        val from = clock(token.word, i + 1, w) ?: return null
        if (token(from.end)?.word in setOf("-", "–")) {
            val to = token(from.end + 1)?.let { clock(it.word, from.end + 2, w) }
            if (to != null && !(from.value.bare && to.value.bare)) range(from.value, to)?.let { return it }
        }
        return if (from.value.bare && !sure) null else Match(At(from.value.time), from.end)
    }

    private fun range(from: ClockTime, to: Match<ClockTime>): Match<At>? {
        // "3-4pm" starts in the afternoon too, "11-1pm" does not.
        val shifted = if (from.half == null && to.value.half == "p" && from.time.hour < 12) from.time.plusHours(12) else from.time
        val begin = if (shifted < to.value.time) shifted else from.time
        if (begin >= to.value.time) return null
        return Match(At(begin, ChronoUnit.MINUTES.between(begin, to.value.time).toInt()), to.end)
    }

    /** The time [word] is; [next]: the token after it, which may be "pm" or "Uhr". */
    private fun clock(word: String, next: Int, w: Words): Match<ClockTime>? {
        val (h, separator, m, attached) = CLOCK.matchEntire(word.removeSuffix("."))?.destructured ?: return null
        var end = next
        var half = attached.take(1).ifEmpty { null }
        // "am" is also a German word, but not after a time.
        if (half == null && token(next)?.word in setOf("am", "pm", "a.m.", "p.m.") && !(w === GERMAN && token(next)?.word == "am")) {
            half = token(next)!!.word.take(1)
            end++
        }
        val oClock = if (half == null) phraseLength(tokens, next, w.oClock) else 0
        end += oClock
        var minute = m.toIntOrNull() ?: 0
        // "15 Uhr 30"
        if (oClock > 0 && m.isEmpty()) token(end)?.word?.takeIf { it.length == 2 }?.toIntOrNull()?.takeIf { it in 0..59 }?.let {
            minute = it
            end++
        }
        val hour = h.toInt()
        if (minute > 59 || hour > (if (half == null) 23 else 12) || half != null && hour == 0) return null
        val time = LocalTime.of(when (half) { "p" -> hour % 12 + 12; "a" -> hour % 12; else -> hour }, minute)
        return Match(ClockTime(time, bare = half == null && oClock == 0 && separator != ":", half), end)
    }

    // Repetitions

    private fun rule(i: Int): Match<Rule>? = longest { w ->
        // "… and repeat every Monday", "… starting tomorrow every day"
        val early = fromDate(i, w)
        val at = early?.end ?: i
        val main = everyDayOfMonth(at, w) ?: every(at + phraseLength(tokens, at, w.repeat), w) ?: return@longest null
        var (rule, end) = main
        if (early != null) rule = rule.copy(from = early.value)
        while (true) {
            val more = suffix(rule, end, w) ?: break
            rule = more.value
            end = more.end
        }
        Match(rule, end)
    }

    private fun fromDate(i: Int, w: Words): Match<LocalDate>? = phraseLength(tokens, i, w.from).takeIf { it > 0 }?.let { date(i + it, sure = true) }

    private fun suffix(rule: Rule, i: Int, w: Words): Match<Rule>? {
        phraseLength(tokens, i, w.afterCompletion).let { if (it > 0 && !rule.afterCompletion) return Match(rule.copy(afterCompletion = true), i + it) }
        if (rule.until == null) phraseLength(tokens, i, w.until).let { n ->
            if (n == 0) return@let
            date(i + n, sure = true)?.let { return Match(rule.copy(until = it.value), it.end) }
            month(i + n, w)?.let { return Match(rule.copy(until = upcoming(it.value, 1)), i + n + 1) }
        }
        if (rule.times == null) {
            val at = i + phraseLength(tokens, i, w.timesBefore)
            val (count, end) = count(at, w) ?: Match(0, 0)
            val n = if (count > 0) phraseLength(tokens, end, w.timesAfter) else 0
            if (n > 0) return Match(rule.copy(times = count), end + n)
        }
        if (rule.from == null) fromDate(i, w)?.let { return Match(rule.copy(from = it.value), it.end) }
        return null
    }

    /** "on the 15th of every month" */
    private fun everyDayOfMonth(i: Int, w: Words): Match<Rule>? {
        var at = i + phraseLength(tokens, i, w.on)
        at += phraseLength(tokens, at, w.the)
        val day = day(at, ordinal = true) ?: return null
        val n = phraseLength(tokens, at + 1, w.ofEveryMonth)
        return if (n > 0) Match(Rule(nth = day), at + 1 + n) else null
    }

    private fun every(i: Int, w: Words): Match<Rule>? {
        val word = token(i)?.word ?: return null
        w.everyOne[word]?.let { return if (it == "weekday") Match(Rule(workdays = true), i + 1) else onDays(Rule(unit = it), i + 1, w) }
        phraseLength(tokens, i, w.everyOther).let { n ->
            if (n == 0) return@let
            unit(i + n, w)?.let { (unit, end) -> if (unit in DATE_UNITS) return onDays(Rule(2, unit), end, w) }
            val day = weekday(i + n, w) ?: return@let
            val end = i + n + 1
            val month = phraseLength(tokens, end, w.ofTheMonth)
            if (month == 0 && monthAfter(end, w) == null) return Match(Rule(2, "week", setOf(day)), end)
        }
        val at = i + phraseLength(tokens, i, w.every)
        if (at == i) return null
        phraseLength(tokens, at, w.workday).let { if (it > 0) return Match(Rule(workdays = true), at + it) }
        weekdays(at, w)?.let { return Match(Rule(unit = "week", days = it.value), it.end) }
        (w.ordinals[token(at)?.word] ?: day(at, ordinal = true))?.let { nth ->
            val workday = phraseLength(tokens, at + 1, w.workday)
            if (workday > 0 && nth <= 20) {
                val end = at + 1 + workday
                return Match(Rule(nth = nth, workdays = true), end + phraseLength(tokens, end, w.ofTheMonth))
            }
        }
        w.ordinals[token(at)?.word]?.let { nth ->
            val day = weekday(at + 1, w) ?: return@let
            monthAfter(at + 2, w)?.let { return Match(Rule(nth = nth, days = setOf(day), month = it.value), it.end) }
            return Match(Rule(nth = nth, days = setOf(day)), at + 2 + phraseLength(tokens, at + 2, w.ofTheMonth))
        }
        unit(at, w)?.let { (unit, end) -> if (unit in DATE_UNITS) return onDays(Rule(unit = unit), end, w) }
        count(at, w)?.let { (count, next) ->
            val (unit, end) = unit(next, w) ?: return@let
            if (count in 1..999 && unit in DATE_UNITS) return onDays(Rule(count, unit), end, w)
        }
        return day(at, ordinal = true)?.let { Match(Rule(nth = it), at + 1) }
    }

    private fun monthAfter(i: Int, w: Words): Match<Month>? {
        val of = phraseLength(tokens, i, w.ofWords)
        return if (of > 0) month(i + of, w)?.let { Match(it, i + of + 1) } else null
    }

    /** "every 2 weeks on Monday", "every month on the 15th" */
    private fun onDays(rule: Rule, i: Int, w: Words): Match<Rule> {
        val on = phraseLength(tokens, i, w.on)
        if (on > 0 && rule.unit == "week") weekdays(i + on, w)?.let { return Match(rule.copy(days = it.value), it.end) }
        if (on > 0 && rule.unit == "month" && rule.every == 1) {
            val at = i + on + phraseLength(tokens, i + on, w.the)
            val day = day(at, ordinal = true)
            if (day != null && month(at + 1, w) == null) return Match(Rule(nth = day), at + 1)
        }
        return Match(rule, i)
    }

    /** "mon, wed and fri" */
    private fun weekdays(i: Int, w: Words): Match<Set<DayOfWeek>>? {
        val days = linkedSetOf(weekday(i, w) ?: return null)
        var end = i + 1
        while (true) {
            val and = phraseLength(tokens, end, w.and)
            if (and == 0 && !tokens[end - 1].text.endsWith(",")) break
            days += weekday(end + and, w) ?: break
            end += and + 1
        }
        return Match(days, end)
    }

    // Words

    private fun token(i: Int): Piece? = tokens.getOrNull(i)?.takeIf { !it.quoted }

    private fun <T> longest(read: (Words) -> Match<T>?): Match<T>? = languages.mapNotNull(read).maxByOrNull { it.end }

    /** The token after the longest of these phrases. */
    private fun one(i: Int, phrases: (Words) -> List<String>): Int? =
        languages.maxOf { phraseLength(tokens, i, phrases(it)) }.takeIf { it > 0 }?.let { i + it }

    private fun weekday(i: Int, w: Words): DayOfWeek? = nameAt(i, w.weekdays)?.let { DayOfWeek.of(it + 1) }

    private fun month(i: Int, w: Words): Month? = nameAt(i, w.months)?.let { Month.of(it + 1) }

    private fun nameAt(i: Int, names: List<String>) =
        names.indexOfFirst { phraseLength(tokens, i, it.split('|')) > 0 }.takeIf { it >= 0 }

    /** [ordinal]: only "15th" or "15.", not "15". */
    private fun day(i: Int, ordinal: Boolean = false): Int? {
        val (number, end) = token(i)?.let { DAY.matchEntire(it.word) }?.destructured ?: return null
        return number.toInt().takeIf { it in 1..31 && (!ordinal || end.isNotEmpty()) }
    }

    private fun count(i: Int, w: Words): Match<Int>? {
        val word = token(i)?.word ?: return null
        val count = w.counts[word] ?: word.takeIf { it.length <= 3 && it.all(Char::isDigit) }?.toIntOrNull()
        return count?.let { Match(it, i + 1) }
    }

    private fun unit(i: Int, w: Words): Match<String>? = listOf(
        "minute" to w.minute, "hour" to w.hour, "day" to w.day, "week" to w.week, "month" to w.month, "year" to w.year,
    ).firstNotNullOfOrNull { (unit, words) -> phraseLength(tokens, i, words).takeIf { it > 0 }?.let { Match(unit, i + it) } }

    private companion object {
        val DATE_UNITS = setOf("day", "week", "month", "year")

        /** Text in double quotes is taken as it is, without the quotes. */
        fun tokens(line: String): List<Piece> {
            val parts = line.split('"')
            // The last quote has no partner and stays.
            val alone = parts.size % 2 == 0
            return parts.flatMapIndexed { i, part ->
                val last = alone && i == parts.lastIndex
                (if (last) "\"$part" else part).split(Regex("\\s+")).filter { it.isNotEmpty() }.map { Piece(it, quoted = i % 2 == 1 && !last) }
            }
        }

        /** The number of tokens the longest of the [phrases] takes at [i]. */
        fun phraseLength(tokens: List<Piece>, i: Int, phrases: List<String>): Int = phrases.maxOfOrNull { phrase ->
            val words = phrase.split(' ')
            val fits = words.indices.all { k ->
                val word = tokens.getOrNull(i + k)?.takeIf { !it.quoted }?.word
                word == words[k] || word == words[k] + "."
            }
            if (fits) words.size else 0
        } ?: 0
    }
}
