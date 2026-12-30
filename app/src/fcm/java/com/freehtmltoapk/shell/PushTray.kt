package com.freehtmltoapk.shell

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Build
import android.widget.RemoteViews
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Draws rich push messages ([RichPush]) in the notification tray: 8 layouts (standard, image, banner, promo, list,
 * countdown, progress, minimal), up to 3 buttons, a picture, a round icon, the owner's colour, sound or silent,
 * heads-up or quiet, auto-dismiss, grouping, "replace the older one", cancel, show-later (each phone's own clock),
 * filters and a daily cap checked on the phone. Every message also lands in the app's inbox ([PushInbox]).
 */
object PushTray {
    const val CH_LOUD = "fhta_push_high"   // sound + heads-up
    const val CH_NORMAL = "fhta_push"      // sound, no heads-up (quiet)
    const val CH_SILENT = "fhta_push_silent"
    const val EXTRA_BUTTON = "fhta_btn"
    private const val IMAGE_MAX = 2 * 1024 * 1024

    fun channels(c: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH_LOUD) == null) nm.createNotificationChannel(NotificationChannel(CH_LOUD, "Important", NotificationManager.IMPORTANCE_HIGH))
        if (nm.getNotificationChannel(CH_NORMAL) == null) nm.createNotificationChannel(NotificationChannel(CH_NORMAL, "Notifications", NotificationManager.IMPORTANCE_DEFAULT))
        if (nm.getNotificationChannel(CH_SILENT) == null) nm.createNotificationChannel(NotificationChannel(CH_SILENT, "Silent", NotificationManager.IMPORTANCE_LOW).apply { setSound(null, null) })
    }

    private fun phone(c: Context): PushPhone {
        val p = c.getSharedPreferences(PushManager.PREFS, Context.MODE_PRIVATE)
        val tags = runCatching { val o = org.json.JSONObject(p.getString("tags", "{}")!!); o.keys().asSequence().associateWith { o.optString(it) } }.getOrDefault(emptyMap())
        val v = runCatching {
            val i = c.packageManager.getPackageInfo(c.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
        }.getOrDefault(0L)
        return PushPhone(Locale.getDefault().language, Locale.getDefault().country, v, Build.VERSION.SDK_INT,
            PushInbox.daysSinceOpen(c), PushInbox.daysSinceInstall(c), tags, p.getString("user", null), PushInbox.bucket(c))
    }

    /**
     * A message arrived (or its time came). Applies cancel, schedule, filters and the cap, then shows it.
     * Blocking (downloads the picture): call it on a background thread, as FCM's service does.
     */
    fun handle(c: Context, data: Map<String, String>, fallbackId: String, fromAlarm: Boolean = false) {
        val m = RichPush.parse(data, fallbackId) ?: return
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (m.cancel) {
            runCatching { nm.cancel(m.tag, 0); nm.cancel(m.id, 0) }
            PushInbox.unschedule(c, m.id); PushInbox.remove(c, m.id); PushInbox.remove(c, m.tag)
            PushManager.received(org.json.JSONObject().put("type", "cancelled").put("id", m.id))
            return
        }
        val now = System.currentTimeMillis()
        // An A/B test sends both versions to every phone; the other half is silently dropped, so "received" counts
        // each phone once (found on the phone 2026-11-13: "Got it 2" from one phone).
        if (m.variant.isNotEmpty() && !PushRules.inBucket(m.filters, phone(c))) return
        if (!fromAlarm) {
            PushStats.report(c, m.id, "received", variant = m.variant)
            val at = PushRules.showAt(m, now)
            if (at > 0) { PushInbox.schedule(c, data, at); armAlarm(c); return }
        }
        if (!PushRules.matches(m.filters, phone(c))) { PushStats.report(c, m.id, "filtered", variant = m.variant); return }
        if (!PushRules.underCap(m, PushInbox.shownToday(c)) || !PushRules.stillUseful(m, now)) { PushStats.report(c, m.id, "capped", variant = m.variant); return }
        PushInbox.add(c, m, now)
        PushInbox.countShown(c, now)
        val event = org.json.JSONObject().put("type", "received").put("id", m.id).put("title", m.title).put("body", m.body)
            .put("url", m.url.ifEmpty { null } ?: org.json.JSONObject.NULL).put("message", m.toJson())
        PushManager.received(event)
        if (m.showsInApp) PushManager.overlay(m)
        if (!m.showsInTray) return
        if (!nm.areNotificationsEnabled()) { PushStats.report(c, m.id, "blocked", variant = m.variant); return }
        runCatching { nm.notify(m.tag, 0, build(c, m)) }.onSuccess { PushStats.report(c, m.id, "shown", variant = m.variant) }
        if (m.group.isNotEmpty()) runCatching { nm.notify("g_" + m.group, 0, summary(c, m)) }
    }

    private fun armAlarm(c: Context) {
        val at = PushInbox.nextDue(c).takeIf { it > 0 } ?: return
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = PendingIntent.getBroadcast(c, 7201, Intent(c, PushAlarm::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // Inexact on purpose (no exact-alarm permission): Android may shift it by a few minutes to save battery.
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
    }

    /** Called by the alarm and at every app start: shows what is due and arms the next one. */
    fun runDue(c: Context) {
        val due = PushInbox.takeDue(c)
        if (due.isNotEmpty()) Thread { due.forEach { runCatching { handle(c, it, it["p_id"] ?: "", fromAlarm = true) } } }.start()
        armAlarm(c)
    }

    // ------------------------------------------------------------------ drawing

    private fun html(s: String): CharSequence = runCatching {
        if (Build.VERSION.SDK_INT >= 24) android.text.Html.fromHtml(s, android.text.Html.FROM_HTML_MODE_COMPACT) else @Suppress("DEPRECATION") android.text.Html.fromHtml(s)
    }.getOrDefault(s)

    private fun color(hex: String, fallback: Int) = runCatching { Color.parseColor(hex) }.getOrDefault(fallback)

    private fun fetch(url: String, maxWidth: Int): Bitmap? = runCatching {
        if (url.isEmpty()) return null
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000; conn.readTimeout = 10_000; conn.instanceFollowRedirects = true
        if (conn.responseCode != 200 || conn.contentLength > IMAGE_MAX) { conn.disconnect(); return null }
        val bytes = conn.inputStream.use { s ->
            val out = java.io.ByteArrayOutputStream(); val b = ByteArray(32768); var t = 0
            while (true) { val n = s.read(b); if (n < 0) break; t += n; if (t > IMAGE_MAX) return null; out.write(b, 0, n) }
            out.toByteArray()
        }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (o.outWidth / sample > maxWidth * 2) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun open(c: Context, m: RichPush, url: String, button: Int): PendingIntent {
        val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PushManager.EXTRA_OURS, true).putExtra(ShellMessaging.X_ID, m.id).putExtra(ShellMessaging.X_TITLE, m.title)
            .putExtra(ShellMessaging.X_BODY, m.body).putExtra(ShellMessaging.X + "ab", m.variant).putExtra(EXTRA_BUTTON, button)
            .putExtra(ShellMessaging.X + "tag", m.tag)
        if (url.isNotEmpty()) i.putExtra("url", url)
        return PendingIntent.getActivity(c, (m.tag + "#" + button).hashCode(), i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun smallIcon(c: Context) = c.resources.getIdentifier("ic_stat_notify", "drawable", c.packageName).takeIf { it != 0 } ?: c.applicationInfo.icon

    private fun channelOf(m: RichPush) = when {
        m.layout == "minimal" || !m.sound -> CH_SILENT
        m.quiet -> CH_NORMAL
        else -> CH_LOUD
    }

    fun build(c: Context, m: RichPush): Notification {
        channels(c)
        val accent = color(m.accent, 0)
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, channelOf(m)) else Notification.Builder(c)
        // "Formatted" messages: simple HTML in the tray (bold, italic, colour, line breaks); Android draws no more.
        val title: CharSequence = if (m.formatted) html(m.title) else m.title
        val body: CharSequence = if (m.formatted) html(m.body) else m.body
        b.setSmallIcon(smallIcon(c)).setContentTitle(title).setContentText(body).setAutoCancel(true)
            .setContentIntent(open(c, m, m.url, -1)).setShowWhen(true)
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION") b.setPriority(when (channelOf(m)) { CH_LOUD -> Notification.PRIORITY_HIGH; CH_SILENT -> Notification.PRIORITY_LOW; else -> Notification.PRIORITY_DEFAULT })
            if (m.sound && m.layout != "minimal") @Suppress("DEPRECATION") b.setDefaults(Notification.DEFAULT_SOUND)
        }
        if (accent != 0) b.setColor(accent)
        fetch(m.icon, 256)?.let { b.setLargeIcon(it) }
        if (m.ttlHours > 0 && Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(m.ttlHours * 3_600_000L)
        if (m.group.isNotEmpty()) b.setGroup("fhta_" + m.group)
        when (m.layout) {
            "image" -> {
                val pic = fetch(m.image, 1024)
                if (pic != null) b.setStyle(Notification.BigPictureStyle().bigPicture(pic).setSummaryText(body)).setLargeIcon(pic)
                else b.setStyle(Notification.BigTextStyle().bigText(body))
            }
            "list" -> b.setStyle(Notification.InboxStyle().also { s -> m.lines.forEach { s.addLine(it) }; if (m.body.isNotEmpty()) s.setSummaryText(m.body) })
            "countdown" -> {
                b.setStyle(Notification.BigTextStyle().bigText(body))
                if (m.until > System.currentTimeMillis()) {
                    b.setWhen(m.until).setUsesChronometer(true).setShowWhen(true)
                    if (Build.VERSION.SDK_INT >= 24) b.setChronometerCountDown(true)
                    if (Build.VERSION.SDK_INT >= 26) b.setTimeoutAfter(m.until - System.currentTimeMillis())
                }
            }
            "progress" -> { b.setStyle(Notification.BigTextStyle().bigText(body)); b.setProgress(100, m.progress.coerceAtLeast(0), false) }
            "banner", "promo" -> {
                val bg = if (accent != 0) accent else Color.parseColor("#2563EB")
                val fg = if (Color.red(bg) * 0.299 + Color.green(bg) * 0.587 + Color.blue(bg) * 0.114 > 160) Color.BLACK else Color.WHITE
                val rv = RemoteViews(c.packageName, R.layout.fhta_push_card)
                rv.setInt(R.id.fhta_card, "setBackgroundColor", bg)
                rv.setTextViewText(R.id.fhta_card_title, title); rv.setTextColor(R.id.fhta_card_title, fg)
                rv.setTextViewText(R.id.fhta_card_body, body); rv.setTextColor(R.id.fhta_card_body, fg)
                if (m.layout == "promo" && m.badge.isNotEmpty()) {
                    rv.setViewVisibility(R.id.fhta_card_badge, android.view.View.VISIBLE); rv.setTextViewText(R.id.fhta_card_badge, m.badge)
                    rv.setTextColor(R.id.fhta_card_badge, bg); rv.setInt(R.id.fhta_card_badge, "setBackgroundColor", fg)
                }
                if (m.layout == "promo" && m.cta.isNotEmpty()) {
                    rv.setViewVisibility(R.id.fhta_card_cta, android.view.View.VISIBLE); rv.setTextViewText(R.id.fhta_card_cta, m.cta)
                    rv.setTextColor(R.id.fhta_card_cta, bg); rv.setInt(R.id.fhta_card_cta, "setBackgroundColor", fg)
                    rv.setOnClickPendingIntent(R.id.fhta_card_cta, open(c, m, m.url, -1))
                }
                val pic = fetch(m.image, 1024)
                if (pic != null) { rv.setViewVisibility(R.id.fhta_card_image, android.view.View.VISIBLE); rv.setImageViewBitmap(R.id.fhta_card_image, pic) }
                // Folded: badge + title on one line and the message, so nothing is cut (found on the phone 2026-11-13).
                val small = RemoteViews(c.packageName, R.layout.fhta_push_card_small)
                small.setInt(R.id.fhta_small, "setBackgroundColor", bg)
                small.setTextViewText(R.id.fhta_small_title, title); small.setTextColor(R.id.fhta_small_title, fg)
                small.setTextViewText(R.id.fhta_small_body, body); small.setTextColor(R.id.fhta_small_body, fg)
                if (m.layout == "promo" && m.badge.isNotEmpty()) {
                    small.setViewVisibility(R.id.fhta_small_badge, android.view.View.VISIBLE); small.setTextViewText(R.id.fhta_small_badge, m.badge)
                    small.setTextColor(R.id.fhta_small_badge, bg); small.setInt(R.id.fhta_small_badge, "setBackgroundColor", fg)
                }
                b.setStyle(Notification.DecoratedCustomViewStyle()).setCustomContentView(small).setCustomBigContentView(rv)
            }
            else -> b.setStyle(Notification.BigTextStyle().bigText(body))
        }
        m.buttons.forEachIndexed { i, (label, url) ->
            @Suppress("DEPRECATION") b.addAction(0, label, open(c, m, url.ifEmpty { m.url }, i))
        }
        return b.build()
    }

    private fun summary(c: Context, m: RichPush): Notification {
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, channelOf(m).let { if (it == CH_LOUD) CH_NORMAL else it }) else Notification.Builder(c)
        return b.setSmallIcon(smallIcon(c)).setGroup("fhta_" + m.group).setGroupSummary(true).setAutoCancel(true)
            .setContentTitle(m.group).setStyle(Notification.InboxStyle().setSummaryText(m.group)).build()
    }
}

/** The alarm for messages that wait for their time ("show at 9:00 on each phone"). */
class PushAlarm : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        val r = goAsync()
        Thread { try { runCatching { PushInbox.takeDue(app).forEach { PushTray.handle(app, it, it["p_id"] ?: "", fromAlarm = true) } } } finally { PushTray.runDue(app); r.finish() } }.start()
    }
}
