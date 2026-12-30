package com.freehtmltoapk.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The no-code full-screen rules: never at launch, never on the first screen, cooldown, daily cap, no two in a row. */
class InterstitialGateTest {
    private var now = 0L
    private var day = "2026-11-10"
    private var saved: Pair<String, Map<String, Int>> = "" to emptyMap()
    private fun gate() = PlacementGate({ now }, { day }, { saved }, { d, m -> saved = d to m })

    @Test fun neverAtLaunchOrOnTheFirstScreen() {
        val g = gate()
        assertEquals(0, g.navigation())
        assertFalse("first page, 0 s after launch", g.allowed("i", 60, 20, 0, userAction = false))
        now = 20_000
        assertFalse("still the first screen", g.allowed("i", 60, 20, 0, userAction = false))
        g.navigation()
        assertTrue("second screen after the grace period", g.allowed("i", 60, 20, 0, userAction = false))
        assertFalse("notBefore 60 s stretches the launch grace", g.allowed("i", 60, 20, 60, userAction = false))
    }

    @Test fun tapsNeedTheGracePeriodButNotASecondScreen() {
        val g = gate(); g.navigation()
        assertFalse(g.allowed("i", 60, 20, 0, userAction = true))
        now = 15_000
        assertTrue(g.allowed("i", 60, 20, 0, userAction = true))
    }

    @Test fun cooldownGlobalGapAndNoTwoInARow() {
        val g = gate(); now = 20_000; g.navigation(); g.navigation()
        assertTrue(g.allowed("i", 60, 20, 0, userAction = false)); g.shown("i")
        now += 5_000; g.action()
        assertFalse("another format inside the 15 s global gap", g.allowed("r", 15, 0, 0, userAction = true))
        now += 25_000; g.navigation()
        assertFalse("30 s later: inside the 60 s cooldown of this placement", g.allowed("i", 60, 20, 0, userAction = false))
        assertTrue("a different placement with its own cooldown is fine", g.allowed("r", 15, 0, 0, userAction = true))
        now += 31_000
        assertTrue("after a navigation and the cooldown", g.allowed("i", 60, 20, 0, userAction = false))
        g.shown("i")
        now += 120_000
        assertFalse("no navigation and no tap since the last ad", g.allowed("i", 60, 20, 0, userAction = false))
        g.action()
        assertTrue("a tap in between is user action", g.allowed("i", 60, 20, 0, userAction = true))
    }

    @Test fun dailyCapIsPerPlacementAndResetsWithTheDay() {
        val g = gate(); now = 20_000; g.navigation()
        repeat(2) { g.navigation(); now += 100_000; assertTrue(g.allowed("i", 60, 2, 0, userAction = false)); g.shown("i") }
        assertEquals("2026-11-10" to mapOf("i" to 2), saved)
        g.navigation(); now += 100_000
        assertFalse("cap of 2 reached", g.allowed("i", 60, 2, 0, userAction = false))
        assertTrue("another placement has its own count", g.allowed("o", 60, 2, 0, userAction = true))
        day = "2026-11-11"
        assertTrue("new day, new cap", g.allowed("i", 60, 2, 0, userAction = false))
        assertTrue("0 = no cap", gate().let { it.navigation(); it.navigation(); now += 20_000; it.allowed("i", 60, 0, 0, userAction = false) })
    }

    @Test fun occurrencesCountPerPlacement() {
        val g = gate()
        assertEquals(1, g.occurrence("a")); assertEquals(2, g.occurrence("a")); assertEquals(1, g.occurrence("b"))
    }
}
