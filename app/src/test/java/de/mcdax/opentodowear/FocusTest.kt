package de.mcdax.opentodowear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class FocusTest {
    private val m = 60_000L
    private val standard = FocusPrefs(emptyMap())
    private fun prefs(vararg set: Pair<String, String>) = FocusPrefs(mapOf(*set))
    private fun pomodoro(prefs: FocusPrefs = standard, before: FocusRun? = null, at: Long = 0) = startFocus(before, "t", FocusMode.POMODORO, null, at, prefs)

    /** As the web app writes it. */
    private val web = """{"v":1,"rev":"r1","taskId":"t","mode":"pomodoro","phase":"break","startedAt":100,"resumedAt":100,"accumulatedMs":0,
        "plannedMs":300000,"cycle":2,"breakKind":"short","entryId":null,"ended":{"kind":"work","workedMs":1500000,"at":100,"runStartedAt":5,"auto":true}}"""

    @Test
    fun `reads what the web app writes and writes the same back`() {
        val run = FocusRun.read(web)!!
        assertEquals(listOf(FocusPhase.BREAK, BreakKind.SHORT, 2, true), listOf(run.phase, run.breakKind, run.cycle, run.ended?.auto))
        assertEquals(AppJson.parseToJsonElement(web), AppJson.parseToJsonElement(run.write()))
        assertTrue("null has to be written", "\"plannedMs\":null" in startFocus(null, "t", FocusMode.FLOWTIME, null, 0, standard).write())
    }

    @Test
    fun `leaves alone what it does not understand`() {
        for (text in listOf("", "x", "[]", web.replace("\"v\":1", "\"v\":2"), web.replace("\"break\"", "\"nap\""), web.replace("\"cycle\":2,", ""), web.replace("\"t\"", "null"))) {
            assertNull(text, FocusRun.read(text))
        }
    }

    @Test
    fun `settings outside their range count as not set`() {
        val p = prefs("focus_work_minutes" to "500", "focus_long_break_every" to "0", "focus_presets" to "15, x,3,15,90", "focus_mode" to "nap", "focus_flow_ratio" to "3")
        assertEquals(listOf(25, 4, listOf(15, 90), FocusMode.POMODORO, 3), listOf(p.workMinutes, p.longBreakEvery, p.presets, p.mode, p.flowRatio))
        assertEquals(listOf(10, 20, 40), standard.presets)
    }

    @Test
    fun `a pause does not count`() {
        val paused = pomodoro().pause(10 * m)
        assertEquals(15 * m, paused.remaining(60 * m))
        assertNull(paused.plannedEnd)
        val again = paused.resume(60 * m)
        assertEquals(75 * m, again.plannedEnd)
        assertEquals(FocusPhase.WORK, again.at(75 * m - 1, standard).phase)
        val over = again.at(80 * m, standard)
        assertEquals(FocusEnded(EndKind.WORK, 25 * m, 75 * m, 0, BreakKind.SHORT), over.ended)
        assertEquals(FocusPhase.DONE, over.phase)
        assertEquals("the time worked", 25 * m, over.shown(80 * m))
    }

    @Test
    fun `every fourth pomodoro is followed by the long break and then counting starts again`() {
        var run = pomodoro()
        val breaks = ArrayList<BreakKind?>()
        val cycles = ArrayList<Int>()
        var now = 0L
        repeat(5) {
            cycles += run.cycle
            now = run.plannedEnd!!
            run = run.at(now, standard).takeBreak(now, standard)
            breaks += run.breakKind
            now = run.plannedEnd!!
            run = pomodoro(before = run.at(now, standard), at = now)
        }
        assertEquals(listOf(1, 2, 3, 4, 1), cycles)
        assertEquals(listOf(BreakKind.SHORT, BreakKind.SHORT, BreakKind.SHORT, BreakKind.LONG, BreakKind.SHORT), breaks)
    }

    @Test
    fun `phases that start by themselves do so at the end of the one before`() {
        val both = prefs("focus_auto_start" to "both")
        val rest = pomodoro(both).at(26 * m, both)
        assertEquals(listOf(FocusPhase.BREAK, 25 * m, true), listOf(rest.phase, rest.startedAt, rest.ended?.auto))
        val work = pomodoro(both).at(31 * m, both)
        assertEquals(listOf(FocusPhase.WORK, 30 * m, 2, EndKind.BREAK), listOf(work.phase, work.startedAt, work.cycle, work.ended?.kind))
        // Only pomodoros go on by themselves.
        assertEquals(FocusPhase.DONE, startFocus(null, "t", FocusMode.COUNTDOWN, 10, 0, both).at(11 * m, both).phase)
    }

    @Test
    fun `a button outside the app belongs to the phase it was shown for`() {
        val both = prefs("focus_auto_start" to "both")
        val run = pomodoro(both).copy(rev = "r")
        val rest = run.at(26 * m, both)
        val work = run.at(31 * m, both)
        // Neither writes anything down, so they have the same rev.
        assertEquals(4, setOf(run.mark, rest.mark, work.mark, run.pause(m).mark).size)
        assertEquals("the clock alone changes nothing", rest.mark, run.at(27 * m, both).mark)
        assertEquals(FocusPhase.WORK, run.at(26 * m, standard).pressed(FocusReceiver.START, 27 * m, standard)?.phase)
        assertEquals("already under way", null, run.pressed(FocusReceiver.START, m, standard))
    }

    @Test
    fun `an open-ended session earns a break by its length and can move to another task`() {
        val run = startFocus(null, "t", FocusMode.FLOWTIME, null, 0, standard)
        assertEquals(FocusPhase.WORK, run.at(500 * m, standard).phase)
        val moved = run.carryOn("u", 30 * m)
        assertEquals(50 * m, moved.elapsed(50 * m))
        assertEquals(10 * m, moved.takeBreak(50 * m, standard).plannedMs)
        assertEquals(10 * m, moved.stop(50 * m).takeBreak(55 * m, standard).plannedMs)
        assertEquals("at least a minute", m, run.takeBreak(m, standard).plannedMs)
    }

    @Test
    fun `more time only shortly after the end`() {
        val over = pomodoro().at(25 * m, standard)
        assertTrue(over.canExtend(26 * m))
        assertFalse(over.canExtend(35 * m))
        val more = over.extend(5, 26 * m)
        assertEquals(listOf(FocusPhase.WORK, 31 * m, 1), listOf(more.phase, more.plannedEnd, more.cycle))
        val auto = prefs("focus_auto_start" to "breaks")
        assertTrue(pomodoro(auto).at(26 * m, auto).canExtend(26 * m))
        assertFalse("a break somebody chose", over.takeBreak(26 * m, standard).canExtend(26 * m))
    }

    @Test
    fun `completing ends the session with the time worked`() {
        val done = pomodoro().complete(7 * m)
        assertEquals(FocusEnded(EndKind.COMPLETE, 7 * m, 7 * m, 0, taskId = "t"), done.ended)
        assertFalse(done.canBreak)
        assertNotNull(FocusRun.read(done.copy(rev = "x").write()))
    }

    @Test
    fun `time is shown like in the web app`() {
        assertEquals(listOf("24:59", "0:00", "1:05:00", "0:00"), listOf(25 * m - 1, 999, 65 * m, -5).map(::focusTime))
    }

    @Test
    fun `the timer's buttons keep their distance from the ring and from each other`() {
        for (radius in 96..125) for (two in listOf(false, true)) with(focusSpots(radius.toFloat(), two)) {
            val buttons = listOfNotNull(Triple(mainX, mainY, main), Triple(sideX, sideY, side), Triple(-sideX, sideY, side).takeIf { !two })
            for ((x, y, size) in buttons) assertTrue("radius $radius", hypot(x, y) + size / 2 <= radius - 2 - 6 - 8 + 0.01 && size >= 44)
            // Two buttons leave room below them, so they sit lower.
            assertTrue(!two || sideY > focusSpots(radius.toFloat(), two = false).sideY)
            for (a in buttons) for (b in buttons) if (a !== b) {
                assertTrue("radius $radius", hypot(a.first - b.first, a.second - b.second) >= (a.third + b.third) / 2 + 6)
            }
        }
    }
}
