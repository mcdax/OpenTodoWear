package de.mcdax.opentodowear

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class QuickAddTest {
    /** Parts of a line the watch leaves to the server. */
    private val otherSettings = setOf("dayParts", "energy", "sectors", "members", "links", "rollPastTime", "dayMonthOrder")

    @Test
    fun `reads lines like the server`() {
        val wrong = ArrayList<String>()
        var read = 0
        for (case in vectors("quickadd.vectors.json").getValue("cases").jsonArray.map { it.jsonObject }) {
            val ctx = case.getValue("ctx").jsonObject
            val expect = case.getValue("expect").jsonObject
            val line = case.getValue("line").jsonPrimitive.content
            if (ctx.keys.any { it in otherSettings } || expect["reminders"]?.jsonArray?.isNotEmpty() == true) continue
            if (expect["spentMinutes"]?.jsonPrimitive?.intOrNull != null || line in leftOut) continue
            read++
            val minutes = ctx["dayStart"]?.jsonPrimitive?.intOrNull ?: 0
            val data = Snapshot(
                projects = AppJson.decodeFromJsonElement<List<Project>>(ctx.getValue("projects")),
                prefs = AccountPrefs(dayStart = "%02d:%02d".format(minutes / 60, minutes % 60)),
            )
            val language = ctx.getValue("languages").jsonArray.first().jsonPrimitive.content
            val got = readLine(line, ctx.text("today")!!, ctx.text("now")!!, data, Locale.forLanguageTag(language))
            val f = got.fields
            val want = mapOf(
                "title" to expect.text("title"),
                "due" to (expect["due"] as? JsonObject)?.let { Due(it.text("date")!!, it.text("time")) }.toString(),
                "projectId" to expect.text("projectId"),
                "labels" to expect["labels"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().toString(),
                "priority" to expect.text("priority"),
                "estimateMinutes" to expect.text("estimateMinutes"),
                "recurrence" to expect.text("recurrence"),
                "deadline" to expect.text("deadline")?.ifEmpty { null },
                "start" to expect.text("startDate")?.ifEmpty { null },
                "startTime" to expect.text("startTime")?.ifEmpty { null },
            )
            val have = mapOf(
                "title" to got.title, "due" to f.due.toString(), "projectId" to f.projectId, "labels" to f.labels.map { it.name }.toString(),
                "priority" to f.priority?.toString(), "estimateMinutes" to f.estimateMinutes?.toString(), "recurrence" to f.recurrence,
                "deadline" to f.deadline, "start" to f.start, "startTime" to f.startTime,
            )
            // The server's cases do not always say these.
            val keys = want.keys.filter { it !in setOf("deadline", "start", "startTime") || it in expect || it == "start" && "startDate" in expect }
            val differ = keys.filter { want[it] != have[it] }
            if (differ.isNotEmpty()) wrong += "$line: " + differ.joinToString { "$it ${have[it]} instead of ${want[it]}" }
        }
        assertEquals("", wrong.joinToString("\n"))
        assertEquals(true, read > 120)
    }

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull

    /** Here the watch keeps more in the title than the server does: what it is not sure about must not get lost. */
    private val leftOut = setOf(
        "Pay rent in September", "Miete zahlen im September", "Exam 15-16", "Termin 15-16", "Termin 10-12", "Audit 5th Friday",
    )

    private val data = Snapshot(projects = listOf(Project("h", "Home")), labels = listOf(Label("l", "Gift")))
    private fun read(line: String, language: Locale = Locale.US) = readLine(line, "2026-03-11", "10:00", data, language)

    @Test
    fun `leaves reminders in the title`() {
        val read = read("Call Jo tomorrow remind me at 9 #home")
        assertEquals("Call Jo remind me at 9 #home", read.title)
        assertEquals(Due("2026-03-12"), read.fields.due)
    }

    @Test
    fun `knows existing labels in any spelling and new ones by name`() {
        assertEquals(listOf(ParsedLabel("l", "gift"), ParsedLabel(null, "new")), read("Flowers @gift @new").fields.labels)
    }

    @Test
    fun `a German watch understands both languages, any other only English`() {
        assertEquals(Due("2026-03-12", "15:00"), read("Zahnarzt morgen um 15 Uhr", Locale.GERMANY).fields.due)
        assertEquals(Due("2026-03-12", "15:00"), read("Dentist tomorrow at 3pm", Locale.GERMANY).fields.due)
        assertEquals("Zahnarzt morgen", read("Zahnarzt morgen").title)
    }

    @Test
    fun `what is in quotes means nothing but itself`() {
        val read = read("Watch \"Someday\"")
        assertEquals("Watch Someday", read.title)
        assertNull(read.fields.start)
    }

    @Test
    fun `a day start it cannot read counts as midnight`() {
        val odd = data.copy(prefs = AccountPrefs(dayStart = "late"))
        assertEquals(Due("2026-03-12", "09:00"), readLine("Call Jo at 9:00", "2026-03-11", "10:00", odd, Locale.US).fields.due)
    }

    @Test
    fun `does not choke on anything`() {
        for (line in listOf("", " ", "\"", "#", "@", "+", "every", "in", "in 999 years", "every 0 days", "31.2.", "at 25:99", "p5", "jeden", "bis", "every 31st until", "+99999", "at -", "3 - "))
            for (language in listOf(Locale.US, Locale.GERMANY)) read(line, language)
    }
}
