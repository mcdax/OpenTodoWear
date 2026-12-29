package de.mcdax.opentodowear

import androidx.wear.protolayout.DimensionBuilders.DpProp
import androidx.wear.protolayout.DimensionBuilders.ExpandedDimensionProp
import androidx.wear.protolayout.expression.VersionBuilders.VersionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TilesTest {
    @Test
    fun `a tap on the tile names the task and the date it showed`() {
        val task = Task("a|b", title = "A", due = Due("2026-03-11"))
        val id = Taps.id(TasksTile.doneId(task))
        assertEquals("a|b" to "2026-03-11", TasksTile.done(Taps.what(id)!!))
        assertEquals("x" to null, TasksTile.done(Taps.what(Taps.id(TasksTile.doneId(Task("x"))))!!))
        assertNull(TasksTile.undoOf(TasksTile.doneId(task)))
    }

    @Test
    fun `undo on the tile names the change it was offered for`() {
        val what = Taps.what(Taps.id(TasksTile.undoId("op1")))!!
        assertEquals("op1", TasksTile.undoOf(what))
        assertNull(TasksTile.done(what))
    }

    @Test
    fun `each tap counts once, also if another one came in between`() {
        val day = 24 * 60 * 60_000L
        val now = 10 * day
        val a = "tap|${now - 1000}|x"
        val b = "tap|${now - 900}|y"
        val used = Taps.use(b, Taps.use(a, emptySet(), now)!!, now)!!
        assertEquals(setOf(a, b), used)
        assertNull(Taps.use(a, used, now))
        assertNull(Taps.use("tap|${now - day - 1}|z", used, now))
        // What cannot come again is not kept for ever.
        val later = "tap|${now + day}|z"
        assertEquals(setOf(later), Taps.use(later, used, now + day))
    }

    @Test
    fun `links into the app are not taps on the tile`() {
        for (id in listOf("", "add", "TODAY", "some-task-id")) assertNull(Taps.what(id))
        assertNotEquals(null, Taps.what(Taps.id("x")))
    }

    @Test
    fun `a ring stays full once the goal is reached`() {
        // Whole rounds are dropped when it is drawn: 1 would be an empty ring.
        for ((value, goal) in listOf(25 to 25, 34 to 25, 0 to 0)) assertTrue(ringShare(value, goal) % 1f > 0.99f)
        assertEquals(0.6f, ringShare(3, 5), 0.001f)
        assertEquals(0f, ringShare(0, 5), 0f)
    }

    @Test
    fun `the button follows the edge by itself only on newer renderers`() {
        fun renderer(major: Int, minor: Int) = VersionInfo.Builder().setMajor(major).setMinor(minor).build()
        for (old in listOf(200, 300, 302)) assertFalse(drawsEdge(renderer(1, old)))
        for (new in listOf(303, 403, 601)) assertTrue(drawsEdge(renderer(1, new)))
        assertTrue(drawsEdge(renderer(2, 0)))
    }

    @Test
    fun `the drawn button is as wide as the library's`() {
        assertEquals(99.8f, edgeWidth(192), 0.1f)
        assertEquals(109f, edgeWidth(227), 0.1f)
    }

    @Test
    fun `a ring gets a size of its own where the renderer cannot fit it`() {
        fun renderer(minor: Int) = VersionInfo.Builder().setMajor(1).setMinor(minor).build()
        assertTrue(ringSize(renderer(403), 227, half = false) is ExpandedDimensionProp)
        for (minor in listOf(200, 300, 402)) {
            assertEquals(113.5f, (ringSize(renderer(minor), 227, half = false) as DpProp).value, 0.1f)
            assertEquals(76.8f, (ringSize(renderer(minor), 192, half = true) as DpProp).value, 0.1f)
        }
    }

    @Test
    fun `the tile lists two tasks and one where a large font leaves no room`() {
        assertEquals(listOf(2, 2, 2, 1), listOf(tileTasks(false, 1f), tileTasks(false, 1.3f), tileTasks(true, 1f), tileTasks(true, 1.3f)))
    }

    @Test
    fun `a tile row starts with the title so that only the time can be cut off`() {
        assertEquals("Call the dentist · Overdue · 4:30 PM", tileLine("Call the dentist", "Overdue", "4:30 PM"))
        assertEquals("Water the plants", tileLine("Water the plants", null, null))
    }
}
