package com.freehtmltoapk.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** "The start has begun" is not "the ads SDK can be called": the SDK refuses every ad call until initialize has returned. */
class AdsStartTest {
    private val src = File("src/ads/java/com/freehtmltoapk/shell/AdsManager.kt").readText()

    @Test fun adCallsWaitForTheSdkNotForTheStart() {
        // The one reader left is adsBack, which starts the SDK when nothing has started it yet.
        assertEquals(1, Regex("started\\.get\\(\\)").findAll(src).count())
        assertTrue(src.contains("if (sdkReady) return true"))
        val init = src.indexOf("MobileAds.initialize(activity")
        assertTrue(init > 0 && src.indexOf("sdkReady = true", init) > init)
    }

    @Test fun aFailedStartCanBeTriedAgain() {
        // The last "initFailed" is the start's own; the first one is about consent, before any start.
        assertTrue(src.indexOf("started.set(false)") in src.indexOf("MobileAds.initialize(activity") until src.lastIndexOf("\"initFailed\""))
    }
}
