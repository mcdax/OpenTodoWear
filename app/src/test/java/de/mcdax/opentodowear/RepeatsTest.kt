package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** Checks the dates of repeating tasks against OpenTodo's own vectors (`src/test/resources`, AGPL-3.0). */
class RepeatsTest {
    private val all = vectors("recurrence.vectors.json")
    private fun cases(name: String) = all.getValue(name).jsonArray.map { it.jsonObject }
    private fun JsonObject.text(name: String, default: String? = null) = (this[name] as? JsonPrimitive)?.contentOrNull ?: default
    private fun JsonObject.day(name: String) = text(name)?.takeIf { it.isNotEmpty() }?.let(LocalDate::parse)

    @Test
    fun `reads what the server reads`() {
        val cases = cases("parse")
        assertEquals(142, cases.size)
        for (case in cases) {
            val input = case.text("input")!!
            val read = Repeats.parse(input)
            if (case["canonical"] == null) assertNull(input, read)
            else {
                assertNotNull(input, read)
                assertEquals(input, Repeats.parse(case.text("canonical")!!), read)
            }
        }
    }

    @Test
    fun `the next date is the server's`() {
        val cases = cases("next")
        assertEquals(125, cases.size)
        for (case in cases) {
            val rule = Repeats.parse(case.text("rule")!!)!!
            val today = case.day("today")!!
            val due = case.day("due") ?: today
            val from = if (rule.afterCompletion) case.day("completedOn") ?: today else due
            // The date that follows, or the first one after today if that has passed too.
            val next = rule.after(from, from)?.let { if (rule.afterCompletion || it >= today) it else rule.after(from, today) }
                ?.takeIf { rule.until == null || it <= rule.until }
                ?.takeIf { rule.times == null || case.text("done", "0")!!.toInt() + 1 < rule.times }
            assertEquals(case.text("name"), case.day("expected"), next)
        }
    }

    @Test
    fun `the latest missed date is the server's`() {
        val cases = cases("latest")
        assertEquals(18, cases.size)
        for (case in cases) {
            val rule = Repeats.parse(case.text("rule")!!)!!
            assertEquals(case.text("name"), case.day("expected"), rule.latest(case.day("due")!!, case.day("target")!!))
        }
    }
}
