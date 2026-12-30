package com.freehtmltoapk.shell

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

/** Rich push messages: reading the wire format, filters, show-later on each phone's clock, the cap. */
class PushSpecTest {
    private fun msg(vararg kv: Pair<String, String>) = RichPush.parse(mapOf("p_v" to "1", "p_title" to "Sale") + kv, "fcm1")

    @Test fun readsEverythingAndDropsUnsafeParts() {
        val m = msg("p_id" to "m1", "p_layout" to "promo", "p_url" to "javascript:alert(1)", "p_image" to "http://x/a.png",
            "p_accent" to "#ff0000", "p_badge" to "50% OFF, today only!", "p_buttons" to """[{"t":"Buy","u":"/shop"},{"t":"Later","u":"ftp://x"},{"t":""},{"t":"4"},{"t":"5"}]""",
            "p_sound" to "0", "p_ttl" to "5", "p_html" to "<b>hi</b>", "p_fmt" to "html")!!
        assertEquals("m1", m.id); assertEquals("promo", m.layout)
        assertEquals("", m.url); assertEquals("", m.image)
        assertEquals("#ff0000", m.accent); assertEquals(16, m.badge.length)
        assertEquals(listOf("Buy" to "/shop", "Later" to "", "4" to ""), m.buttons)
        assertFalse(m.sound); assertEquals(5, m.ttlHours); assertTrue(m.formatted); assertEquals("<b>hi</b>", m.html)
        assertEquals("standard", msg("p_layout" to "weird")!!.layout)
        assertNull("not ours", RichPush.parse(mapOf("title" to "x"), "a"))
        assertNull("no title", RichPush.parse(mapOf("p_v" to "1"), "a"))
        assertTrue("a cancel needs no title", RichPush.parse(mapOf("p_v" to "1", "p_cancel" to "1", "p_id" to "m1"), "a")!!.cancel)
        assertEquals("replace key is the tag", "daily", msg("p_replace" to "daily")!!.tag)
    }

    private val phone = PushPhone("en", "IN", 7, 34, daysSinceOpen = 10, daysSinceInstall = 40, tags = mapOf("plan" to "pro"), user = null, bucket = 42)

    @Test fun filtersRunOnThePhone() {
        assertTrue(PushRules.matches(null, phone))
        assertTrue(PushRules.matches(JSONObject("""{"lang":["ta","en"],"country":["in"]}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"lang":["ta"]}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"minV":8}"""), phone))
        assertTrue(PushRules.matches(JSONObject("""{"inactiveDays":7}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"activeDays":7}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"newDays":30}"""), phone))
        assertTrue(PushRules.matches(JSONObject("""{"tagIs":{"plan":"pro"}}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"tagNo":["plan"]}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"signedIn":true}"""), phone))
        assertTrue(PushRules.matches(JSONObject("""{"bucket":[0,49]}"""), phone))
        assertFalse(PushRules.matches(JSONObject("""{"bucket":[50,99]}"""), phone))
    }

    @Test fun abSplitKeepsOnlyThisPhonesHalf() {
        // Bucket 42: version A ([0,49]) is this phone's, B ([50,99]) is dropped before it is counted.
        assertTrue(PushRules.inBucket(JSONObject("""{"bucket":[0,49],"lang":["fr"]}"""), phone))
        assertFalse(PushRules.inBucket(JSONObject("""{"bucket":[50,99]}"""), phone))
        assertTrue(PushRules.inBucket(null, phone))
        assertTrue(PushRules.inBucket(JSONObject("""{"lang":["en"]}"""), phone))
    }

    @Test fun showLaterUsesEachPhonesOwnClock() {
        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val now = java.util.Calendar.getInstance(ist).apply { set(2026, 10, 13, 10, 0, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
        val nine = PushRules.showAt(msg("p_local" to "09:00")!!, now, ist)
        assertEquals("09:00 already passed today: tomorrow", now + 23 * 3_600_000L, nine)
        assertEquals(now + 2 * 3_600_000L, PushRules.showAt(msg("p_local" to "12:00")!!, now, ist))
        assertEquals("a date in the past: now", 0L, PushRules.showAt(msg("p_local" to "09:00", "p_date" to "2026-11-01")!!, now, ist))
        assertEquals(0L, PushRules.showAt(msg()!!, now, ist))
        assertEquals(now + 600_000, PushRules.showAt(msg("p_at" to (now + 600_000).toString())!!, now, ist))
    }

    @Test fun capAndEndedCountdowns() {
        assertTrue(PushRules.underCap(msg()!!, 99))
        assertFalse(PushRules.underCap(msg("p_cap" to "2")!!, 2))
        assertFalse(PushRules.stillUseful(msg("p_layout" to "countdown", "p_until" to "1000")!!, 2000))
        assertTrue(PushRules.stillUseful(msg("p_layout" to "countdown", "p_until" to "3000")!!, 2000))
    }

    /** FreeApp.notifyUser (website/worker/lib/notify.js): p_data reaches the page as an object of short strings. */
    @Test fun userToUserMessageCarriesItsData() {
        val m = msg("p_id" to "u-1", "p_data" to """{"order":"7","paid":"true"}""")!!
        assertTrue(m.id.startsWith(RichPush.USER_MESSAGE_PREFIX))
        assertEquals("7", JSONObject(m.data).getString("order"))
        assertEquals("7", m.toJson().getJSONObject("data").getString("order"))
        assertEquals("", msg("p_data" to """{"a":{"b":1}}""")!!.data)
        assertEquals("", msg("p_data" to "not json")!!.data)
        assertTrue(msg()!!.toJson().isNull("data"))
    }
}
