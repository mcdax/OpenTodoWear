package de.mcdax.opentodowear

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class QrCodeTest {
    @Test
    fun `the longest addresses give 33 modules in the Wi-Fi and 37 over the internet`() = runTest {
        val dialogue = Dialogue(backgroundScope, RelayToken().sid, { 0 }) { PageAnswer("done") }
        assertEquals(33, qrMatrix("http://192.168.178.123:65535/#" + codeFragment(dialogue, null, unlock = true, language = "de")).size)
        for (relay in RELAYS) assertEquals(37, qrMatrix("${relay.page}#" + codeFragment(dialogue, relay, unlock = true, language = "de")).size)
    }

    @Test
    fun `finder patterns are dark on light`() {
        val m = qrMatrix("https://example.org/")
        val finder = listOf("#######", "#.....#", "#.###.#", "#.###.#", "#.###.#", "#.....#", "#######")
        for ((dx, dy) in listOf(0 to 0, m.size - 7 to 0, 0 to m.size - 7)) {
            assertEquals(finder, (0 until 7).map { y -> (0 until 7).joinToString("") { x -> if (m.dark(dx + x, dy + y)) "#" else "." } })
        }
        assertTrue("light separator", (0 until 8).none { m.dark(7, it) })
    }

    /** Display in px with the density the emulators have; heights and widths of the texts as at that density. */
    private fun layout(widthDp: Int, heightDp: Int, round: Boolean, modules: Int = 29, font: Float = 1f): QrLayout {
        fun px(dp: Float) = (dp * 2).toInt()
        return qrLayout(
            widthDp * 2, heightDp * 2, round, modules, titleHeight = px(17 * font), titleMinWidth = px(90f), statusHeight = px(16 * font),
            gap = px(4f), margin = px(4f),
        )
    }

    private fun check(l: QrLayout, widthDp: Int, heightDp: Int, round: Boolean, modules: Int = 29, font: Float = 1f) {
        val name = "$widthDp×$heightDp round=$round modules=$modules font=$font: $l"
        assertTrue(name, l.module >= QR_MIN_MODULE_PX)
        assertEquals(name, (modules + 8) * l.module, l.side)
        assertTrue(name, (l.titleTop ?: l.codeTop) >= 0)
        assertTrue(name, l.statusTop >= l.codeTop + l.side)
        assertTrue(name, l.statusTop + 32 * font <= heightDp * 2)
        assertTrue(name, l.statusWidth > 0)
        if (round) {
            val reach = maxOf(heightDp - l.codeTop, l.codeTop + l.side - heightDp).toDouble()
            assertTrue(name, hypot(l.side / 2.0, reach) <= widthDp)
        }
    }

    @Test
    fun `fits every display`() {
        for ((w, h, round) in listOf(Triple(192, 192, true), Triple(227, 227, true), Triple(192, 192, false), Triple(201, 238, false))) {
            for (modules in listOf(29, 33, 37)) for (font in listOf(1f, 1.3f)) check(layout(w, h, round, modules, font), w, h, round, modules, font)
        }
    }

    /** The code on a watch with Android 11 and its status bar: the circle is larger than what the app may use. */
    @Test
    fun `two lines and the arrow leave the status line its width`() {
        for ((w, h) in listOf(192 to 192, 227 to 227, 227 to 203)) for (modules in listOf(29, 33, 37)) {
            val lines = 48
            val l = qrLayout(
                w * 2, h * 2, true, modules, titleHeight = 34, titleMinWidth = 180, statusHeight = lines, gap = 10, margin = 8,
                statusMinWidth = 190, below = 28,
            )
            val name = "$w×$h modules=$modules: $l"
            assertTrue(name, l.statusWidth >= 189)
            assertTrue(name, l.codeTop >= 8)
            assertTrue(name, l.statusTop + lines + 28 <= h * 2 - 8)
            assertTrue(name, hypot(l.side / 2.0, maxOf(h - l.codeTop, l.codeTop + l.side - h).toDouble()) <= minOf(w, h))
        }
    }

    @Test
    fun `modules grow with the display, the title stays at the normal font`() {
        assertEquals(5, layout(192, 192, round = true).module)
        assertEquals(6, layout(227, 227, round = true).module)
        assertNotNull(layout(192, 192, round = true).titleTop)
        assertNotNull(layout(227, 227, round = true).titleTop)
        assertNotNull(layout(201, 238, round = false).titleTop)
    }

    @Test
    fun `the title goes before the code gets smaller`() {
        val l = layout(192, 192, round = true, font = 2f)
        assertNull(l.titleTop)
        assertTrue("$l", l.module >= QR_MIN_MODULE_PX)
    }
}
