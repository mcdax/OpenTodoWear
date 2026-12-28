package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class TranslationsTest {
    private val folders = File("src/main/res").listFiles { f: File -> File(f, "strings.xml").exists() }!!.sortedBy { it.name }
    private val placeholder = Regex("%(?:\\d\\$)?[ds]")

    private fun elements(folder: File, tag: String): List<Element> {
        val list = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(folder, "strings.xml")).getElementsByTagName(tag)
        return (0 until list.length).map { list.item(it) as Element }
    }

    private fun texts(folder: File) = elements(folder, "string").filter { it.getAttribute("translatable") != "false" }.associate { it.getAttribute("name") to it.textContent }
    private fun plurals(folder: File) = elements(folder, "plurals").associate { p ->
        val items = p.getElementsByTagName("item")
        p.getAttribute("name") to (0 until items.length).map { items.item(it) as Element }.associate { it.getAttribute("quantity") to it.textContent }
    }

    private fun holes(text: String) = placeholder.findAll(text).map { it.value }.sorted().toList()

    @Test
    fun `there are sixteen languages`() = assertEquals(
        listOf("", "-de", "-es", "-fr", "-it", "-ja", "-ko", "-nl", "-pl", "-pt-rBR", "-ru", "-sv", "-tr", "-uk", "-zh-rCN", "-zh-rTW").map { "values$it" },
        folders.map { it.name },
    )

    @Test
    fun `every language has every text with the same placeholders`() {
        val english = texts(folders.first())
        for (folder in folders) {
            val here = texts(folder)
            assertEquals(folder.name, english.keys, here.keys)
            for ((name, text) in here) {
                assertTrue("${folder.name} $name", text.isNotBlank())
                assertEquals("${folder.name} $name", holes(english.getValue(name)), holes(text))
            }
        }
    }

    @Test
    fun `every language has every number form it needs`() {
        val forms = mapOf(
            "en" to setOf("one", "other"), "ja" to setOf("other"), "ko" to setOf("other"), "zh" to setOf("other"),
            "pl" to setOf("one", "few", "many", "other"), "ru" to setOf("one", "few", "many", "other"), "uk" to setOf("one", "few", "many", "other"),
        ) + listOf("es", "fr", "it", "pt").associateWith { setOf("one", "many", "other") }
        val english = plurals(folders.first())
        for (folder in folders) {
            val here = plurals(folder)
            assertEquals(folder.name, english.keys, here.keys)
            val language = folder.name.removePrefix("values").removePrefix("-").substringBefore("-").ifEmpty { "en" }
            for ((name, items) in here) {
                assertEquals("${folder.name} $name", forms[language] ?: setOf("one", "other"), items.keys)
                // Forms for more than one number have to say which.
                for ((form, text) in items) if (form != "one" || holes(text).isNotEmpty()) assertEquals("${folder.name} $name $form", holes(english.getValue(name).getValue("other")), holes(text))
                if (language in setOf("pl", "ru", "uk", "fr", "pt")) assertTrue("${folder.name} $name: one is not only 1", language == "pl" || holes(items.getValue("one")).isNotEmpty())
            }
        }
    }

    @Test
    fun `the page on the phone has the language of the watch, and calls the button what the watch calls it`() {
        val page = File("src/main/assets/signin/texts.js").readText()
        val names = folders.map { texts(it).getValue("page_language") }
        assertEquals("one each", names.size, names.toSet().size)
        for ((folder, name) in folders.zip(names)) {
            val part = Regex("^const $name = \\{\n(.*?)^\\}", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL)).find(page)
            assertTrue("${folder.name}: $name", part != null)
            val no = texts(folder).getValue("phone_question_no")
            val denied = part!!.groupValues[1].lines().first { it.startsWith("  denied: ") }
            assertTrue("${folder.name}: $denied should quote $no", no in denied)
        }
    }

    @Test
    fun `what the watch reads by itself is said in a language it knows`() {
        assertTrue(readsHere(Locale.US))
        assertTrue(readsHere(Locale.GERMANY))
        for (language in listOf("fr", "ja", "uk")) assertTrue(language, !readsHere(Locale.forLanguageTag(language)))
        val data = Snapshot(syncedAt = 1)
        for (folder in folders.filter { it.name in setOf("values", "values-de") }) {
            val locale = if (folder.name == "values") Locale.US else Locale.GERMANY
            for (name in listOf("task_example", "date_example", "deadline_example", "repeat_example")) {
                val line = texts(folder).getValue(name).substringAfter(": ").trim('“', '”', '„')
                val read = readLine(line, "2026-12-01", "08:00", data, locale).fields
                assertTrue("$line: $read", read.due != null)
                if (name == "repeat_example") assertTrue(line, read.recurrence != null)
            }
        }
    }
}
