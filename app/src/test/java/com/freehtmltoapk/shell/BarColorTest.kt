package com.freehtmltoapk.shell

import org.junit.Assert.assertEquals
import org.junit.Test

/** Bar colours at night: only the untouched white default turns dark. */
class BarColorTest {
    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val yellow = 0xFFFDE68A.toInt()
    private val navy = 0xFF1E3A8A.toInt()
    private val page = 0xFF101010.toInt()

    @Test fun aPickedLightColourStaysAtNight() {
        assertEquals(yellow, pickBarColor(true, yellow, null, page))
        assertEquals(navy, pickBarColor(true, navy, null, page))
    }

    @Test fun whiteTurnsIntoTheDarkBackgroundOrBlack() {
        assertEquals(page, pickBarColor(true, white, null, page))
        assertEquals(black, pickBarColor(true, white, null, null))
    }

    @Test fun ownDarkColourWinsAndDayIsUnchanged() {
        assertEquals(navy, pickBarColor(true, yellow, navy, page))
        assertEquals(white, pickBarColor(false, white, navy, page))
    }
}
