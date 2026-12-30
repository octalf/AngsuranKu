package com.freehtmltoapk.shell

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Remote update in the installed app (docs/REMOTE_UPDATE.md; server: website/worker/lib/rup.js). The app owner changes
 * the app's web files, banner, maintenance screen, forced update or website address from Free HTML to APK, without a
 * new APK. Better than AppMint's on purpose:
 *  - every update is SIGNED on the owner's phone; this app holds the public key and trusts nothing else;
 *  - files are content-addressed: only files this phone doesn't have are downloaded, each checked against its hash;
 *  - a new version is on TRIAL until its first page loads; a failed load, or two starts that never got that far,
 *    send the app back to the last good version by itself, and that version is never tried again;
 *  - checks at every start (1 min apart), when back on screen (10 min apart), and at once on a silent push ("fhta_update"), so updates arrive in seconds;
 *  - a notices-only change (banner, maintenance, forced update) applies on the next page, no restart.
 * Files the owner protected stay encrypted on the server and on the phone (AssetCipher, the app's own key).
 */
object RemoteUpdate {
    private const val PREFS = "fhta_rup"
    private const val CHECK_EVERY_MS = 10 * 60 * 1000L
    const val START_GAP_MS = 60 * 1000L
    private const val MAX_TRIAL_STARTS = 2
    private val SHA_RE = Regex("^[0-9a-f]{64}$")

    /** A verified update. [files]: path → (sha256, size). */
    class Manifest(
        val text: String, val version: Int, val kind: String, val entry: String,
        val files: Map<String, Pair<String, Long>>, val url: String, val rollout: Int, val notices: JSONObject,
        /** The oldest APK (version code) these files work with; older APKs keep their own files. */
        val minApk: Long = 0,
        /** Download only on Wi-Fi (or another unmetered network). */
        val wifiOnly: Boolean = false,
    )

    // ------------------------------------------------------------------ pure parts (RemoteUpdateTest)

    /** True when [sigB64] (DER) is the signature of [text] by [publicKeyB64] (SPKI, EC P-256). */
    fun verify(publicKeyB64: String, text: String, sigB64: String): Boolean = runCatching {
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(java.util.Base64.getDecoder().decode(publicKeyB64)))
        Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update(text.toByteArray(Charsets.UTF_8)) }
            .verify(java.util.Base64.getDecoder().decode(sigB64))
    }.getOrDefault(false)

    private fun pathOk(p: String) = p.isNotEmpty() && p.length <= 300 && !p.startsWith("/") && '\\' !in p && p.split('/').none { it.isEmpty() || it == "." || it == ".." }

    /** Parses a manifest for [pkg]; null when it is malformed or for another app. */
    fun parse(text: String, pkg: String): Manifest? = runCatching {
        val o = JSONObject(text)
        if (o.optInt("v") != 1 || o.optString("package") != pkg) return null
        val version = o.getInt("version")
        val kind = o.getString("kind")
        if (version < 1 || (kind != "files" && kind != "url" && kind != "shipped")) return null
        val files = LinkedHashMap<String, Pair<String, Long>>()
        o.optJSONObject("files")?.let { f ->
            f.keys().forEach { p ->
                val a = f.getJSONArray(p)
                val sha = a.getString(0)
                if (!pathOk(p) || !SHA_RE.matches(sha)) return null
                files[p] = sha to a.getLong(1)
            }
        }
        val entry = o.optString("entry")
        if (kind == "files" && (files.isEmpty() || entry !in files)) return null
        val url = o.optString("url")
        if (kind == "url" && !url.startsWith("https://")) return null
        Manifest(text, version, kind, entry, files, url, o.optInt("rollout", 100).coerceIn(1, 100), o.optJSONObject("notices") ?: JSONObject(),
            o.optLong("minApk", 0), o.optBoolean("wifiOnly", false))
    }.getOrNull()

    /** Whether this phone is in a gradual release of [rollout]%: its own stable number 0..99 below the cut. */
    fun inRollout(bucket: Int, rollout: Int): Boolean = bucket < rollout

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { s -> val b = ByteArray(65536); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ state

    private fun prefs(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun dir(c: Context) = File(c.applicationContext.filesDir, "fhta_rup")
    private fun blob(c: Context, sha: String) = File(dir(c), "b/$sha")
    private fun manifestFile(c: Context, v: Int) = File(dir(c), "m/$v.json")

    @Volatile private var started = false
    @Volatile private var active: Manifest? = null
    @Volatile private var activeLoaded = false

    private fun load(c: Context, v: Int, pkg: String): Manifest? =
        if (v <= 0) null else runCatching { parse(manifestFile(c, v).readText(), pkg) }.getOrNull()

    /** The update in use (null = the files inside the APK). */
    fun active(c: Context): Manifest? {
        if (!activeLoaded) synchronized(this) {
            if (!activeLoaded) { active = load(c, prefs(c).getInt("active", 0), c.packageName); activeLoaded = true }
        }
        return active
    }

    /**
     * Once per process, before the config is used: a downloaded update becomes the one in use (on trial), and an
     * update that never managed to start goes back to the last good one. [update] is the APK's `update` block.
     */
    fun startUp(c: Context, update: JSONObject?) {
        if (started || update == null) return
        synchronized(this) {
            if (started) return
            started = true
            val p = prefs(c)
            val e = p.edit()
            // A new APK (a Play update) wins: its own files are newer than any update this phone had.
            val apk = versionCode(c)
            if (p.getLong("apk", -1L) != apk) {
                e.putLong("apk", apk).putInt("active", 0).putInt("good", 0).putInt("pending", 0).putInt("trial", 0).putInt("trialStarts", 0)
                    .putInt("base", update.optInt("baseVersion", 0)).putLong("lastCheck", 0).commit()
                activeLoaded = false
                return
            }
            val trial = p.getInt("trial", 0)
            if (trial > 0) {
                val starts = p.getInt("trialStarts", 0) + 1
                if (starts > MAX_TRIAL_STARTS) { rollBack(c, p, e, trial); e.apply() ; activeLoaded = false; return }
                e.putInt("trialStarts", starts)
            }
            val pending = p.getInt("pending", 0)
            val blocked = p.getStringSet("blocked", emptySet()).orEmpty()
            if (pending > 0 && pending.toString() !in blocked && load(c, pending, c.packageName) != null && p.getInt("trial", 0) == 0) {
                e.putInt("active", pending).putInt("trial", pending).putInt("trialStarts", 1).putInt("pending", 0)
            }
            e.apply()
            activeLoaded = false
        }
    }

    private fun rollBack(c: Context, p: SharedPreferences, e: SharedPreferences.Editor, bad: Int) {
        val blocked = p.getStringSet("blocked", emptySet()).orEmpty() + bad.toString()
        e.putStringSet("blocked", blocked).putInt("active", p.getInt("good", 0)).putInt("trial", 0).putInt("trialStarts", 0).putInt("pending", 0)
        report(c, bad, "rolledback")
    }

    /** The first page of the app loaded fine: a version on trial is now the good one. */
    fun pageOk(c: Context) {
        val p = prefs(c)
        val trial = p.getInt("trial", 0)
        if (trial <= 0) return
        p.edit().putInt("good", trial).putInt("trial", 0).putInt("trialStarts", 0).apply()
        report(c, trial, "applied")
        cleanUp(c)
    }

    /** The app's own page failed to load while a version is on trial: go back now. True = reload the home page. */
    fun pageFailed(c: Context): Boolean {
        val p = prefs(c)
        val trial = p.getInt("trial", 0)
        if (trial <= 0) return false
        val e = p.edit(); rollBack(c, p, e, trial); e.commit()
        synchronized(this) { activeLoaded = false }
        return true
    }

    /** Patches the APK's config with the update in use: a new website address for a website app. */
    fun patchConfig(c: Context, json: JSONObject): JSONObject {
        val update = json.optJSONObject("update") ?: return json
        startUp(c, update)
        val m = active(c) ?: return json
        if (m.kind == "url" && json.optString("mode") == "url") json.put("url", m.url)
        return json
    }

    /** A file of the update in use (path inside www/), decrypted when protected; null = not part of the update. */
    fun open(c: Context, path: String, key: ByteArray?): InputStream? {
        val m = active(c) ?: return null
        val (sha, _) = m.files[path] ?: return null
        val f = blob(c, sha)
        if (!f.isFile) return null
        val s = java.io.BufferedInputStream(FileInputStream(f))
        s.mark(8)
        val head = ByteArray(5)
        val n = s.read(head)
        s.reset()
        return if (key != null && com.freehtmltoapk.shell.protect.AssetCipher.isProtected(head, n)) com.freehtmltoapk.shell.protect.AssetCipher.open(s, key) else s
    }

    /**
     * The key of protected update files: one fixed key per app (not the APK's per-build key, so an update works on
     * every installed build), stored in the encrypted config as two masked shares like the APK's own.
     */
    fun contentKey(update: JSONObject?, pkg: String): ByteArray? =
        update?.let { com.freehtmltoapk.shell.protect.AssetCipher.key(it.optString("k1"), it.optString("k2"), pkg) }

    /** True when the update in use replaces the APK's web files. */
    fun replacesFiles(c: Context): Boolean = active(c)?.kind == "files"

    // ------------------------------------------------------------------ checking and downloading (background)

    private fun base(update: JSONObject) = update.optString("base", "https://freehtmltoapk.com/rup/").let { if (it.endsWith("/")) it else "$it/" }

    private fun get(url: String, max: Long): ByteArray? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 15_000; conn.readTimeout = 30_000
            if (conn.responseCode != 200) return null
            conn.inputStream.use { s ->
                val out = java.io.ByteArrayOutputStream(); val b = ByteArray(65536); var total = 0L
                while (true) { val n = s.read(b); if (n < 0) break; total += n; if (total > max) return null; out.write(b, 0, n) }
                out.toByteArray()
            }
        } catch (e: Exception) { null } finally { conn.disconnect() }
    }

    /**
     * Looks for a newer update now when [force], else at most every [gapMs] (start: 1 min, back on screen: 10 min).
     * The answer is edge-cached for 60 s, so this is cheap. Runs on its own thread; never throws.
     */
    fun checkSoon(c: Context, update: JSONObject?, force: Boolean = false, gapMs: Long = CHECK_EVERY_MS) {
        if (update == null) return
        val app = c.applicationContext
        val p = prefs(app)
        if (!force && System.currentTimeMillis() - p.getLong("lastCheck", 0) < gapMs) return
        p.edit().putLong("lastCheck", System.currentTimeMillis()).apply()
        Thread { runCatching { check(app, update) } }.start()
    }

    @Synchronized private fun check(c: Context, update: JSONObject) {
        val pub = update.optString("publicKey")
        if (pub.isEmpty()) return
        val raw = get(base(update) + c.packageName + "/current.json", 600_000) ?: return
        val env = JSONObject(String(raw, Charsets.UTF_8))
        val text = env.optString("manifest")
        if (!verify(pub, text, env.optString("sig"))) return
        val m = parse(text, c.packageName) ?: return
        val p = prefs(c)
        val known = maxOf(p.getInt("active", 0), p.getInt("pending", 0), p.getInt("trial", 0), p.getInt("base", update.optInt("baseVersion", 0)))
        if (m.version <= known || m.version.toString() in p.getStringSet("blocked", emptySet()).orEmpty()) return
        val bucket = p.getInt("bucket", -1).takeIf { it >= 0 } ?: (0 until 100).random().also { p.edit().putInt("bucket", it).apply() }
        if (!inRollout(bucket, m.rollout)) return
        if (m.minApk > versionCode(c)) return // these files need a newer APK; a force-update notice can ask for it
        if (m.wifiOnly && metered(c)) { p.edit().putLong("lastCheck", 0).apply(); return } // try again on Wi-Fi
        // Download only the files this phone does not have yet, each checked against its hash.
        File(dir(c), "b").mkdirs(); File(dir(c), "m").mkdirs()
        for ((_, f) in m.files) {
            val (sha, size) = f
            val target = blob(c, sha)
            if (target.isFile && target.length() == size) continue
            val bytes = get(base(update) + c.packageName + "/b/" + sha, size + 1) ?: return
            val tmp = File(target.parentFile, "$sha.part")
            tmp.writeBytes(bytes)
            if (sha256(tmp) != sha) { tmp.delete(); return }
            if (!tmp.renameTo(target)) { tmp.delete(); return }
        }
        manifestFile(c, m.version).writeText(text)
        val current = active(c)
        val sameFiles = current != null && current.kind == m.kind && current.files == m.files && current.url == m.url
        if (m.kind == "shipped") {
            // "Back to the app's own files": nothing to try out, the APK's files are known to work.
            p.edit().putInt("active", 0).putInt("good", 0).putInt("pending", 0).putInt("trial", 0).putInt("base", m.version).apply()
            synchronized(this) { activeLoaded = false }
            report(c, m.version, "applied")
            cleanUp(c)
            return
        }
        if (sameFiles) {
            // Only the notices changed: in use at once (next page), nothing to try out.
            p.edit().putInt("active", m.version).putInt("good", m.version).putInt("pending", 0).apply()
            synchronized(this) { activeLoaded = false }
            report(c, m.version, "applied")
        } else {
            p.edit().putInt("pending", m.version).apply()
        }
    }

    /** Deletes files no kept version (active, good, pending) uses. */
    private fun cleanUp(c: Context) = runCatching {
        val p = prefs(c)
        val keep = listOf(p.getInt("active", 0), p.getInt("good", 0), p.getInt("pending", 0)).filter { it > 0 }.toSet()
        val used = HashSet<String>()
        keep.forEach { v -> load(c, v, c.packageName)?.files?.values?.forEach { used += it.first } }
        File(dir(c), "m").listFiles()?.forEach { f -> if (f.nameWithoutExtension.toIntOrNull() !in keep) f.delete() }
        File(dir(c), "b").listFiles()?.forEach { f -> if (f.name !in used) f.delete() }
    }

    /** Tells the server how many phones took a version (no personal data). */
    private fun report(c: Context, version: Int, event: String) {
        val update = ShellConfig.load(c).update ?: return
        Thread {
            runCatching {
                val conn = URL(base(update) + c.packageName + "/seen").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 10_000; conn.readTimeout = 10_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(JSONObject().put("version", version).put("event", event).toString().toByteArray()) }
                conn.responseCode; conn.disconnect()
            }
        }.start()
    }

    // ------------------------------------------------------------------ notices

    private fun metered(c: Context): Boolean = runCatching {
        (c.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered
    }.getOrDefault(true)

    /** The installed app's own version code. */
    private fun versionCode(c: Context): Long = runCatching {
        val i = c.packageManager.getPackageInfo(c.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= 28) i.longVersionCode else @Suppress("DEPRECATION") i.versionCode.toLong()
    }.getOrDefault(Long.MAX_VALUE)

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /**
     * A full-screen page instead of the app: the maintenance screen, or "please update" when this APK is older than
     * the owner allows. Null when the app opens normally. [bg]/[fg]/[accent] are the app's colours.
     */
    fun blockingPage(c: Context, bg: String, fg: String, accent: String): String? {
        val n = active(c)?.notices ?: return null
        val force = n.optJSONObject("force")
        // The owner's own maintenance page (HTML): shown as it is, with a "Try again" link they may include.
        val mtHtml = n.optJSONObject("maintenance")?.takeIf { it.optBoolean("on", true) }?.optString("html").orEmpty()
        if ((force == null || versionCode(c) >= force.optLong("below", 0)) && mtHtml.isNotBlank()) return mtHtml
        val (icon, title, text, button) = when {
            force != null && versionCode(c) < force.optLong("below", 0) -> {
                val url = force.optString("url").ifEmpty { "https://play.google.com/store/apps/details?id=" + c.packageName }
                listOf("⬆️", force.optString("title").ifEmpty { "Please update the app" }, force.optString("text").ifEmpty { "A new version is ready. Update to keep using the app." },
                    "<a class=\"b\" href=\"${esc(url)}\">${esc(force.optString("button").ifEmpty { "Update" })}</a>")
            }
            n.optJSONObject("maintenance")?.optBoolean("on", true) == true && n.optJSONObject("maintenance")?.optString("title").orEmpty().isNotEmpty() -> {
                val mt = n.getJSONObject("maintenance")
                val img = mt.optString("image").takeIf { it.startsWith("https://") }
                listOf(if (img != null) "<img src=\"${esc(img)}\" alt=\"\" style=\"max-width:100%;max-height:170px;border-radius:16px\">" else "🛠️",
                    mt.optString("title"), mt.optString("text"), "<a class=\"b\" href=\"${ShellConfig.ASSET_ORIGIN}/__fhta_retry\">Try again</a>")
            }
            else -> return null
        }
        return "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>${esc(title)}</title>" +
            "<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:$bg;color:$fg;font-family:system-ui,sans-serif;text-align:center}" +
            ".c{padding:32px;max-width:340px}.i{font-size:60px}h1{font-size:22px;margin:12px 0 8px}p{opacity:.75;font-size:15px;line-height:1.5;margin:0 0 28px;white-space:pre-line}" +
            ".b{display:inline-block;background:$accent;color:#fff;border-radius:26px;padding:13px 34px;text-decoration:none;font-weight:600}</style></head>" +
            "<body><div class=\"c\"><div class=\"i\">$icon</div><h1>${esc(title)}</h1><p>${esc(text)}</p>$button</div></body></html>"
    }

    /** "Try again" on the maintenance screen: checks right away (blocking, up to ~20 s) and says whether it is over. */
    fun retryNow(c: Context, update: JSONObject?): Boolean {
        if (update != null) runCatching { check(c.applicationContext, update) }
        return active(c)?.notices?.optJSONObject("maintenance")?.optBoolean("on", true) != true
    }

    /** The banner as a script for the app's own pages (dismissed per version), or null. */
    fun bannerScript(c: Context): String? {
        val m = active(c) ?: return null
        val b = m.notices.optJSONObject("banner") ?: return null
        val text = b.optString("text").take(140)
        val html = b.optString("html").take(20000)
        if (text.isEmpty() && html.isBlank()) return null
        val until = b.optLong("until", 0)
        if (until > 0 && System.currentTimeMillis() > until) return null
        val o = JSONObject().put("t", text).put("l", b.optString("link")).put("bg", b.optString("bg").ifEmpty { "#1F2937" })
            .put("fg", b.optString("fg").ifEmpty { "#FFFFFF" }).put("k", "fhta_banner_" + m.version)
            .put("i", b.optString("image").takeIf { it.startsWith("https://") } ?: "").put("h", html).put("p", if (b.optString("pos") == "top") "top" else "bottom")
        return """(function(d){try{if(localStorage.getItem(d.k)||document.getElementById('fhta-banner'))return;}catch(e){}
var b=document.createElement('div');b.id='fhta-banner';b.setAttribute('role','status');
if(d.h){b.style.cssText='all:initial;box-sizing:border-box;display:block;position:fixed;left:12px;right:12px;'+(d.p==='top'?'top:calc(12px + env(safe-area-inset-top))':'bottom:calc(12px + env(safe-area-inset-bottom))')+';z-index:2147483646;border-radius:16px;overflow:hidden;box-shadow:0 8px 24px rgba(0,0,0,.25);background:'+d.bg;
var f=document.createElement('iframe');f.setAttribute('sandbox','allow-popups allow-popups-to-escape-sandbox');f.setAttribute('title','Message');f.style.cssText='all:unset;display:block;border:0;width:100%;height:96px';f.srcdoc='<style>html,body{margin:0}</style>'+d.h;b.appendChild(f);
var c=document.createElement('button');c.textContent='✕';c.setAttribute('aria-label','Close');c.style.cssText='all:unset;box-sizing:border-box;display:flex;align-items:center;justify-content:center;position:absolute;top:2px;right:2px;background:rgba(0,0,0,.35);color:#fff;border-radius:22px;width:44px;height:44px;font:18px/1 system-ui,sans-serif;cursor:pointer';
c.onclick=function(){b.remove();try{localStorage.setItem(d.k,'1')}catch(e){}};b.appendChild(c);(document.body||document.documentElement).appendChild(b);return;}
b.style.cssText='all:initial;box-sizing:border-box;position:fixed;left:12px;right:12px;'+(d.p==='top'?'top:calc(12px + env(safe-area-inset-top))':'bottom:calc(12px + env(safe-area-inset-bottom))')+';z-index:2147483646;display:flex;align-items:center;gap:10px;padding:12px 14px;border-radius:16px;box-shadow:0 8px 24px rgba(0,0,0,.25);font:500 14px/1.4 system-ui,sans-serif;background:'+d.bg+';color:'+d.fg;
var t=document.createElement(d.l?'a':'span');t.textContent=d.t;t.style.cssText='all:unset;flex:1;min-width:0;color:inherit;font:inherit;text-decoration:none;overflow-wrap:anywhere'+(d.l?';cursor:pointer':'');if(d.l)t.href=d.l;
if(d.i){var im=document.createElement('img');im.src=d.i;im.alt='';im.style.cssText='all:unset;display:block;flex:none;width:44px;height:44px;border-radius:10px;object-fit:cover';im.onerror=function(){im.remove()};b.appendChild(im);}
var x=document.createElement('button');x.textContent='✕';x.setAttribute('aria-label','Close');x.style.cssText='all:unset;box-sizing:border-box;flex:none;display:flex;align-items:center;justify-content:center;width:44px;height:44px;font:18px/1 system-ui,sans-serif;color:inherit;cursor:pointer';
x.onclick=function(){b.remove();try{localStorage.setItem(d.k,'1')}catch(e){}};b.appendChild(t);b.appendChild(x);(document.body||document.documentElement).appendChild(b);})(""" + o + ");"
    }
}
