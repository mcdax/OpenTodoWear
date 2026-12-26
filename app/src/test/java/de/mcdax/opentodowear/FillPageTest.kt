package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Test

class FillPageTest {
    @Test
    fun `texts cannot break out of the page`() {
        val page = fillPage("""<html lang="{{lang}}"><p>{{a}}</p><script>const T = {{texts}}</script>""", mapOf("a" to "</script><b>\"&"), "de")
        assertEquals("""<html lang="de"><p>&lt;/script>&lt;b>&quot;&amp;</p><script>const T = {"a":"\u003c/script>\u003cb>\"&"}</script>""", page)
    }
}
