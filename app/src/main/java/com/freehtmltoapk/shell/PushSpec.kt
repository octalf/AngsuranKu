package com.freehtmltoapk.shell

import org.json.JSONArray
import org.json.JSONObject

/**
 * One rich push message (owner, 2026-11-13: "all AppMint things, more advanced than them"). Sent DATA-ONLY by Free
 * HTML to APK, so the app always draws it itself, open or closed: the same layouts, buttons, pictures and rules
 * everywhere. Pure Kotlin (PushSpecTest); the drawing is in the push shells (PushTray).
 *
 * Wire keys (all strings, FCM data): `p_v`=1, `p_id`, `p_title`, `p_body`, `p_url`, `p_layout`, `p_image`, `p_icon`,
 * `p_accent`, `p_badge`, `p_cta`, `p_lines` (\n), `p_until` (epoch ms), `p_progress`, `p_buttons` (JSON
 * [{"t","u"}]), `p_sound`, `p_quiet`, `p_ttl` (hours), `p_group`, `p_replace`, `p_cancel`, `p_at` (epoch ms),
 * `p_local` ("HH:MM", each phone's own clock) + `p_date` ("YYYY-MM-DD"), `p_surface` (push|inapp|both),
 * `p_inapp` (banner|modal|sheet|full), `p_f` (JSON filters), `p_cap` (most per phone per day), `p_ab` (variant).
 */
data class RichPush(
    val id: String,
    val title: String,
    val body: String,
    val url: String = "",
    val layout: String = STANDARD,
    val image: String = "",
    val icon: String = "",
    val accent: String = "",
    val badge: String = "",
    val cta: String = "",
    val lines: List<String> = emptyList(),
    val until: Long = 0,
    val progress: Int = -1,
    val buttons: List<Pair<String, String>> = emptyList(),
    val sound: Boolean = true,
    val quiet: Boolean = false,
    val ttlHours: Int = 0,
    val group: String = "",
    val replace: String = "",
    val cancel: Boolean = false,
    val at: Long = 0,
    val localTime: String = "",
    val localDate: String = "",
    val surface: String = "push",
    val inapp: String = "banner",
    val filters: JSONObject? = null,
    val cap: Int = 0,
    val variant: String = "",
    /** In-app pop-up as the owner's own HTML: inline (small) or a https page (bigger, hosted by us). */
    val html: String = "",
    val htmlUrl: String = "",
    /** Tray text with simple HTML (b, i, u, font color, br). */
    val formatted: Boolean = false,
    /** FreeApp.notifyUser's data: a JSON object of short strings (p_data), for the page; "" when none. */
    val data: String = "",
) {
    /** The notification's tag: a replace key makes a newer message take the older one's place. */
    val tag: String get() = replace.ifEmpty { id }
    val showsInTray: Boolean get() = surface != "inapp"
    val showsInApp: Boolean get() = surface == "inapp" || surface == "both"

    fun toJson(): JSONObject = JSONObject().put("id", id).put("title", title).put("body", body).put("url", url).put("layout", layout)
        .put("image", image).put("icon", icon).put("accent", accent).put("badge", badge).put("cta", cta)
        .put("lines", JSONArray(lines)).put("until", until).put("progress", progress)
        .put("buttons", JSONArray(buttons.map { JSONObject().put("t", it.first).put("u", it.second) }))
        .put("inapp", inapp).put("variant", variant).put("html", html).put("htmlUrl", htmlUrl).put("formatted", formatted)
        .put("data", if (data.isEmpty()) JSONObject.NULL else JSONObject(data))

    companion object {
        /** Message ids of FreeApp.notifyUser (website/worker/lib/notify.js): not the creator's sends, so no statistics. */
        const val USER_MESSAGE_PREFIX = "u-"

        /** p_data as a JSON object of at most 10 short string values, or "" (anything else is dropped). */
        fun userData(raw: String?): String {
            if (raw.isNullOrEmpty() || raw.length > 4000) return ""
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
            if (o.length() > 10) return ""
            val out = JSONObject()
            for (k in o.keys()) { val v = o.opt(k); if (v is JSONObject || v is org.json.JSONArray) return ""; out.put(k.take(32), o.optString(k).take(200)) }
            return out.toString()
        }

        const val STANDARD = "standard"
        val LAYOUTS = listOf(STANDARD, "image", "banner", "promo", "list", "countdown", "progress", "minimal")
        val INAPP = listOf("banner", "modal", "sheet", "full")
        const val TITLE_MAX = 120
        const val BODY_MAX = 1000
        const val BUTTONS_MAX = 3
        const val BUTTON_MAX = 24
        const val BADGE_MAX = 16
        const val LINES_MAX = 6
        const val LINE_MAX = 80
        const val HTML_MAX = 3000
        private val HEX = Regex("^#[0-9a-fA-F]{6}$")
        private val HHMM = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
        private val DATE = Regex("^20[0-9]{2}-[01][0-9]-[0-3][0-9]$")

        private fun clean(s: String?, max: Int) = (s ?: "").replace(Regex("[\\u0000-\\u0008\\u000B-\\u001F]"), "").trim().take(max)

        /** A link the app may open: https:// or one of its own pages (/…). Anything else is dropped. */
        fun safeLink(s: String?): String {
            val v = (s ?: "").trim()
            return if ((v.startsWith("https://", true) || (v.startsWith("/") && !v.startsWith("//"))) && v.length <= 1000 && v.none { it.isWhitespace() }) v else ""
        }

        private fun httpsOnly(s: String?): String = (s ?: "").trim().takeIf { it.startsWith("https://", true) && it.length <= 1000 && it.none { c -> c.isWhitespace() } } ?: ""

        /** Null when the data is not one of ours (or has no title and is not a cancel). */
        fun parse(d: Map<String, String>, fallbackId: String): RichPush? {
            if (d["p_v"] == null) return null
            val cancel = d["p_cancel"] == "1"
            val title = clean(d["p_title"], TITLE_MAX)
            if (title.isEmpty() && !cancel) return null
            val buttons = runCatching {
                val a = JSONArray(d["p_buttons"] ?: "[]")
                (0 until minOf(a.length(), 10)).mapNotNull { i ->
                    val o = a.optJSONObject(i) ?: return@mapNotNull null
                    val t = clean(o.optString("t"), BUTTON_MAX)
                    if (t.isEmpty()) null else t to safeLink(o.optString("u"))
                }.take(BUTTONS_MAX)
            }.getOrDefault(emptyList())
            return RichPush(
                id = clean(d["p_id"], 64).ifEmpty { fallbackId.take(64) },
                title = title,
                body = clean(d["p_body"], BODY_MAX),
                url = safeLink(d["p_url"]),
                layout = d["p_layout"]?.takeIf { it in LAYOUTS } ?: STANDARD,
                image = httpsOnly(d["p_image"]),
                icon = httpsOnly(d["p_icon"]),
                accent = d["p_accent"]?.takeIf { HEX.matches(it) } ?: "",
                badge = clean(d["p_badge"], BADGE_MAX),
                cta = clean(d["p_cta"], BUTTON_MAX),
                lines = (d["p_lines"] ?: "").split('\n').map { clean(it, LINE_MAX) }.filter { it.isNotEmpty() }.take(LINES_MAX),
                until = d["p_until"]?.toLongOrNull() ?: 0,
                progress = d["p_progress"]?.toIntOrNull()?.coerceIn(0, 100) ?: -1,
                buttons = buttons,
                sound = d["p_sound"] != "0",
                quiet = d["p_quiet"] == "1",
                ttlHours = d["p_ttl"]?.toIntOrNull()?.coerceIn(0, 24 * 28) ?: 0,
                group = clean(d["p_group"], 40),
                replace = clean(d["p_replace"], 40),
                cancel = cancel,
                at = d["p_at"]?.toLongOrNull() ?: 0,
                localTime = d["p_local"]?.takeIf { HHMM.matches(it) } ?: "",
                localDate = d["p_date"]?.takeIf { DATE.matches(it) } ?: "",
                surface = d["p_surface"]?.takeIf { it in setOf("push", "inapp", "both") } ?: "push",
                inapp = d["p_inapp"]?.takeIf { it in INAPP } ?: "banner",
                filters = runCatching { d["p_f"]?.let { JSONObject(it) } }.getOrNull(),
                cap = d["p_cap"]?.toIntOrNull()?.coerceIn(0, 50) ?: 0,
                variant = clean(d["p_ab"], 8),
                html = (d["p_html"] ?: "").take(HTML_MAX),
                htmlUrl = httpsOnly(d["p_html_url"]),
                formatted = d["p_fmt"] == "html",
                data = userData(d["p_data"]),
            )
        }
    }
}

/** What this phone knows about itself, for the message's filters. */
data class PushPhone(
    val lang: String,
    val country: String,
    val appVersion: Long,
    val api: Int,
    val daysSinceOpen: Int,
    val daysSinceInstall: Int,
    val tags: Map<String, String>,
    val user: String?,
    val bucket: Int,
)

/** Who may see a message and when (pure, PushSpecTest). */
object PushRules {
    private fun JSONObject.strings(k: String): List<String> = optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it).lowercase() } } ?: emptyList()

    /**
     * True when this phone matches every filter the owner set. Keys: `lang`, `country` (lists, lower case), `minV`,
     * `maxV` (app version code), `minApi`, `maxApi`, `activeDays` (opened in the last N days), `inactiveDays` (not opened
     * for N days or more), `newDays` (installed in the last N days), `tagIs`/`tagNot` ({key: value}), `tagHas`/`tagNo`
     * ([key]), `signedIn` (bool), `bucket` ([from, to] of 0..99, for tests and A/B splits).
     */
    fun matches(f: JSONObject?, p: PushPhone): Boolean {
        if (f == null) return true
        f.strings("lang").takeIf { it.isNotEmpty() }?.let { if (p.lang.lowercase() !in it) return false }
        f.strings("country").takeIf { it.isNotEmpty() }?.let { if (p.country.lowercase() !in it) return false }
        if (f.has("minV") && p.appVersion < f.optLong("minV")) return false
        if (f.has("maxV") && p.appVersion > f.optLong("maxV")) return false
        if (f.has("minApi") && p.api < f.optInt("minApi")) return false
        if (f.has("maxApi") && p.api > f.optInt("maxApi")) return false
        if (f.has("activeDays") && p.daysSinceOpen > f.optInt("activeDays")) return false
        if (f.has("inactiveDays") && p.daysSinceOpen < f.optInt("inactiveDays")) return false
        if (f.has("newDays") && p.daysSinceInstall > f.optInt("newDays")) return false
        f.optJSONObject("tagIs")?.let { o -> o.keys().forEach { k -> if (p.tags[k] != o.optString(k)) return false } }
        f.optJSONObject("tagNot")?.let { o -> o.keys().forEach { k -> if (p.tags[k] == o.optString(k)) return false } }
        f.optJSONArray("tagHas")?.let { a -> for (i in 0 until a.length()) if (p.tags[a.optString(i)].isNullOrEmpty()) return false }
        f.optJSONArray("tagNo")?.let { a -> for (i in 0 until a.length()) if (!p.tags[a.optString(i)].isNullOrEmpty()) return false }
        if (f.has("signedIn") && f.optBoolean("signedIn") != (p.user != null)) return false
        if (!inBucket(f, p)) return false
        return true
    }

    /** The phone's share of a split (A/B): false = the other version is the one for this phone. */
    fun inBucket(f: JSONObject?, p: PushPhone): Boolean {
        val a = f?.optJSONArray("bucket") ?: return true
        return p.bucket in a.optInt(0, 0)..a.optInt(1, 99)
    }

    /**
     * When to show it (epoch ms), or 0 for now. `p_local` is the phone's own clock: "09:00" means 9 in the morning
     * wherever each person is; with no date it is the next 09:00 to come.
     */
    fun showAt(m: RichPush, now: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Long {
        if (m.localTime.isNotEmpty()) {
            val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = now }
            val (h, min) = m.localTime.split(':').map { it.toInt() }
            if (m.localDate.isNotEmpty()) {
                val (y, mo, d) = m.localDate.split('-').map { it.toInt() }
                c.set(y, mo - 1, d)
            }
            c.set(java.util.Calendar.HOUR_OF_DAY, h); c.set(java.util.Calendar.MINUTE, min); c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
            if (m.localDate.isEmpty() && c.timeInMillis <= now) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
            return if (c.timeInMillis <= now + 30_000) 0 else c.timeInMillis
        }
        return if (m.at > now + 30_000) m.at else 0
    }

    /** The daily cap: [shownToday] messages already shown today on this phone. */
    fun underCap(m: RichPush, shownToday: Int): Boolean = m.cap <= 0 || shownToday < m.cap

    /** A countdown that already ended, or a message whose life is over, is not shown. */
    fun stillUseful(m: RichPush, now: Long): Boolean = !(m.layout == "countdown" && m.until in 1..now)
}
