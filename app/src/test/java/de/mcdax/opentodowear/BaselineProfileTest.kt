package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The profiles name classes as text: renaming the package or the start page must not leave them behind. */
class BaselineProfileTest {
    private val own = "Lde/mcdax/opentodowear/"

    private fun rules(name: String) =
        File("src/main/baselineProfiles/$name").readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    @Test
    fun `baseline profile covers the whole app`() {
        assertEquals(listOf("HP$own**->**(**)**", "$own**;"), rules("baseline-prof.txt"))
        assertEquals(own, "L${MainActivity::class.java.name.substringBeforeLast('.').replace('.', '/')}/")
    }

    @Test
    fun `startup profile lists classes of the start that exist, without wildcards`() {
        val rules = rules("startup-prof.txt")
        assertTrue(rules.none { '*' in it })
        for (name in listOf("MainActivity", "AppKt", "ListsKt", "Repository", "Session")) {
            assertTrue(name, rules.any { it.startsWith("HSP$own$name;->") })
            Class.forName("de.mcdax.opentodowear.$name", false, javaClass.classLoader)
        }
    }
}
