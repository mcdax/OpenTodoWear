package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** Checks the filters against OpenTodo's own vectors (`src/test/resources`, AGPL-3.0). */
class FilterTest {
    private val all = vectors("evaluate.vectors.json")
    private fun list(name: String) = (all[name] as JsonArray).map { it.jsonObject }
    private inline fun <reified T> rows(name: String): List<T> =
        list(name).filter { it["deleted_at"].let { d -> d == null || d.toString() == "null" } }.map { AppJson.decodeFromJsonElement<T>(it) }

    private val today = LocalDate.parse(all.text("today")!!)
    private val clock = Clock(today, today.atTime(12, 0), ZoneOffset.UTC)

    // The vectors leave out what has its default value.
    private val tasks = list("tasks").map { AppJson.decodeFromJsonElement<Task>(JsonObject(mapOf("created_at" to JsonPrimitive(1792454400000)) + it)) }
    private val context = FilterContext(
        clock, "00:00", DayOfWeek.MONDAY, all.text("me")!!, tasks, rows("projects"), rows("labels"), rows("sections"),
    )

    private fun ids(query: String) = filter(query, context)?.let { f -> tasks.filter(f).map { it.id } }.orEmpty()

    /** Terms the watch does not know. */
    private val unknown = Regex(
        "\\b(tracked|origin|habit|billable|request|available|cost|account|team|hours)\\b|workspace:|assigned: (?!me\\b)",
        RegexOption.IGNORE_CASE,
    )

    @Test
    fun `finds the tasks OpenTodo finds`() {
        var compared = 0
        for (case in list("cases")) {
            val query = case.text("query")!!
            if (unknown.containsMatchIn(query)) {
                assertThrows(query, NotOnWatch::class.java) { ids(query) }
            } else {
                assertEquals(query, (case["ids"] as JsonArray).map { it.jsonPrimitive.content }, ids(query))
                compared++
            }
        }
        assertTrue("only $compared compared", compared > 80)
    }

    @Test
    fun `names with wildcards`() {
        val names = vectors("wildcards.vectors.json")
        fun fits(pattern: String, name: String) = idsNamed(mapOf(nameKey(name) to listOf("x")), pattern).isNotEmpty()
        for (v in (names["matches"] as JsonArray).map { it.jsonObject }) {
            assertEquals("$v", v["match"]!!.jsonPrimitive.boolean, fits(v.text("pattern")!!, v.text("name")!!))
        }
    }

    @Test
    fun `mistakes are errors`() {
        val wrong = listOf(
            "@", "#", "today tomorrow", "(today", "today)", "today &", "| today", "p5", "due", "due <", "due < soon", "due = 2026-02-30",
            "search:", "energy: high", "sector: last week", "nonsense", "\"text\"", "@\"open", "2 weeks", "due < 2 weeks", "due < this year",
            "no", "due < 99999999999999 days", "!".repeat(65) + "today", "a".repeat(5000),
        )
        for (query in wrong) assertThrows(query, FilterError::class.java) { ids(query) }
        assertNull(filter("  ", context))
        assertEquals(ids("today"), ids("!".repeat(64) + "today"))
    }

    @Test
    fun `the week starts on the account's day`() {
        fun at(day: String, first: DayOfWeek) = FilterContext(
            clock.copy(today = LocalDate.parse(day)), "00:00", first, "", emptyList(), emptyList(), emptyList(), emptyList(),
        )
        fun fits(query: String, task: Task, context: FilterContext) = filter(query, context)!!(task)
        val sunday = Task("a", due = Due("2026-11-01"))
        assertTrue(fits("due = this week", sunday, at("2026-11-04", DayOfWeek.SUNDAY)))
        assertTrue(!fits("due = this week", sunday, at("2026-11-04", DayOfWeek.MONDAY)))
        // On a Sunday that starts the week, "this week" is already the ISO week of the next day.
        assertTrue(fits("sector: this week", Task("a", sector = "2026-W45"), at("2026-11-01", DayOfWeek.SUNDAY)))
        assertTrue(fits("sector: this week", Task("a", sector = "2026-W44"), at("2026-11-01", DayOfWeek.MONDAY)))
        assertTrue(fits("carried", Task("a", sector = "2026-Q3"), at("2026-11-01", DayOfWeek.MONDAY)))
        assertTrue(fits("sector: next quarter", Task("a", sector = "2027-Q1"), at("2026-11-01", DayOfWeek.MONDAY)))
    }

    @Test
    fun `a list of completed tasks is not shown as an empty one`() {
        for (query in listOf("completed", "!completed & today", "#Home | completed"))
            assertThrows(query, NotOnWatch::class.java) { tasksOf(SavedView("v", query = query), context, emptyList(), Locale.ENGLISH) }
    }

    @Test
    fun `a filter shows its tasks in its own order`() {
        val some = listOf(
            Task("a", title = "Zebra", due = Due("2026-11-05"), priority = 2, position = 3.0, createdAt = 1),
            Task("b", title = "élan", due = Due("2026-11-05", "09:00"), priority = 4, position = 2.0, createdAt = 3, deadline = "2026-12-01"),
            Task("c", title = "Eel", priority = 1, position = 1.0, createdAt = 2, deadline = "2026-11-20"),
            Task("d", title = "apple", due = Due("2026-11-04"), priority = 4, position = 4.0, createdAt = 4, projectId = "old"),
        )
        val projects = listOf(Project("old", archived = true))
        val with = FilterContext(clock, "00:00", DayOfWeek.MONDAY, "", some, projects, emptyList(), emptyList())
        fun order(by: String, dir: String = "asc", manual: List<String> = emptyList()) =
            tasksOf(SavedView("v", query = "open", sortBy = by, sortDir = dir, manualOrder = manual), with, projects, Locale.ENGLISH).joinToString("")
        assertEquals("bac", order("due"))
        assertEquals("abc", order("due", "desc"))
        assertEquals("bac", order("urgency"))
        assertEquals("bac", order("priority"))
        assertEquals("cab", order("priority", "desc"))
        assertEquals("cba", order("title"))
        assertEquals("acb", order("created"))
        assertEquals("cba", order("deadline"))
        assertEquals("bca", order("deadline", "desc"))
        assertEquals("acb", order("position", manual = listOf("a")))
        assertEquals("bca", order("position", "desc", listOf("a")))
    }
}
