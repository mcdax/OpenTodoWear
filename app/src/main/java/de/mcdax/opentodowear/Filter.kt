package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.text.Collator
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/*
 * Saved filters evaluated on the watch, for accounts whose server cannot read them (end-to-end encryption). The
 * language and its meaning are those of OpenTodo (docs/filters.md and web/src/lib/filter there), checked against
 * its own test vectors. Terms about things the watch does not load end in [NotOnWatch] instead of a wrong list.
 */

/** The filter has a mistake; OpenTodo does not run it either. */
internal class FilterError(message: String) : Exception(message)

/** The filter is fine but asks for something the watch does not know. */
internal class NotOnWatch(val term: String) : Exception(term)

/** What a filter is evaluated against. [tasks] are the open ones, for "blocked". */
internal class FilterContext(
    val clock: Clock,
    val dayStart: String,
    val firstDay: DayOfWeek,
    val me: String,
    val tasks: List<Task>,
    projects: List<Project>,
    labels: List<Label>,
    sections: List<Section>,
) {
    private val children = projects.groupBy { it.parentId }
    private val projectNames = names(projects, Project::name, Project::id)
    private val labelNames = names(labels, Label::name, Label::id)
    private val sectionNames = names(sections, Section::name, Section::id)
    val sectionProject = sections.associate { it.id to it.projectId }
    val open: Set<String> = tasks.filter { it.completedAt == null && it.deletedAt == null }.mapTo(HashSet()) { it.id }

    fun labels(name: String) = idsNamed(labelNames, name)
    fun sections(name: String) = idsNamed(sectionNames, name)
    fun projects(name: String, below: Boolean): Set<String> {
        val found = idsNamed(projectNames, name).toMutableSet()
        var level: Collection<String> = found.toList()
        while (below && level.isNotEmpty()) level = level.flatMap { children[it].orEmpty() }.map { it.id }.filter(found::add)
        return found
    }

    private fun <T> names(all: List<T>, name: (T) -> String, id: (T) -> String) = all.groupBy({ nameKey(name(it)) }, id)
}

private typealias Test = (Task) -> Boolean

/** Reads [query]; null for an empty one, which matches nothing. */
internal fun filter(query: String, context: FilterContext, openOnly: Boolean = false): ((Task) -> Boolean)? {
    if (query.codePointCount(0, query.length) > MAX_QUERY) throw FilterError("too long")
    val tokens = tokens(query)
    if (tokens.isEmpty()) return null
    val parser = Parser(tokens, context)
    val test = try {
        parser.all()
    } catch (e: DateTimeException) {
        throw FilterError("no such date")
    }
    // A filter that does not speak of completed tasks means open ones.
    if (openOnly && parser.namesCompleted) throw NotOnWatch("completed")
    return { it.deletedAt == null && (if (parser.namesState) !it.skipped else it.completedAt == null) && test(it) }
}

// Names

internal fun nameKey(name: String): String = name.trim().lowercase(Locale.ROOT)

/** A name as a filter writes it, cut at its wildcards; `\*` and `\\` stand for the characters themselves. */
private fun pieces(name: String): List<String> {
    val parts = arrayListOf(StringBuilder())
    var i = 0
    while (i < name.length) {
        val c = name[i++]
        when {
            c == '*' -> parts += StringBuilder()
            c == '\\' && i < name.length && name[i] in "*\\" -> parts.last().append(name[i++])
            else -> parts.last().append(c)
        }
    }
    return parts.map { it.toString() }
}

private fun fits(key: String, parts: List<String>): Boolean {
    val end = key.length - parts.last().length
    if (end < parts.first().length || !key.startsWith(parts.first()) || !key.endsWith(parts.last())) return false
    var at = parts.first().length
    for (part in parts.subList(1, parts.size - 1)) {
        val found = key.indexOf(part, at)
        if (found < 0 || found + part.length > end) return false
        at = found + part.length
    }
    return true
}

/** The name exactly as written wins, then the pattern, then the name without its escapes. */
internal fun idsNamed(byName: Map<String, List<String>>, name: String): Set<String> {
    byName[nameKey(name)]?.let { return it.toSet() }
    val parts = pieces(name.trim()).map { it.lowercase(Locale.ROOT) }
    if (parts.size == 1) return byName[nameKey(parts.single())].orEmpty().toSet()
    return byName.filterKeys { fits(it, parts) }.values.flatten().toSet()
}

// Words

private enum class Kind { AND, OR, NOT, OPEN, CLOSE, COMPARE, LABEL, PROJECT, TREE, VALUE, WORD, TEXT }

/** [prefix]: of a [Kind.VALUE] such as "search:". */
private data class Token(val kind: Kind, val text: String, val prefix: String = "")

private val single = mapOf('&' to Kind.AND, '|' to Kind.OR, '!' to Kind.NOT, '(' to Kind.OPEN, ')' to Kind.CLOSE)
private val prefixes = listOf("search", "notes", "workspace", "origin", "assigned", "section", "energy", "request", "sector")
private const val MAX_QUERY = 4096
private const val MAX_DEPTH = 64

private fun tokens(source: String): List<Token> {
    var i = 0
    fun spaces() {
        while (i < source.length && source[i].isWhitespace()) i++
    }
    fun bare(): String {
        val from = i
        while (i < source.length && !source[i].isWhitespace() && source[i] !in "\"&|!()<>=") i++
        return source.substring(from, i)
    }
    // In a name, `\*` and `\\` stay as they are for [pieces].
    fun quoted(name: Boolean): String = buildString {
        i++
        while (i < source.length && source[i] != '"') {
            if (source[i] == '\\' && i + 1 < source.length) {
                if (name && source[i + 1] in "*\\") append('\\')
                i++
            }
            append(source[i++])
        }
        if (i >= source.length) throw FilterError("no closing quote")
        i++
    }
    fun value(name: Boolean) = if (i < source.length && source[i] == '"') quoted(name) else bare()
    fun named(kind: Kind) = Token(kind, value(name = true).ifEmpty { throw FilterError("no name") })

    return buildList {
        while (true) {
            spaces()
            if (i >= source.length) break
            val c = source[i]
            when {
                c in single -> { i++; add(Token(single.getValue(c), c.toString())) }
                c in "<>=" -> {
                    val wide = c != '=' && source.getOrNull(i + 1) == '='
                    i += if (wide) 2 else 1
                    add(Token(Kind.COMPARE, if (wide) "$c=" else "$c"))
                }
                c == '@' -> { i++; add(named(Kind.LABEL)) }
                c == '#' -> {
                    val tree = source.getOrNull(i + 1) == '#'
                    i += if (tree) 2 else 1
                    add(named(if (tree) Kind.TREE else Kind.PROJECT))
                }
                c == '"' -> add(Token(Kind.TEXT, quoted(name = false)))
                else -> {
                    val word = bare()
                    val prefix = prefixes.firstOrNull { word.startsWith("$it:", ignoreCase = true) }
                    if (prefix == null) {
                        add(Token(Kind.WORD, word))
                        continue
                    }
                    var text = word.substring(prefix.length + 1)
                    if (text.isEmpty()) {
                        spaces()
                        text = value(name = prefix == "section")
                    }
                    if (prefix == "sector" && (text.equals("this", true) || text.equals("next", true))) {
                        spaces()
                        text += " " + bare()
                    }
                    if (text.isEmpty()) throw FilterError("nothing after $prefix:")
                    add(Token(Kind.VALUE, text, prefix))
                }
            }
        }
    }
}

// Terms

/** Days from [first] to [last]. */
private class Days(val first: LocalDate, val last: LocalDate = first)

private fun compares(op: String, day: LocalDate, days: Days): Boolean = when (op) {
    "<" -> day < days.first
    "<=" -> day <= days.last
    "=" -> day >= days.first && day <= days.last
    ">=" -> day >= days.first
    else -> day > days.last
}

private class Parser(private val tokens: List<Token>, private val context: FilterContext) {
    private var next = 0
    private var depth = 0
    private val today = context.clock.today

    /** The filter says itself whether it wants completed tasks. */
    var namesState = false
        private set
    var namesCompleted = false
        private set

    fun all(): Test = or().also { if (next < tokens.size) throw FilterError("& or | expected") }

    private fun peek() = tokens.getOrNull(next)
    private fun word() = peek()?.takeIf { it.kind == Kind.WORD }?.text?.lowercase(Locale.ROOT)
    private fun take(kind: Kind) = (peek()?.kind == kind).also { if (it) next++ }
    private fun take(word: String) = (word() == word).also { if (it) next++ }

    private fun or(): Test {
        val items = arrayListOf(and())
        while (take(Kind.OR)) items += and()
        return { task -> items.any { it(task) } }
    }

    private fun and(): Test {
        val items = arrayListOf(not())
        while (take(Kind.AND)) items += not()
        return { task -> items.all { it(task) } }
    }

    private fun not(): Test = when {
        take(Kind.NOT) -> nested { not() }.let { inner -> { !inner(it) } }
        take(Kind.OPEN) -> nested { or() }.also { if (!take(Kind.CLOSE)) throw FilterError(") expected") }
        else -> term()
    }

    private fun nested(read: () -> Test): Test {
        if (++depth > MAX_DEPTH) throw FilterError("too deep")
        return read().also { depth-- }
    }

    private fun term(): Test {
        val token = peek() ?: throw FilterError("term expected")
        next++
        return when (token.kind) {
            Kind.LABEL -> context.labels(token.text).let { ids -> { t -> t.labels.any(ids::contains) } }
            Kind.PROJECT, Kind.TREE -> context.projects(token.text, token.kind == Kind.TREE).let { ids -> { it.projectId in ids } }
            Kind.VALUE -> value(token)
            Kind.WORD -> word(token.text)
            Kind.TEXT -> if (peek()?.kind == Kind.COMPARE) throw NotOnWatch(token.text) else throw FilterError("quoted text")
            else -> throw FilterError("term expected")
        }
    }

    private fun value(token: Token): Test {
        val text = token.text
        return when (token.prefix) {
            "search" -> { t -> t.title.contains(text, ignoreCase = true) || t.description.contains(text, ignoreCase = true) }
            "notes" -> { t -> t.description.contains(text, ignoreCase = true) }
            "section" -> context.sections(text).let { ids -> { it.section() in ids } }
            "assigned" -> if (nameKey(text) == "me") { t -> t.assigneeId == context.me } else throw NotOnWatch("assigned:")
            "energy" -> {
                val wanted = text.lowercase(Locale.ROOT)
                if (wanted !in listOf("deep", "medium", "low")) throw FilterError("energy: $text")
                ({ it.energyName() == wanted })
            }
            "sector" -> period(text).let { wanted -> { it.sector == wanted } }
            else -> throw NotOnWatch("${token.prefix}:")
        }
    }

    private fun word(text: String): Test {
        val word = text.lowercase(Locale.ROOT)
        val compared = peek()?.kind == Kind.COMPARE
        val dated = compared || word() == "before" || word() == "after"
        return when (word) {
            "due" -> date { it.day() }
            "deadline" -> date { parseDate(it.deadline) }
            "start" -> date { parseDate(it.start) }
            "created" -> instant { it.createdAt }
            "completed" -> {
                namesState = true
                namesCompleted = true
                if (dated) instant { it.completedAt } else { t -> t.completedAt != null }
            }
            "open" -> { namesState = true; { it.completedAt == null } }
            // A habit that was missed is not late, it simply goes on.
        "overdue" -> { t -> !t.habit && t.day()?.let { it < today } == true }
        "habit" -> { t -> t.habit }
            "today" -> { t -> t.day() == today }
            "tomorrow" -> { t -> t.day() == today.plusDays(1) }
            "someday" -> { t -> t.start == SOMEDAY }
            "deferred" -> { t -> parseDate(t.start)?.let { it > today } == true }
            "evening" -> { t -> t.evening }
            "morning", "afternoon" -> { t -> t.dayPart == word }
            "subtask" -> { t -> t.parentId != null }
            "recurring" -> { t -> !t.recurrence.isNullOrEmpty() }
            "blocked" -> ::blocked
            "unblocked" -> { t -> !blocked(t) }
            "energy" -> { t -> t.energyName() != null }
            "notes" -> { t -> t.description.isNotBlank() }
            "sector" -> { t -> isPeriod(t.sector) }
            "carried" -> { t -> isPeriod(t.sector) && t.sector!! < period("this " + unit(t.sector)) }
            "assigned" -> { t -> t.assigneeId != null }
            "unassigned" -> { t -> t.assigneeId == null }
            "no" -> without()
            "tracked", "available", "origin", "billable", "request" -> throw NotOnWatch(word)
            else -> when {
                priority.matches(word) -> { t -> t.priority == word.drop(1).toInt() }
                Regex("p\\d+").matches(word) -> throw FilterError(word)
                // A field of the account's own.
                compared -> throw NotOnWatch(text)
                else -> throw FilterError(text)
            }
        }
    }

    private fun without(): Test {
        val name = peek()?.takeIf { it.kind == Kind.WORD || it.kind == Kind.TEXT } ?: throw FilterError("no what?")
        val word = word()
        next++
        return when (word) {
            "date" -> { t -> t.due == null }
            "time" -> { t -> t.due != null && t.due.time == null }
            "project" -> { t -> t.projectId == null }
            "labels" -> { t -> t.labels.isEmpty() }
            "deadline" -> { t -> t.deadline == null }
            "start" -> { t -> t.start == null }
            "energy" -> { t -> t.energyName() == null }
            "notes" -> { t -> t.description.isBlank() }
            "sector" -> { t -> !isPeriod(t.sector) }
            "section" -> { t -> t.section() == null }
            else -> throw NotOnWatch("no ${name.text}")
        }
    }

    private fun Task.day() = due?.moment(context.clock.zone)?.date
    private fun Task.energyName() = (energy as? JsonPrimitive)?.contentOrNull?.ifEmpty { null }

    /** A section only counts in the project it belongs to. */
    private fun Task.section() = sectionId?.takeIf { it in context.sectionProject && context.sectionProject[it] == projectId }

    private fun blocked(task: Task) = task.completedAt == null && task.blockedBy.any { it != task.id && it in context.open }

    private fun date(day: (Task) -> LocalDate?): Test {
        val op = comparison()
        val days = days()
        return { task -> day(task)?.let { compares(op, it, days) } == true }
    }

    private fun instant(at: (Task) -> Long?): Test {
        val op = comparison()
        val days = days()
        val first = startOfDay(days.first, context.dayStart, context.clock.zone)
        val after = startOfDay(days.last.plusDays(1), context.dayStart, context.clock.zone)
        return { task ->
            at(task)?.let {
                when (op) {
                    "<" -> it < first
                    "<=" -> it < after
                    "=" -> it in first until after
                    ">=" -> it >= first
                    else -> it >= after
                }
            } == true
        }
    }

    private fun comparison(): String {
        val token = peek()
        return when {
            take(Kind.COMPARE) -> token!!.text
            take("before") -> "<"
            take("after") -> ">"
            else -> throw FilterError("comparison expected")
        }
    }

    private fun days(): Days {
        val word = word() ?: throw FilterError("date expected")
        next++
        when (word) {
            "today" -> return Days(today)
            "tomorrow" -> return Days(today.plusDays(1))
            "yesterday" -> return Days(today.minusDays(1))
            "this" -> return span(0)
            "last" -> return span(-1)
            "next" -> return span(1)
        }
        // The next one, today included.
        DayOfWeek.entries.firstOrNull { it.name.equals(word, ignoreCase = true) }
            ?.let { return Days(today.with(TemporalAdjusters.nextOrSame(it))) }
        if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(word)) return Days(parseDate(word) ?: throw FilterError(word))
        val count = word.takeIf { it.all(Char::isDigit) }?.toLongOrNull() ?: throw FilterError(word)
        val unit = word()
        if (take("days")) return Days(today.plusDays(if (take("ago")) -count else count))
        if (unit !in listOf("week", "weeks", "month", "months")) throw FilterError("days, weeks or months expected")
        next++
        if (!take("ago")) throw FilterError("ago expected")
        return if (unit!!.startsWith("week")) week(-count) else month(-count)
    }

    private fun span(offset: Long): Days = when {
        take("week") -> week(offset)
        take("month") -> month(offset)
        else -> throw FilterError("week or month expected")
    }

    private val weekStart = today.with(TemporalAdjusters.previousOrSame(context.firstDay))

    private fun week(offset: Long) = weekStart.plusWeeks(offset).let { Days(it, it.plusDays(6)) }
    private fun month(offset: Long) = today.withDayOfMonth(1).plusMonths(offset).let { Days(it, it.plusMonths(1).minusDays(1)) }

    // Time sectors: "2026-W44", "2026-11" or "2026-Q4".

    private fun isPeriod(text: String?) = text != null && sectorPattern.matches(text)
    private fun unit(period: String) = when (period.getOrNull(5)) {
        'W' -> "week"
        'Q' -> "quarter"
        else -> "month"
    }

    private fun period(text: String): String {
        val exact = text.trim().uppercase(Locale.ROOT)
        if (isPeriod(exact)) return exact
        val words = text.trim().lowercase(Locale.ROOT).split(Regex("[\\s_-]+"))
        val offset = when (words.first()) { "this" -> 0L; "next" -> 1L; else -> throw FilterError("sector: $text") }
        return when (words.drop(1).joinToString("-")) {
            // The ISO week of the Monday in the current week, whatever day that starts on.
            "week" -> weekStart.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY)).plusWeeks(offset).let {
                "%04d-W%02d".format(Locale.ROOT, it.get(IsoFields.WEEK_BASED_YEAR), it.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))
            }
            "month" -> today.withDayOfMonth(1).plusMonths(offset).toString().take(7)
            "quarter" -> today.withDayOfMonth(1).plusMonths(3 * offset).let { "%04d-Q%d".format(Locale.ROOT, it.year, it.get(IsoFields.QUARTER_OF_YEAR)) }
            else -> throw FilterError("sector: $text")
        }
    }
}

private val priority = Regex("p[1-4]")
private val sectorPattern = Regex("\\d{4}-(W(0[1-9]|[1-4]\\d|5[0-3])|(0[1-9]|1[0-2])|Q[1-4])")

/**
 * The order a saved filter shows its tasks in. An order the watch cannot work out (urgency, a field of the account's
 * own) falls back to the date, like an unknown one does in OpenTodo.
 */
internal fun viewOrder(view: SavedView, clock: Clock, locale: Locale): Comparator<Task> {
    val sign = if (view.sortDir == "desc") -1 else 1
    val moments = HashMap<String, Moment?>()
    fun Task.at() = moments.getOrPut(id) { due?.moment(clock.zone) }
    val byDate = compareBy<Task, Moment?>(nullsLast()) { it.at() }
    val rest = byDate.thenBy { it.priority }.thenBy { it.position }.thenBy { it.id }
    val collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
    val order: Comparator<Task> = when (view.sortBy) {
        "priority" -> Comparator { a, b -> sign * b.priority.compareTo(a.priority) }
        "created" -> Comparator { a, b -> sign * a.createdAt.compareTo(b.createdAt) }
        "title" -> Comparator { a, b -> sign * collator.compare(a.title, b.title) }
        "deadline" -> Comparator { a, b ->
            if (a.deadline == null || b.deadline == null) compareValues(a.deadline == null, b.deadline == null)
            else sign * a.deadline.compareTo(b.deadline)
        }
        "position" -> {
            val rank = view.manualOrder.withIndex().associate { it.value to it.index }
            val placed = compareBy<Task> { rank[it.id] ?: Int.MAX_VALUE }.thenBy { it.position }.then(rest)
            return if (sign < 0) placed.reversed() else placed
        }
        // Without a date comes last in both directions.
        else -> Comparator { a, b -> byDate.compare(a, b).let { if (a.due != null && b.due != null) sign * it else it } }
    }
    return order.then(rest)
}

/** The tasks of [view] in its order, evaluated on the watch; [tasks] are the open ones. */
internal fun tasksOf(view: SavedView, context: FilterContext, projects: List<Project>, locale: Locale): List<String> {
    val matches = filter(view.query, context, openOnly = true) ?: return emptyList()
    val archived = projects.filter { it.archived }.mapTo(HashSet()) { it.id }
    return context.tasks.filter { it.projectId !in archived && matches(it) }.sortedWith(viewOrder(view, context.clock, locale)).map { it.id }
}
