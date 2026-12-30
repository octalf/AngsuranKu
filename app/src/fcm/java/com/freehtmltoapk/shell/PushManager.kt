package com.freehtmltoapk.shell

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Push notifications for the page (FreeApp.push) through Firebase Cloud Messaging, in the push shells only (owner,
 * 2026-11-12: OneSignal removed for its cost). The app owner's own free Firebase project: its values come from the
 * runtime config (`push: {provider: "fcm", projectId, senderId, apiKey, appId}`, read from their google-services.json
 * by the builder). No server keeps device tokens: who gets a message is decided by FCM topics this phone joins.
 *   - every phone: "<package>~all";
 *   - FreeApp.push.login(id): "<package>~user_<id>" (one person, on every phone they sign in on);
 *   - FreeApp.push.addTag(key, value): "<package>~tag_<key>_<value>" (a group: a city, a plan, "cart_open").
 * The package comes first because topics are shared by every app in one Firebase project.
 * The owner sends from Free HTML to APK (or a Supabase trigger) to those topics with the service-account key.
 *
 * Kept from the OneSignal version (lessons from AppMint): Firebase starts after the first page starts loading, never
 * at cold start; no SDK exception may take the app down; the Android 13+ prompt is the shell's own, once, about 3 s
 * after the first page painted; a tap opens its link like a deep link (own pages in the WebView, other websites in
 * the browser, anything else ignored).
 */
class PushManager(private val activity: MainActivity) {

    private val options: FirebaseOptions? by lazy { optionsOf(activity.config.push) }
    private val enabled: Boolean get() = options != null
    private val prefs by lazy { activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    /** SDK calls from the page run here, one at a time, after init finished (never on the bridge or UI thread). */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "fhta-push").apply { isDaemon = true } }
    private val initDone = CountDownLatch(1)
    @Volatile private var started = false
    @Volatile private var ready = false
    @Volatile private var destroyed = false
    private var asked = false
    /** True between onPageFinished and the next onPageStarted: events go out at once, else they wait. */
    private var pageReady = false
    /** fhta:push events waiting for a loaded page (a tap that opens a page is announced to that page). */
    private val waitingEvents = ArrayList<JSONObject>()

    val jsInterface: Any? get() = if (enabled) this else null

    /** The first page started loading: start Firebase now and join this phone's topics (in the background). */
    fun onPageStarted() {
        pageReady = false
        if (started || destroyed || !enabled) return
        started = true
        current = WeakReference(this)
        try {
            val app = activity.applicationContext
            if (FirebaseApp.getApps(app).isEmpty()) FirebaseApp.initializeApp(app, options!!)
            ShellMessaging.channel(app)
            ready = true
            PushInbox.opened(app)
            PushTray.runDue(app) // messages that waited for their time while the app was closed
            worker.execute {
                runCatching { if (!prefs.getBoolean(KEY_OFF, false)) syncTopics() }
                runCatching { PushStats.hello(app, granted() && !prefs.getBoolean(KEY_OFF, false), tags(), prefs.getString(KEY_USER, null) != null) }
            }
        } catch (e: Throwable) {
            android.util.Log.w("FHTA-Push", "Firebase init failed: $e")
        } finally {
            initDone.countDown()
        }
    }

    /** A page finished loading: hand over waiting events; after the first one, plan the one-time prompt. */
    fun onPageFinished() {
        pageReady = true
        flushEvents()
        if (!asked && enabled) { asked = true; main.postDelayed({ askOnce() }, 3000) }
    }

    /**
     * A tapped notification: FCM's own (app in the background: the data rides in the launch intent with
     * "google.message_id") or ours ([ShellMessaging], app in the foreground). Returns its link for the first page
     * (null when there is none, or when a live page handles it now). Each tap is handled once.
     */
    fun pendingClick(intent: Intent?): String? {
        val ev = clickOf(intent) ?: return null
        if (!enabled) return null
        current = WeakReference(this)
        // Stats: a tap on the message is "opened", a tap on one of its buttons "clicked".
        val btn = ev.optInt("button", -1)
        PushStats.report(activity, ev.optString("id"), if (btn >= 0) "clicked" else "opened", btn, ev.optString("variant"))
        PushInbox.markRead(activity, ev.optString("id"))
        val url = ev.optString("url").takeIf { it.isNotEmpty() }
        // onNewIntent with a page already up: handle it like a live tap (open the link, announce it).
        if (started) { onClick(url, ev); return null }
        // onCreate: the link becomes the first page and the event waits until it has loaded.
        synchronized(waitingEvents) { waitingEvents += ev }
        return url
    }

    fun destroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        if (current?.get() === this) current = null
        worker.shutdownNow()
    }

    // ------------------------------------------------------------- events

    private fun queueEvent(ev: JSONObject) {
        if (destroyed) return
        synchronized(waitingEvents) { waitingEvents += ev }
        if (pageReady) flushEvents()
    }

    private fun flushEvents() {
        // Only the app's own pages hear about pushes (another website open inside the app does not).
        if (destroyed || !activity.bridgeAllowed()) return
        val out = synchronized(waitingEvents) { waitingEvents.toList().also { waitingEvents.clear() } }
        out.forEach { activity.dispatchEvent("fhta:push", it) }
    }

    /** Runs on the main thread: the event reaches the page the link opens (or the current page). */
    private fun onClick(url: String?, ev: JSONObject) {
        if (destroyed) return
        synchronized(waitingEvents) { waitingEvents += ev }
        val loading = url != null && activity.openPushLink(url)
        if (!loading && pageReady) flushEvents()
    }

    // ------------------------------------------------------------- topics

    /** The topics this phone should be in, from what the page set (user, tags) plus "all". */
    private fun wantedTopics(): Set<String> {
        val out = linkedSetOf(TOPIC_ALL)
        prefs.getString(KEY_USER, null)?.let { out += userTopic(it) }
        tags().forEach { (k, v) -> if (v.isNotEmpty()) out += tagTopic(k, v) }
        val pkg = activity.packageName
        return out.mapTo(linkedSetOf()) { scoped(pkg, it) }
    }

    /** Joins the wanted topics and leaves the ones this phone was in before and no longer wants. Push thread only. */
    private fun syncTopics() {
        val fm = FirebaseMessaging.getInstance()
        val had = prefs.getStringSet(KEY_TOPICS, emptySet()).orEmpty()
        val want = wantedTopics()
        (had - want).forEach { runCatching { Tasks.await(fm.unsubscribeFromTopic(it), 20, TimeUnit.SECONDS) } }
        (want - had).forEach { Tasks.await(fm.subscribeToTopic(it), 20, TimeUnit.SECONDS) }
        prefs.edit().putStringSet(KEY_TOPICS, want).apply()
    }

    private fun leaveAll() {
        val fm = FirebaseMessaging.getInstance()
        prefs.getStringSet(KEY_TOPICS, emptySet()).orEmpty().forEach { runCatching { Tasks.await(fm.unsubscribeFromTopic(it), 20, TimeUnit.SECONDS) } }
        prefs.edit().putStringSet(KEY_TOPICS, emptySet()).apply()
    }

    private fun tags(): Map<String, String> = runCatching {
        val o = JSONObject(prefs.getString(KEY_TAGS, "{}")!!)
        o.keys().asSequence().associateWith { o.optString(it) }
    }.getOrDefault(emptyMap())

    private fun saveTags(t: Map<String, String>) { prefs.edit().putString(KEY_TAGS, JSONObject(t.filterValues { it.isNotEmpty() }).toString()).apply() }

    /** Saves the change and, unless the person opted out, brings the topics in line. */
    private fun changed() { if (!prefs.getBoolean(KEY_OFF, false)) syncTopics() }

    // ------------------------------------------------------------- permission

    /** Android 13+: ask for notifications once, if nothing else asked already (launch prompt, the page). */
    private fun askOnce() {
        if (destroyed || activity.isFinishing || activity.isDestroyed || Build.VERSION.SDK_INT < 33) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (!activity.hasDeclared(perm) || activity.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return
        if (prefs.getBoolean("asked", false) || perm in activity.askedBefore) return
        // "Ask for permissions at launch" with Notifications asks it on the first launch: never twice.
        if (perm in activity.config.launchPermissions) return
        prefs.edit().putBoolean("asked", true).apply()
        activity.requestRuntime(arrayOf(perm)) { }
    }

    private fun notificationsOn(): Boolean = runCatching {
        (activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).areNotificationsEnabled()
    }.getOrDefault(false)

    private fun granted(): Boolean = notificationsOn() &&
        (Build.VERSION.SDK_INT < 33 || activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** "granted", "denied" (refused for good, or switched off in settings) or "default" (can still ask). */
    private fun permissionState(): String {
        if (granted()) return "granted"
        if (Build.VERSION.SDK_INT < 33) return "denied"
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (!activity.hasDeclared(perm)) return "denied"
        if (activity.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return "denied" // allowed, but turned off in settings
        if (!prefs.getBoolean("asked", false) && perm !in activity.askedBefore) return "default"
        // Asked before: Android shows the dialog again only while it offers a rationale.
        var rationale = false
        val latch = CountDownLatch(1)
        main.post { try { rationale = activity.shouldShowRequestPermissionRationale(perm) } finally { latch.countDown() } }
        latch.await(2, TimeUnit.SECONDS)
        return if (rationale) "default" else "denied"
    }

    /** Asks the shell's own way; [done] gets the result on the main thread. */
    private fun ask(done: (Boolean) -> Unit) {
        if (granted()) return done(true)
        if (Build.VERSION.SDK_INT < 33 || !activity.hasDeclared(Manifest.permission.POST_NOTIFICATIONS)) return done(false)
        prefs.edit().putBoolean("asked", true).apply()
        activity.requestRuntime(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) { ok -> done(ok && notificationsOn()) }
    }

    // ---------------------------------------------------------------- JS side

    private fun reply(id: String, ok: Boolean, data: JSONObject = JSONObject()) =
        activity.dispatchEvent("fhta:pushReply", data.put("id", id).put("ok", ok))

    private fun fail(id: String, error: String) = reply(id, false, JSONObject().put("error", error))

    /** Runs [block] on the push thread once Firebase is up; a page that is not the app's own gets "not_allowed". */
    private fun call(id: String, block: () -> Any?) {
        if (!activity.bridgeAllowed()) return fail(id, "not_allowed")
        try {
            worker.execute {
                if (!initDone.await(15, TimeUnit.SECONDS) || !ready) return@execute fail(id, "unavailable")
                try {
                    reply(id, true, JSONObject().put("value", block() ?: JSONObject.NULL))
                } catch (e: IllegalArgumentException) {
                    fail(id, "invalid")
                } catch (e: Throwable) {
                    reply(id, false, JSONObject().put("error", "error").put("message", e.message ?: e.javaClass.simpleName))
                }
            }
        } catch (e: Throwable) { fail(id, "unavailable") } // executor already shut down
    }

    /**
     * FreeApp.notifyUser(userId, {title, body, url, image, data}): a notification to everyone signed in as userId
     * (FreeApp.push.login) on this app, sent by our server with the key the creator stored in Free HTML to APK
     * (website/worker/lib/notify.js, daily limits by the creator's plan). This phone's own FCM token proves it is
     * an install of the app. Resolves {id}; rejects with err.code not_enabled | rate_limited | not_registered |
     * bad_request | unavailable | offline (err.limit / err.cap for rate_limited).
     */
    @JavascriptInterface fun notifyUser(id: String, json: String?) {
        if (!activity.bridgeAllowed()) return fail(id, "not_allowed")
        try {
            worker.execute {
                if (!initDone.await(15, TimeUnit.SECONDS) || !ready) return@execute fail(id, "unavailable")
                val body = runCatching { JSONObject(json ?: "{}") }.getOrNull() ?: return@execute fail(id, "bad_request")
                val token = runCatching { Tasks.await(FirebaseMessaging.getInstance().token, 20, TimeUnit.SECONDS) }.getOrNull()
                    ?: return@execute fail(id, "unavailable")
                body.put("token", token)
                val (code, text) = try { NotifyUser.post(PushStats.BASE + activity.packageName + "/notify-user", body.toString()) }
                    catch (e: java.io.IOException) { return@execute fail(id, "offline") }
                val r = runCatching { JSONObject(text) }.getOrNull()
                if (code in 200..299 && r?.optBoolean("ok") == true) return@execute reply(id, true, JSONObject().put("value", JSONObject().put("id", r.optString("id"))))
                val out = JSONObject().put("error", r?.optString("code")?.takeIf { it.isNotEmpty() } ?: "unavailable")
                r?.optString("detail")?.takeIf { it.isNotEmpty() }?.let { out.put("message", it) }
                r?.opt("limit")?.let { out.put("limit", it) }; r?.opt("cap")?.let { out.put("cap", it) }
                reply(id, false, out)
            }
        } catch (e: Throwable) { fail(id, "unavailable") } // executor already shut down
    }

    @JavascriptInterface fun login(id: String, externalId: String?) = call(id) {
        prefs.edit().putString(KEY_USER, cleanText(externalId, MAX_ID)).apply(); changed(); true
    }

    /** Signs the person out of their own messages: their user topic and the tags they had go too. */
    @JavascriptInterface fun logout(id: String) = call(id) {
        prefs.edit().remove(KEY_USER).putString(KEY_TAGS, "{}").apply(); changed(); true
    }

    @JavascriptInterface fun addTag(id: String, key: String?, value: String?) = call(id) {
        val t = tags().toMutableMap(); t[cleanText(key, MAX_KEY)] = cleanValue(value)
        require(t.size <= MAX_TAGS); saveTags(t); changed(); true
    }

    @JavascriptInterface fun addTags(id: String, json: String?) = call(id) {
        val o = runCatching { JSONObject(json ?: "") }.getOrNull() ?: throw IllegalArgumentException("tags")
        require(o.length() in 1..MAX_TAGS)
        val t = tags().toMutableMap()
        o.keys().forEach { k -> t[cleanText(k, MAX_KEY)] = cleanValue(o.opt(k)?.takeIf { it != JSONObject.NULL }?.toString()) }
        require(t.size <= MAX_TAGS); saveTags(t); changed(); true
    }

    @JavascriptInterface fun removeTag(id: String, key: String?) = call(id) {
        val t = tags().toMutableMap(); t.remove(cleanText(key, MAX_KEY)); saveTags(t); changed(); true
    }

    /** This phone's FCM token (for a server that sends to one phone), or null. */
    @JavascriptInterface fun getId(id: String) = call(id) {
        if (prefs.getBoolean(KEY_OFF, false)) null else Tasks.await(FirebaseMessaging.getInstance().token, 20, TimeUnit.SECONDS)
    }

    /** Opts this device in again; without the Android permission it asks first (the shell's dialog). */
    @JavascriptInterface fun optIn(id: String) {
        if (!activity.bridgeAllowed()) return fail(id, "not_allowed")
        main.post {
            ask { ok -> if (!ok) reply(id, true, JSONObject().put("value", false)) else call(id) { prefs.edit().putBoolean(KEY_OFF, false).apply(); syncTopics(); true } }
        }
    }

    /** No more messages on this phone until optIn (it leaves every topic). */
    @JavascriptInterface fun optOut(id: String) = call(id) { prefs.edit().putBoolean(KEY_OFF, true).apply(); leaveAll(); true }

    // ---------------------------------------------------------------- inbox and in-app pop-ups

    /** The inbox (newest first) as JSON, for FreeApp.push.inbox(). */
    @JavascriptInterface fun inbox(): String = if (!activity.bridgeAllowed()) "[]" else PushInbox.all(activity).toString()
    @JavascriptInterface fun unread(): Int = if (!activity.bridgeAllowed()) 0 else PushInbox.unread(activity)
    @JavascriptInterface fun markRead(id: String?) { if (activity.bridgeAllowed()) PushInbox.markRead(activity, id?.takeIf { it.isNotEmpty() }) }
    @JavascriptInterface fun removeMessage(id: String?) { if (activity.bridgeAllowed() && !id.isNullOrEmpty()) PushInbox.remove(activity, id) }
    @JavascriptInterface fun clearInbox() { if (activity.bridgeAllowed()) PushInbox.clear(activity) }
    @JavascriptInterface fun overlays(on: Boolean) { if (activity.bridgeAllowed()) PushInbox.setOverlays(activity, on) }

    /** A tap inside an in-app pop-up: count it and open its link like a notification tap. */
    @JavascriptInterface fun overlayTap(id: String?, button: Int, url: String?, variant: String?) {
        if (!activity.bridgeAllowed()) return
        PushStats.report(activity, id.orEmpty(), if (button >= 0) "clicked" else "opened", button, variant.orEmpty())
        PushInbox.markRead(activity, id)
        val link = RichPush.safeLink(url)
        if (link.isNotEmpty()) main.post { if (!destroyed) activity.openPushLink(link) }
    }

    /** Shows [m] over the page now (app open, page loaded, pop-ups allowed). */
    private fun showOverlay(m: RichPush) {
        if (destroyed || !activity.bridgeAllowed() || !PushInbox.overlaysOn(activity)) return
        PushStats.report(activity, m.id, "shown", variant = m.variant)
        activity.webView.evaluateJavascript(OVERLAY + "(" + m.toJson() + ");", null)
    }

    @JavascriptInterface fun permission(): String = if (!activity.bridgeAllowed()) "denied" else permissionState()

    @JavascriptInterface fun request(id: String) {
        if (!activity.bridgeAllowed()) return fail(id, "not_allowed")
        main.post { ask { ok -> reply(id, true, JSONObject().put("value", ok)) } }
    }

    companion object {
        const val PREFS = "fhta_push"
        private const val KEY_TOPICS = "topics"
        private const val KEY_USER = "user"
        private const val KEY_TAGS = "tags"
        private const val KEY_OFF = "off"
        const val TOPIC_ALL = "all"
        /** Marks a notification the shell showed itself ([ShellMessaging]). */
        const val EXTRA_OURS = "fhta_push"
        private const val MAX_ID = 128
        private const val MAX_KEY = 64
        private const val MAX_VALUE = 128
        private const val MAX_TAGS = 50
        private val FIREBASE_APP_ID = Regex("^1:[0-9]{5,20}:android:[0-9a-f]{6,40}$")

        @Volatile private var current: WeakReference<PushManager>? = null

        /** The FCM topic names (letters, digits, `-_.~%` only). The builder's sender uses the same rules. */
        fun topicPart(s: String): String = s.trim().replace(Regex("[^a-zA-Z0-9_.~%-]"), "_").take(100)
        fun userTopic(user: String): String = "user_" + topicPart(user)
        fun tagTopic(key: String, value: String): String = "tag_" + topicPart(key) + "_" + topicPart(value)
        /**
         * Topics belong to the whole Firebase project, not to one app: an owner with two apps in one project would
         * reach both with "all" (found on the phone 2026-11-13). So every topic starts with the app's package.
         */
        fun scoped(pkg: String, topic: String): String = "$pkg~$topic"

        fun optionsOf(cfg: JSONObject?): FirebaseOptions? {
            if (cfg == null || cfg.optString("provider") != "fcm") return null
            val appId = cfg.optString("appId").trim()
            val apiKey = cfg.optString("apiKey").trim()
            val sender = cfg.optString("senderId").trim()
            val project = cfg.optString("projectId").trim()
            if (!FIREBASE_APP_ID.matches(appId) || apiKey.length !in 20..80 || !sender.all { it.isDigit() } || sender.isEmpty() || project.isEmpty()) return null
            return FirebaseOptions.Builder().setApplicationId(appId).setApiKey(apiKey).setGcmSenderId(sender).setProjectId(project).build()
        }

        /** Trimmed, no control characters, 1..[max] characters; anything else is refused. */
        private fun cleanText(s: String?, max: Int): String {
            val v = s?.trim() ?: ""
            require(v.isNotEmpty() && v.length <= max && v.none { it.isISOControl() })
            return v
        }

        private fun cleanValue(s: String?): String {
            val v = s ?: ""
            require(v.length <= MAX_VALUE && v.none { it.isISOControl() })
            return v
        }

        /** A tap's event from its launch intent, or null when the intent is not a notification tap. Consumes it. */
        private fun clickOf(intent: Intent?): JSONObject? {
            val x = intent?.extras ?: return null
            val fcm = x.getString("google.message_id")
            val ours = intent.getBooleanExtra(EXTRA_OURS, false)
            if (fcm == null && !ours) return null
            val data = JSONObject()
            x.keySet().filter { !it.startsWith("google.") && !it.startsWith("gcm.") && it != "from" && it != "collapse_key" && it != EXTRA_OURS && it != PushTray.EXTRA_BUTTON && !it.startsWith(ShellMessaging.X) && !it.startsWith("p_") }
                .forEach { k -> x.getString(k)?.let { data.put(k, it) } }
            val url = (data.optString("url").ifEmpty { data.optString("link") }).trim()
            val ev = JSONObject().put("type", "clicked").put("id", fcm ?: x.getString(ShellMessaging.X_ID).orEmpty())
                .put("title", x.getString(ShellMessaging.X_TITLE).orEmpty()).put("body", x.getString(ShellMessaging.X_BODY).orEmpty())
                .put("data", data).put("url", url.ifEmpty { null } ?: JSONObject.NULL)
                .put("button", x.getInt(PushTray.EXTRA_BUTTON, -1)).put("variant", x.getString(ShellMessaging.X + "ab").orEmpty())
            intent.removeExtra("google.message_id"); intent.removeExtra(EXTRA_OURS)
            return ev
        }

        /** From [PushTray]: an in-app pop-up for the open app (dropped when the app is not on screen). */
        internal fun overlay(m: RichPush) {
            Handler(Looper.getMainLooper()).post { current?.get()?.takeIf { !it.destroyed && it.pageReady }?.showOverlay(m) }
        }

        /**
         * The in-app pop-up: banner (top), modal (centre), sheet (bottom) or full screen. The owner's HTML runs in a
         * sandboxed frame with no access to the app (no scripts reach FreeApp); links inside open through the shell.
         */
        const val OVERLAY = """(function(m){try{
var d=document,old=d.getElementById('fhta-pop');if(old)old.remove();
var acc=m.accent||'#2563EB',k=m.inapp||'banner',P=window.AndroidAppPush;
function tap(i,u){try{P&&P.overlayTap(m.id,i,u||'',m.variant||'')}catch(e){}close();}
function close(){w.remove();}
var w=d.createElement('div');w.id='fhta-pop';w.setAttribute('role','dialog');w.setAttribute('aria-label',m.title||'Message');
var back=k==='modal'||k==='sheet'||k==='full';
w.style.cssText='position:fixed;inset:0;z-index:2147483647;display:flex;justify-content:center;'+(k==='banner'?'align-items:flex-start;pointer-events:none;':k==='sheet'?'align-items:flex-end;':'align-items:center;')+(back?'background:rgba(0,0,0,.45);':'')+'font:15px/1.45 system-ui,sans-serif';
var c=d.createElement('div');
c.style.cssText='pointer-events:auto;position:relative;background:#fff;color:#111;box-shadow:0 12px 40px rgba(0,0,0,.3);overflow:auto;'+(k==='banner'?'margin:calc(10px + env(safe-area-inset-top)) 10px 0;border-radius:16px;width:100%;max-width:520px;padding:14px 48px 14px 16px;border-left:6px solid '+acc:k==='sheet'?'width:100%;max-width:560px;border-radius:22px 22px 0 0;padding:22px 20px calc(20px + env(safe-area-inset-bottom));max-height:85vh':k==='full'?'width:100%;height:100%;padding:calc(56px + env(safe-area-inset-top)) 22px 28px':'width:86%;max-width:420px;border-radius:22px;padding:22px 20px;max-height:85vh');
var x=d.createElement('button');x.textContent='✕';x.setAttribute('aria-label','Close');x.style.cssText='position:absolute;top:'+(k==='full'?'calc(10px + env(safe-area-inset-top))':'6px')+';right:6px;min-width:44px;min-height:44px;border:0;background:transparent;font-size:20px;color:inherit;cursor:pointer';x.onclick=close;
if(m.html||m.htmlUrl){var f=d.createElement('iframe');f.setAttribute('sandbox','allow-popups allow-popups-to-escape-sandbox');f.setAttribute('title',m.title||'Message');
f.style.cssText='border:0;width:100%;'+(k==='full'?'height:calc(100% - 60px)':k==='banner'?'height:120px':'height:60vh');if(m.htmlUrl)f.src=m.htmlUrl;else f.srcdoc='<style>html,body{margin:0}</style>'+m.html;c.appendChild(f);}
else{
if(m.image){var im=d.createElement('img');im.src=m.image;im.alt='';im.style.cssText='display:block;width:100%;max-height:'+(k==='banner'?'0':'220px')+';object-fit:cover;border-radius:14px;margin-bottom:12px';im.onerror=function(){im.remove()};if(k!=='banner')c.appendChild(im);}
if(m.badge){var bd=d.createElement('span');bd.textContent=m.badge;bd.style.cssText='display:inline-block;background:'+acc+';color:#fff;border-radius:99px;padding:2px 10px;font-size:12px;font-weight:700;margin-bottom:6px';c.appendChild(bd);}
var t=d.createElement('div');t.textContent=m.title;t.style.cssText='font-weight:700;font-size:'+(k==='banner'?'15px':'19px')+';margin:2px 0 4px';c.appendChild(t);
var b=d.createElement('div');if(m.formatted){b.innerHTML=String(m.body).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/&lt;(\/?)(b|i|u|br|strong|em)\s*\/?&gt;/gi,'<$1$2>');}else b.textContent=m.body;b.style.cssText='opacity:.8;white-space:pre-line';c.appendChild(b);
(m.lines||[]).forEach(function(l){var li=d.createElement('div');li.textContent='• '+l;li.style.cssText='margin-top:4px';c.appendChild(li);});
var bs=(m.buttons||[]).slice();if(m.cta)bs.unshift({t:m.cta,u:m.url,main:1});
if(bs.length){var r=d.createElement('div');r.style.cssText='display:flex;flex-wrap:wrap;gap:8px;margin-top:14px';
bs.forEach(function(o,i){var e=d.createElement('button');e.textContent=o.t;e.style.cssText='min-height:44px;padding:0 18px;border-radius:22px;font-weight:600;cursor:pointer;'+(i===0?'border:0;background:'+acc+';color:#fff':'border:1px solid '+acc+';background:transparent;color:'+acc);e.onclick=function(ev){ev.stopPropagation();tap(o.main?-1:(m.cta?i-1:i),o.u||m.url)};r.appendChild(e);});c.appendChild(r);}
c.onclick=function(){if(m.url)tap(-1,m.url)};c.style.cursor=m.url?'pointer':'default';}
c.appendChild(x);w.appendChild(c);if(back)w.onclick=function(e){if(e.target===w)close()};
(d.body||d.documentElement).appendChild(w);
if(k==='banner')setTimeout(close,8000);
}catch(e){}})"""

        /** From [ShellMessaging]: a message arrived while the app is open; the live page hears about it. */
        internal fun received(ev: JSONObject) {
            Handler(Looper.getMainLooper()).post { current?.get()?.takeIf { !it.destroyed }?.queueEvent(ev) }
        }

        const val SHIM = """
(function(){
  if (!window.FreeApp || window.FreeApp.push) return;
  var P = window.AndroidAppPush;
  if (!P) {
    // Push shell without valid Firebase values: same API, nothing happens.
    var no = function(v){ return function(){ return Promise.resolve(v); }; };
    window.FreeApp.push = { available: false, login: no(false), logout: no(false), addTag: no(false), addTags: no(false),
      removeTag: no(false), getId: no(null), optIn: no(false), optOut: no(false), request: no(false),
      permission: function(){ return 'denied'; }, on: function(){ return function(){}; },
      inbox: function(){ return []; }, unread: function(){ return 0; }, markRead: function(){}, remove: function(){}, clear: function(){}, overlays: function(){},
      notifyUser: function(){ var e = new Error('Push notifications are not set up in this app'); e.code = 'not_enabled'; return Promise.reject(e); } };
    window.FreeApp.notifyUser = window.FreeApp.push.notifyUser;
    return;
  }
  var n = 0;
  function call(fn){ return new Promise(function(res, rej){
    var id = 'p' + (++n) + Math.random().toString(36).slice(2, 7);
    function h(e){ var d = e.detail; if (!d || d.id !== id) return; window.removeEventListener('fhta:pushReply', h);
      if (d.ok) res(d.value); else { var err = new Error(d.message || d.error); err.code = d.error; if (d.limit) { err.limit = d.limit; err.cap = d.cap; } rej(err); } }
    window.addEventListener('fhta:pushReply', h); fn(id);
  }); }
  function s(v){ return v == null ? '' : String(v); }
  window.FreeApp.push = {
    available: true,
    login: function(externalId){ return call(function(id){ P.login(id, s(externalId)); }); },
    logout: function(){ return call(function(id){ P.logout(id); }); },
    addTag: function(key, value){ return call(function(id){ P.addTag(id, s(key), s(value)); }); },
    addTags: function(tags){ return call(function(id){ P.addTags(id, JSON.stringify(tags || {})); }); },
    removeTag: function(key){ return call(function(id){ P.removeTag(id, s(key)); }); },
    getId: function(){ return call(function(id){ P.getId(id); }); },
    optIn: function(){ return call(function(id){ P.optIn(id); }); },
    optOut: function(){ return call(function(id){ P.optOut(id); }); },
    permission: function(){ return P.permission(); },
    request: function(){ return call(function(id){ P.request(id); }); },
    on: function(cb){ var h = function(e){ cb(e.detail); }; window.addEventListener('fhta:push', h); return function(){ window.removeEventListener('fhta:push', h); }; },
    // The app's inbox: every message, newest first (50 kept), with read state.
    inbox: function(){ try { return JSON.parse(P.inbox()); } catch (e) { return []; } },
    unread: function(){ return P.unread(); },
    markRead: function(id){ P.markRead(s(id)); },
    remove: function(id){ P.removeMessage(s(id)); },
    clear: function(){ P.clearInbox(); },
    // In-app pop-ups (on by default): a page with its own message UI can turn them off.
    overlays: function(on){ P.overlays(on !== false); },
    // One person, from the page, with no server of the creator's own (FreeApp.notifyUser below).
    notifyUser: function(userId, m){ m = m || {}; return call(function(id){ P.notifyUser(id, JSON.stringify({ to: s(userId), title: s(m.title), body: s(m.body), url: s(m.url), image: s(m.image), data: m.data || null })); }); }
  };
  window.FreeApp.notifyUser = window.FreeApp.push.notifyUser;
})();
"""
    }
}
