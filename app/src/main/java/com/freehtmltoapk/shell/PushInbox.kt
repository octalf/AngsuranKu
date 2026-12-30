package com.freehtmltoapk.shell

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The app's own inbox of push messages (newest first, 50 kept), so a message is never lost when the tray is cleared.
 * The page reads it with FreeApp.push.inbox() and marks, removes or clears entries. Also this phone's facts for the
 * message filters and the daily cap. Stored in plain app prefs (no personal data: the owner's own messages).
 */
object PushInbox {
    private const val PREFS = "fhta_push_inbox"
    const val MAX = 50

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized fun all(c: Context): JSONArray = runCatching { JSONArray(prefs(c).getString("items", "[]")) }.getOrDefault(JSONArray())

    @Synchronized private fun save(c: Context, a: JSONArray) { prefs(c).edit().putString("items", a.toString()).apply() }

    /** Adds or replaces (same id or same replace key) a message. */
    @Synchronized fun add(c: Context, m: RichPush, now: Long = System.currentTimeMillis()) {
        val out = JSONArray().put(m.toJson().put("at", now).put("read", false).put("tag", m.tag))
        val old = all(c)
        for (i in 0 until old.length()) {
            val o = old.optJSONObject(i) ?: continue
            if (o.optString("id") == m.id || o.optString("tag") == m.tag) continue
            if (out.length() >= MAX) break
            out.put(o)
        }
        save(c, out)
    }

    @Synchronized fun remove(c: Context, idOrTag: String) {
        val old = all(c); val out = JSONArray()
        for (i in 0 until old.length()) { val o = old.optJSONObject(i) ?: continue; if (o.optString("id") != idOrTag && o.optString("tag") != idOrTag) out.put(o) }
        save(c, out)
    }

    @Synchronized fun markRead(c: Context, id: String?) {
        val a = all(c)
        for (i in 0 until a.length()) { val o = a.optJSONObject(i) ?: continue; if (id == null || o.optString("id") == id) o.put("read", true) }
        save(c, a)
    }

    @Synchronized fun clear(c: Context) = save(c, JSONArray())

    fun unread(c: Context): Int { val a = all(c); return (0 until a.length()).count { a.optJSONObject(it)?.optBoolean("read") == false } }

    // ------------------------------------------------------------------ facts for filters and the cap

    private fun day(now: Long) = (now / 86_400_000L).toInt()

    /** Called on every app start: the day it was last opened (for "active"/"inactive" filters). */
    fun opened(c: Context, now: Long = System.currentTimeMillis()) {
        val p = prefs(c)
        val e = p.edit().putInt("openDay", day(now))
        if (!p.contains("installDay")) e.putInt("installDay", day(now))
        e.apply()
    }

    fun daysSinceOpen(c: Context, now: Long = System.currentTimeMillis()) = day(now) - prefs(c).getInt("openDay", day(now))
    fun daysSinceInstall(c: Context, now: Long = System.currentTimeMillis()) = day(now) - prefs(c).getInt("installDay", day(now))

    /** How many messages were shown today (the daily cap). */
    fun shownToday(c: Context, now: Long = System.currentTimeMillis()): Int {
        val p = prefs(c)
        return if (p.getInt("capDay", -1) == day(now)) p.getInt("capCount", 0) else 0
    }

    fun countShown(c: Context, now: Long = System.currentTimeMillis()) {
        val n = shownToday(c, now) + 1
        prefs(c).edit().putInt("capDay", day(now)).putInt("capCount", n).apply()
    }

    /** A stable number 0..99 for this phone (A/B splits and test groups). */
    fun bucket(c: Context): Int {
        val p = prefs(c)
        return p.getInt("bucket", -1).takeIf { it >= 0 } ?: (0 until 100).random().also { p.edit().putInt("bucket", it).apply() }
    }

    /** "Show in-app pop-ups": the page can turn them off (FreeApp.push.overlays(false)). */
    fun overlaysOn(c: Context) = prefs(c).getBoolean("overlays", true)
    fun setOverlays(c: Context, on: Boolean) = prefs(c).edit().putBoolean("overlays", on).apply()

    // ------------------------------------------------------------------ scheduled messages (shown later by an alarm)

    @Synchronized fun schedule(c: Context, data: Map<String, String>, at: Long) {
        val o = JSONObject(prefs(c).getString("later", "{}") ?: "{}")
        o.put(data["p_id"] ?: at.toString(), JSONObject().put("at", at).put("data", JSONObject(data as Map<*, *>)))
        prefs(c).edit().putString("later", o.toString()).apply()
    }

    @Synchronized fun takeDue(c: Context, now: Long = System.currentTimeMillis()): List<Map<String, String>> {
        val o = runCatching { JSONObject(prefs(c).getString("later", "{}") ?: "{}") }.getOrDefault(JSONObject())
        val due = ArrayList<Map<String, String>>()
        o.keys().asSequence().toList().forEach { k ->
            val e = o.optJSONObject(k) ?: return@forEach
            if (e.optLong("at") <= now + 60_000) {
                val d = e.optJSONObject("data") ?: JSONObject()
                due += d.keys().asSequence().associateWith { d.optString(it) }
                o.remove(k)
            }
        }
        prefs(c).edit().putString("later", o.toString()).apply()
        return due
    }

    @Synchronized fun unschedule(c: Context, id: String) {
        val o = runCatching { JSONObject(prefs(c).getString("later", "{}") ?: "{}") }.getOrDefault(JSONObject())
        o.remove(id); prefs(c).edit().putString("later", o.toString()).apply()
    }

    fun nextDue(c: Context): Long {
        val o = runCatching { JSONObject(prefs(c).getString("later", "{}") ?: "{}") }.getOrDefault(JSONObject())
        return o.keys().asSequence().mapNotNull { o.optJSONObject(it)?.optLong("at") }.minOrNull() ?: 0
    }
}

/**
 * Anonymous counts for the owner's stats (received, shown, opened, clicked, blocked, filtered) and a once-a-day
 * "this phone exists" for the audience size. No personal data: a random install id, the app version, the phone's
 * language and Android version; the country comes from the server's own view of the connection.
 */
object PushStats {
    const val BASE = "https://freehtmltoapk.com/push/"

    fun report(c: Context, id: String, event: String, button: Int = -1, variant: String = "") {
        // A user-to-user message (FreeApp.notifyUser, ids "u-…") is not the creator's send: never in their statistics.
        if (id.isEmpty() || id.startsWith(RichPush.USER_MESSAGE_PREFIX)) return
        post(c, "ev", JSONObject().put("id", id.take(64)).put("ev", event).put("btn", button).put("ab", variant))
    }

    /** Once a day at most: the phone says it exists, with what the audience filters can use. */
    fun hello(c: Context, on: Boolean, tags: Map<String, String>, signedIn: Boolean) {
        val p = c.getSharedPreferences("fhta_push_inbox", Context.MODE_PRIVATE)
        val today = (System.currentTimeMillis() / 86_400_000L).toInt()
        if (p.getInt("helloDay", -1) == today) return
        p.edit().putInt("helloDay", today).apply()
        val install = p.getString("install", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").also { p.edit().putString("install", it).apply() }
        val v = runCatching {
            val i = c.packageManager.getPackageInfo(c.packageName, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
        }.getOrDefault(0L)
        post(c, "hello", JSONObject().put("d", install).put("lang", java.util.Locale.getDefault().language).put("v", v)
            .put("api", android.os.Build.VERSION.SDK_INT).put("on", on).put("signedIn", signedIn)
            .put("tags", JSONObject(tags.entries.take(20).associate { it.key to it.value })))
    }

    private fun post(c: Context, what: String, body: JSONObject) {
        val url = BASE + c.packageName + "/" + what
        Thread {
            runCatching {
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 10_000; conn.readTimeout = 10_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                conn.responseCode; conn.disconnect()
            }
        }.start()
    }
}
