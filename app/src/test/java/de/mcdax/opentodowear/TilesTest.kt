package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TilesTest {
    @Test
    fun `a tap on the tile names the task and the date it showed`() {
        val task = Task("a|b", title = "A", due = Due("2026-03-11"))
        val id = Taps.id(TasksTile.doneId(task))
        assertEquals("a|b" to "2026-03-11", TasksTile.done(Taps.what(id)!!))
        assertEquals("x" to null, TasksTile.done(Taps.what(Taps.id(TasksTile.doneId(Task("x"))))!!))
        assertEquals(TasksTile.UNDO, Taps.what(Taps.id(TasksTile.UNDO)))
        assertNull(TasksTile.done(TasksTile.UNDO))
    }

    @Test
    fun `links into the app are not taps on the tile`() {
        for (id in listOf("", "add", "TODAY", "some-task-id")) assertNull(Taps.what(id))
        assertNotEquals(null, Taps.what(Taps.id("x")))
    }
}
