package com.freehtmltoapk.shell

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/** Remote update in the app: only signed manifests for this app are trusted, and they are read strictly. */
class RemoteUpdateTest {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    private val pub = Base64.getEncoder().encodeToString(pair.public.encoded)
    private fun sign(text: String) = Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").apply { initSign(pair.private); update(text.toByteArray()) }.sign())
    private val sha = "a".repeat(64)
    private fun manifest(extra: JSONObject.() -> Unit = {}) = JSONObject().put("v", 1).put("package", "com.example.shop").put("version", 3).put("kind", "files")
        .put("entry", "index.html").put("files", JSONObject().put("index.html", org.json.JSONArray().put(sha).put(12)).put("js/app.js", org.json.JSONArray().put(sha).put(3)))
        .put("rollout", 50).put("notices", JSONObject()).apply(extra).toString()

    @Test fun onlyTheOwnersSignatureCounts() {
        val m = manifest()
        assertTrue(RemoteUpdate.verify(pub, m, sign(m)))
        assertFalse("changed after signing", RemoteUpdate.verify(pub, m.replace("\"version\":3", "\"version\":4"), sign(m)))
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        assertFalse("another key", RemoteUpdate.verify(Base64.getEncoder().encodeToString(other.public.encoded), m, sign(m)))
        assertFalse("garbage", RemoteUpdate.verify(pub, m, "bm9wZQ=="))
    }

    @Test fun manifestsAreReadStrictly() {
        val m = RemoteUpdate.parse(manifest(), "com.example.shop")
        assertNotNull(m)
        assertEquals(3, m!!.version); assertEquals(50, m.rollout); assertEquals(sha to 12L, m.files["index.html"])
        assertNull("another app", RemoteUpdate.parse(manifest(), "com.example.blog"))
        assertNull("../ path", RemoteUpdate.parse(manifest { put("files", JSONObject().put("../x", org.json.JSONArray().put(sha).put(1))) }, "com.example.shop"))
        assertNull("no start page", RemoteUpdate.parse(manifest { put("entry", "nope.html") }, "com.example.shop"))
        assertNull("bad hash", RemoteUpdate.parse(manifest { put("files", JSONObject().put("index.html", org.json.JSONArray().put("xyz").put(1))) }, "com.example.shop"))
        assertNull("http url", RemoteUpdate.parse(manifest { put("kind", "url"); put("url", "http://x.com") }, "com.example.shop"))
        val back = RemoteUpdate.parse(JSONObject().put("v", 1).put("package", "com.example.shop").put("version", 9).put("kind", "shipped").toString(), "com.example.shop")
        assertEquals("shipped", back?.kind)
        val w = RemoteUpdate.parse(manifest { put("minApk", 14); put("wifiOnly", true) }, "com.example.shop")!!
        assertEquals(14L, w.minApk); assertTrue(w.wifiOnly)
    }

    @Test fun gradualRelease() {
        assertTrue(RemoteUpdate.inRollout(0, 1))
        assertFalse(RemoteUpdate.inRollout(1, 1))
        assertTrue(RemoteUpdate.inRollout(99, 100))
        assertFalse(RemoteUpdate.inRollout(50, 50))
    }

    /** A page's own `button{width:100%}` once stretched the banner's close button across it (2026-12-08). */
    @Test fun bannerElementsIgnoreThePagesCss() {
        val src = java.io.File("src/main/java/com/freehtmltoapk/shell/RemoteUpdate.kt").readText()
        val at = src.indexOf("fun bannerScript")
        val styles = Regex("""\.style\.cssText='([^']*)""").findAll(src.substring(at, minOf(src.length, at + 6000))).map { it.groupValues[1] }.toList()
        assertTrue(styles.size >= 6)
        styles.forEach { assertTrue("every banner element resets the page's styles: $it", it.startsWith("all:initial;") || it.startsWith("all:unset;")) }
    }
}
