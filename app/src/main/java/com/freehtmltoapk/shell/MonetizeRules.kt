package com.freehtmltoapk.shell

import android.content.Context
import android.os.SystemClock
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure decision logic for every full-screen placement of the no-code monetize rules (interstitial, rewarded
 * interstitial, app open), kept free of Android so it can be unit-tested. Google Play policy: never at launch,
 * never twice without the user doing something in between, a cooldown per placement and a global gap between
 * any two full-screen ads, and a daily cap per placement. [clock] is a monotonic ms clock, [today] the UTC day.
 */
class PlacementGate(
    private val clock: () -> Long,
    private val today: () -> String,
    /** Persisted daily counts: "day" → {placementId → count}. */
    private val load: () -> Pair<String, Map<String, Int>>,
    private val save: (String, Map<String, Int>) -> Unit,
    private val launchGraceMs: Long = 15_000L,
    private val globalGapMs: Long = 15_000L,
) {
    private val startedAt = clock()
    private var navCount = 0
    private val counts = HashMap<String, Int>()
    private val lastShown = HashMap<String, Long>()
    private var lastFullScreenAt = 0L
    private var actionsSinceShow = 0

    /** Called once per document / route change. Returns the number of navigations before this one (0 = first page). */
    @Synchronized fun navigation(): Int { actionsSinceShow++; return navCount++ }

    /** Any user action (a tap, a custom event the page fired): the next full-screen ad is allowed again. */
    @Synchronized fun action() { actionsSinceShow++ }

    /** One more occurrence of a placement's trigger (a navigation, a tap, a custom event). Returns the running count. */
    @Synchronized fun occurrence(id: String): Int { val n = (counts[id] ?: 0) + 1; counts[id] = n; return n }

    @Synchronized fun allowed(id: String, cooldownSec: Int, dailyCap: Int, notBeforeSec: Int, userAction: Boolean): Boolean {
        val now = clock()
        if (now - startedAt < maxOf(launchGraceMs, notBeforeSec.coerceAtLeast(0) * 1000L)) return false   // never at launch
        if (navCount <= 1 && !userAction) return false                                                   // never on the first screen by itself
        if (lastFullScreenAt != 0L && now - lastFullScreenAt < globalGapMs) return false
        val last = lastShown[id] ?: 0L
        if (last != 0L && now - last < cooldownSec.coerceAtLeast(15) * 1000L) return false
        if (lastFullScreenAt != 0L && actionsSinceShow == 0) return false                                 // never twice in a row
        if (dailyCap > 0) {
            val (day, m) = load()
            if (day == today() && (m[id] ?: 0) >= dailyCap) return false
        }
        return true
    }

    @Synchronized fun shown(id: String) {
        val now = clock(); lastShown[id] = now; lastFullScreenAt = now; actionsSinceShow = 0
        val (day, m) = load(); val t = today()
        val next = if (day == t) HashMap(m) else HashMap()
        next[id] = (next[id] ?: 0) + 1
        save(t, next)
    }
}

/**
 * No-code monetize rules (docs/MONETISATION.md "Monetize rules", schema v2): a small script injected into the
 * app's own pages places every ad format, triggers full-screen ads, offers "watch an ad to unlock", locks page
 * parts behind entitlements and shows the paywalls, all from JSON the builder wrote into the config. The rules
 * are refreshed from the creator's remote config on each start (short timeout, last good copy cached, baked rules
 * when offline). Nothing here can turn ads or billing on in a shell built without them: the script only calls
 * FreeApp.ads / FreeApp.billing when they exist.
 */
class MonetizeRules(private val activity: MainActivity, private val cfg: JSONObject) {

    private val baked: JSONObject? = cfg.optJSONObject("rules")?.takeIf { it.length() > 0 }
    val enabled: Boolean = baked != null
    private val prefs by lazy { activity.getSharedPreferences("fhta_monetize", Context.MODE_PRIVATE) }
    @Volatile private var current: JSONObject? = baked
    private val fetching = AtomicBoolean(false)
    private var resumes = 0
    private var pausedAt = 0L
    private val freshInstall by lazy { !prefs.getBoolean("launched", false).also { prefs.edit().putBoolean("launched", true).apply() } }
    private val gate = PlacementGate(
        clock = { SystemClock.elapsedRealtime() },
        today = { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date()) },
        load = {
            val m = runCatching { JSONObject(prefs.getString("counts", "{}") ?: "{}") }.getOrDefault(JSONObject())
            (prefs.getString("day", "") ?: "") to m.keys().asSequence().associateWith { m.optInt(it) }
        },
        save = { d, m -> prefs.edit().putString("day", d).putString("counts", JSONObject(m).toString()).apply() },
    )

    val jsInterface: Any? get() = if (enabled) this else null

    /** Loads the cached remote copy, then refreshes it in the background. */
    fun start() {
        if (!enabled) return
        freshInstall
        runCatching { prefs.getString("remote", null)?.let { JSONObject(it) } }.getOrNull()?.let { if (valid(it)) current = it }
        if (!cfg.optBoolean("remote", true)) return
        if (System.currentTimeMillis() - prefs.getLong("fetchedAt", 0L) < 60_000L) return // recreate loops
        if (!fetching.compareAndSet(false, true)) return
        Thread { try { fetchRemote() } catch (_: Throwable) {} finally { fetching.set(false) } }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    fun onPause() { pausedAt = SystemClock.elapsedRealtime() }

    /** The buy / "watch an ad" sheet is on screen (told by the page script). */
    @Volatile private var sheetOpen = false
    @android.webkit.JavascriptInterface fun sheet(open: Boolean) { sheetOpen = open }

    /**
     * Back closes the sheet first: it left the page or the app and the buy screen stayed (owner's phone 2026-12-23).
     * False = no sheet; [otherwise] runs when the page that had it is already gone.
     */
    fun closeSheetOnBack(otherwise: () -> Unit): Boolean {
        if (!sheetOpen) return false
        sheetOpen = false
        activity.webView.evaluateJavascript("(function(){var s=document.getElementById('__fhta_sheet');if(!s)return 0;s.parentNode.removeChild(s);return 1})()") { if (it != "1") otherwise() }
        return true
    }

    private fun fetchRemote() {
        val base = cfg.optString("remoteUrl", DEFAULT_REMOTE).ifBlank { DEFAULT_REMOTE }
        if (!base.startsWith("https://")) return
        val c = (URL(base.trimEnd('/') + "/" + activity.packageName).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 6_000; readTimeout = 6_000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "FreeApp-shell/2 (${activity.packageName})")
        }
        try {
            val code = c.responseCode
            prefs.edit().putLong("fetchedAt", System.currentTimeMillis()).apply()
            if (code == 404) {
                // The creator removed the remote config: back to the rules baked into the app.
                if (prefs.contains("remote")) { prefs.edit().remove("remote").apply(); current = baked; push() }
                return
            }
            if (code !in 200..299) return
            val text = c.inputStream.use { readLimited(it, MAX_REMOTE) } ?: return
            val o = runCatching { JSONObject(text) }.getOrNull() ?: return
            val rules = o.optJSONObject("rules") ?: return
            if (!valid(rules)) return
            val s = rules.toString()
            if (s == prefs.getString("remote", null)) return
            prefs.edit().putString("remote", s).apply()
            current = rules
            push()
        } finally { c.disconnect() }
    }

    /** A new copy arrived while a page is open: the page re-reads the rules. */
    private fun push() = activity.runOnUiThread {
        runCatching { activity.webView.evaluateJavascript("window.__fhtaMonetize&&window.__fhtaMonetize.update()", null) }
    }

    // ------------------------------------------------------------- JS bridge

    /** Everything the page script needs: the rules, the app's accent colour and name. Empty for foreign pages. */
    @JavascriptInterface fun rules(): String {
        if (!activity.bridgeAllowed()) return "{}"
        val r = current ?: return "{}"
        return JSONObject().put("rules", r).put("accent", String.format("#%06X", 0xFFFFFF and activity.config.progressColor))
            .put("appName", runCatching { activity.appLabel() }.getOrDefault("")).toString()
    }

    @JavascriptInterface fun navigation(): Int = gate.navigation()
    @JavascriptInterface fun action() = gate.action()
    @JavascriptInterface fun occurrence(id: String): Int = gate.occurrence(id.take(40))
    @JavascriptInterface fun allowed(id: String, cooldownSec: Int, dailyCap: Int, notBeforeSec: Int, userAction: Boolean): Boolean =
        gate.allowed(id.take(40), cooldownSec, dailyCap, notBeforeSec, userAction)
    @JavascriptInterface fun shown(id: String) = gate.shown(id.take(40))

    /**
     * The page saw fhta:resume. True only for a real return from the background (not the first resume of the
     * process, not a short interruption such as a permission dialog) and never on the first launch of a fresh
     * install: those are the only moments an app-open ad may show.
     */
    @JavascriptInterface fun resumed(): Boolean {
        val n = ++resumes
        if (n <= 1 || freshInstall) return false
        val away = if (pausedAt == 0L) 0L else SystemClock.elapsedRealtime() - pausedAt
        return away >= 3_000L
    }

    companion object {
        const val DEFAULT_REMOTE = "https://freehtmltoapk.com/api/appcfg/"
        private const val MAX_REMOTE = 64 * 1024

        /** Only version-2 rule sets of a sane size are accepted from the network. */
        fun valid(rules: JSONObject): Boolean = rules.optInt("v", 2) == 2 && rules.toString().length <= MAX_REMOTE

        private fun readLimited(input: java.io.InputStream, max: Int): String? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf); if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > max) return null
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }

        /**
         * "Restore purchases" goes into the side menu when the app has one and sells something; otherwise the
         * paywall carries it. Returns the nav config to build NavChrome with.
         */
        fun navWithRestore(config: ShellConfig): JSONObject {
            val nav = config.nav
            val rules = config.monetize.optJSONObject("rules") ?: return nav
            if ((rules.optJSONArray("products")?.length() ?: 0) == 0) return nav
            val drawer = nav.optJSONObject("drawer") ?: return nav
            val items = drawer.optJSONArray("items") ?: return nav
            if (!drawer.optBoolean("enabled") || items.length() == 0) return nav
            for (i in 0 until items.length()) if (items.optJSONObject(i)?.optString("url") == "action:restore") return nav
            val label = rules.optJSONObject("texts")?.optString("restore")?.takeIf { it.isNotBlank() } ?: "Restore purchases"
            val copy = JSONObject(nav.toString())
            copy.getJSONObject("drawer").getJSONArray("items").put(JSONObject().put("label", label.take(40)).put("icon", "🔄").put("url", "action:restore"))
            return copy
        }

        /** Injected after FreeApp.ads / FreeApp.billing; idempotent per document. */
        const val SHIM = """
(function(){
  var M = window.AndroidAppMonetize; if (!M || window.__fhtaMonetize) return;
  var info = null; try { info = JSON.parse(M.rules()); } catch (e) {}
  if (!info || !info.rules) return;
  var R = info.rules, accent = info.accent || '#3B82F6', doc = document;
  var D = { title: 'Unlock more', text: 'Get the full experience.', buy: 'Buy', restore: 'Restore purchases', close: 'Not now',
    adTitle: 'Watch a short ad to unlock', adText: 'A short video lets you continue for free.', adButton: 'Watch ad',
    noAd: 'No ad right now, continue for free', thanks: 'Thank you!', pending: 'Payment pending', failed: 'Purchase failed',
    restored: 'Purchases restored', unavailable: 'Purchases are not available right now', owned: 'Owned', save: 'Save {0}%', perMonth: '/month' };
  var T = {};
  function texts(){ T = {}; for (var k in D) T[k] = D[k]; var t = R.texts || {}; for (var k2 in t) if (typeof t[k2] === 'string' && t[k2]) T[k2] = t[k2]; }
  texts();
  var ads = function(){ return window.FreeApp && window.FreeApp.ads; };
  var bill = function(){ return window.FreeApp && window.FreeApp.billing; };
  function q(sel){ try { return Array.prototype.slice.call(doc.querySelectorAll(sel)); } catch (e) { return []; } }
  function closest(el, sel){ try { return el && el.closest ? el.closest(sel) : null; } catch (e) { return null; } }
  function closestAny(el, list){ for (var i = 0; i < (list || []).length; i++) { var m = closest(el, list[i]); if (m) return m; } return null; }
  function glob(g, path){ g = String(g || '').trim(); if (!g || g === '*' || g === '**') return true; if (g.charAt(0) !== '/') g = '/' + g;
    var re = new RegExp('^' + g.replace(/[.+^$(){}|[\]\\]/g, '\\$&').replace(/\*\*/g, '\u0001').replace(/\*/g, '[^/]*').replace(/\u0001/g, '.*') + '/?$', 'i');
    return re.test(path) || re.test(path.replace(/\/index\.html?$/, '/')) || re.test(path.replace(/\.html?$/, '')); }
  // A page with a # ("/#pizza", "/#/cart") is a hash-route view: it matches only while the address has that hash. The spot
  // picker binds a spot to the hash it was placed on, so a recipe page's ad no longer shows on every recipe (2026-12-08).
  function pageOk(list){ if (!list || !list.length) return true; var path = location.pathname || '/', hash = location.hash || '';
    for (var i = 0; i < list.length; i++) { var g = String(list[i] || ''), k = g.indexOf('#');
      if (k < 0 ? glob(g, path) : (hash === g.slice(k) && glob(g.slice(0, k), path))) return true; } return false; }
  function adFree(){ var b = bill(); try { return !!(b && b.isAdFree()); } catch (e) { return has('no_ads'); } }
  function dark(){ try { return matchMedia('(prefers-color-scheme: dark)').matches; } catch (e) { return false; } }
  function esc(s){ return String(s == null ? '' : s).replace(/[&<>"]/g, function(c){ return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]; }); }
  function on(name, cb){ window.addEventListener(name, function(e){ cb(e.detail || {}); }); }
  function store(k, v){ try { if (v === undefined) return localStorage.getItem('__fhta_' + k); localStorage.setItem('__fhta_' + k, v); } catch (e) { return null; } }
  var P = function(){ return (R.placements || []).filter(function(p){ return p && p.id && p.on !== false && p.format; }); };
  var FULL = { interstitial: 1, rewarded: 1, rewarded_interstitial: 1, app_open: 1 };
  // Styles: lock badge, hidden elements and the sheet, in the app's own colour.
  var st = doc.getElementById('__fhta_mz_css');
  if (!st) { st = doc.createElement('style'); st.id = '__fhta_mz_css'; (doc.head || doc.documentElement).appendChild(st); }
  st.textContent = '.__fhta-hide{display:none!important}.__fhta-lock{filter:grayscale(1);opacity:.55!important;cursor:pointer}' +
    '#__fhta_sheet{position:fixed;inset:0;z-index:2147483000;display:flex;align-items:flex-end;justify-content:center;background:rgba(0,0,0,.45);font-family:system-ui,-apple-system,Roboto,sans-serif;animation:__fhtaIn .18s ease-out}' +
    '@keyframes __fhtaIn{from{opacity:0}to{opacity:1}}' +
    '#__fhta_sheet .c{position:relative;width:100%;max-width:480px;max-height:85vh;overflow:auto;background:#fff;color:#111827;border-radius:22px 22px 0 0;padding:20px 20px calc(20px + env(safe-area-inset-bottom));box-sizing:border-box;box-shadow:0 -8px 30px rgba(0,0,0,.2)}' +
    '#__fhta_sheet.dk .c{background:#1F2937;color:#F3F4F6}' +
    '#__fhta_sheet h2{margin:0 28px 6px 0;font-size:20px;font-weight:700}#__fhta_sheet p{margin:0 0 16px;font-size:15px;line-height:1.45;opacity:.85}' +
    '#__fhta_sheet .b{display:block;width:100%;border:0;border-radius:14px;padding:14px;font-size:16px;font-weight:600;margin-top:10px;cursor:pointer}' +
    '#__fhta_sheet .b.p{background:' + accent + ';color:#fff}#__fhta_sheet .b.s{background:transparent;color:inherit;opacity:.8}#__fhta_sheet .b[disabled]{opacity:.6}' +
    '#__fhta_sheet .pr{display:flex;align-items:center;gap:12px;padding:12px 0;border-top:1px solid rgba(128,128,128,.2)}#__fhta_sheet .pr:first-of-type{border-top:0}' +
    '#__fhta_sheet .pr .t{flex:1;min-width:0}#__fhta_sheet .pr .t b{display:block;font-size:16px}#__fhta_sheet .pr .t small{display:block;opacity:.75;font-size:13px;margin-top:2px}' +
    '#__fhta_sheet .pr .b{width:auto;margin:0;padding:10px 16px;font-size:14px;white-space:nowrap}' +
    '#__fhta_sheet .plan{display:block;width:100%;text-align:left;border:2px solid rgba(128,128,128,.25);border-radius:14px;padding:12px 14px;margin-top:10px;background:transparent;color:inherit;cursor:pointer;position:relative}#__fhta_sheet .plan.on{border-color:' + accent + '}' +
    '#__fhta_sheet .plan b{display:block;font-size:16px}#__fhta_sheet .plan small{opacity:.75;font-size:13px}#__fhta_sheet .plan .sv{position:absolute;right:12px;top:-10px;background:' + accent + ';color:#fff;font-size:11px;font-weight:700;border-radius:10px;padding:2px 8px}' +
    '#__fhta_sheet .grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:6px}#__fhta_sheet .grid .pr{display:block;border:1px solid rgba(128,128,128,.25);border-radius:14px;padding:12px;text-align:center}#__fhta_sheet .grid .pr .b{width:100%;margin-top:8px}' +
    '#__fhta_sheet .x{position:absolute;right:16px;top:14px;background:none;border:0;font-size:22px;color:inherit;opacity:.6;cursor:pointer}' +
    '#__fhta_sheet .l{text-align:center;font-size:14px;margin-top:14px;opacity:.75;background:none;border:0;color:inherit;text-decoration:underline;cursor:pointer;display:block;width:100%}' +
    '#__fhta_toast{position:fixed;left:50%;bottom:72px;transform:translateX(-50%);background:#111827;color:#fff;padding:10px 18px;border-radius:20px;font:14px system-ui,sans-serif;z-index:2147483001;opacity:0;transition:opacity .2s;pointer-events:none}';
  var toastT;
  function toast(m){ var t = doc.getElementById('__fhta_toast'); if (!t) { t = doc.createElement('div'); t.id = '__fhta_toast'; doc.body.appendChild(t); }
    t.textContent = m; t.style.opacity = '1'; clearTimeout(toastT); toastT = setTimeout(function(){ t.style.opacity = '0'; }, 2600); }
  function closeSheet(){ var s = doc.getElementById('__fhta_sheet'); if (s && s.parentNode) s.parentNode.removeChild(s); try { M.sheet(false); } catch (e) {} }
  function sheet(html){ closeSheet(); var s = doc.createElement('div'); s.id = '__fhta_sheet'; if (dark()) s.className = 'dk';
    s.innerHTML = '<div class="c" role="dialog"><button class="x" aria-label="Close">&times;</button>' + html + '</div>';
    s.addEventListener('click', function(e){ if (e.target === s || closest(e.target, '.x')) closeSheet(); });
    (doc.body || doc.documentElement).appendChild(s); try { M.sheet(true); } catch (e) {} return s; }
  // The tap that started a flow continues once the user earned it; the flag lets it through our own handler once.
  function pass(target, el){ if (!el) return; el.__fhtaPass = true; try { (target || el).click(); } catch (e) {} setTimeout(function(){ try { delete el.__fhtaPass; } catch (e) { el.__fhtaPass = false; } }, 0); }

  // ---- entitlements and coins (products grant names; "Remove ads" grants no_ads)
  function products(){ return (R.products || []).filter(function(p){ return p && p.id; }); }
  function ownedIds(){ var b = bill(); try { return b ? b.owned() : []; } catch (e) { return []; } }
  function grantsOf(p){ var g = (p.grants || []).slice(); if (p.removeAds && g.indexOf('no_ads') < 0) g.push('no_ads'); return g; }
  function has(ent){ var o = ownedIds(); var ps = products(); for (var i = 0; i < ps.length; i++) if (o.indexOf(ps[i].id) >= 0 && grantsOf(ps[i]).indexOf(ent) >= 0) return true; return false; }
  // Coins live on the phone by default. A cloud app plugs its own store in with FreeApp.billing.setCoinStore({ get, add }):
  // add(currency, amount, purchase) and get(currency) return (a Promise of) the new balance; the phone copy is then only a cache.
  var coinStore = null;
  function coins(cur){ return parseInt(store('coins:' + (cur || 'coins')) || '0', 10) || 0; }
  function setBal(cur, v){ v = Math.max(0, v | 0); store('coins:' + cur, String(v)); window.dispatchEvent(new CustomEvent('fhta:coins', { detail: { currency: cur, balance: v } })); return v; }
  function addCoins(cur, n, purchase){ cur = cur || 'coins'; n = n | 0;
    if (coinStore && typeof coinStore.add === 'function') { try { Promise.resolve(coinStore.add(cur, n, purchase || null)).then(function(v){ if (typeof v === 'number') setBal(cur, v); }, function(){}); } catch (e) {} return coins(cur); }
    return setBal(cur, coins(cur) + n); }
  // A currency has a stable key (gems), a shown name (Gems) and an icon; configs with only the key get defaults.
  var CUR_ICONS = { coins: '🪙', gems: '💎', diamonds: '💎', lives: '❤️', hints: '💡', energy: '⚡', keys: '🔑', credits: '✨', tokens: '🎟️', stars: '⭐' };
  function curInfo(key){ key = key || 'coins'; var name = '', icon = ''; products().forEach(function(p){ if (p.type === 'consumable' && (p.currency || 'coins') === key) { if (!name && p.currencyName) name = String(p.currencyName).slice(0, 30); if (!icon && p.currencyIcon) icon = String(p.currencyIcon).slice(0, 16); } });
    return { key: key, name: name || key.replace(/[_.-]+/g, ' ').replace(/^./, function(c){ return c.toUpperCase(); }), icon: icon || CUR_ICONS[key] || '' }; }
  function currencies(){ var seen = {}, out = []; products().forEach(function(p){ if (p.type !== 'consumable' || !(p.coins | 0)) return; var k = p.currency || 'coins'; if (seen[k]) return; seen[k] = 1; var c = curInfo(k); c.balance = coins(k); out.push(c); }); return out; }
  function coinLabel(p){ var c = curInfo(p.currency); return (c.icon ? c.icon + ' ' : '') + (p.coins | 0) + ' ' + c.name; }
  function refreshCoins(cur){ cur = cur || 'coins'; if (!coinStore || typeof coinStore.get !== 'function') return Promise.resolve(coins(cur)); return Promise.resolve(coinStore.get(cur)).then(function(v){ return typeof v === 'number' ? setBal(cur, v) : coins(cur); }); }

  // ---- banner-type placements (anchored banner, collapsible, inline, native)
  var placed = {};
  function anchorRect(el){ var r = el.getBoundingClientRect(), k = window.devicePixelRatio || 1; var vis = r.bottom > 0 && r.top < innerHeight && r.width > 0 && r.height > 0;
    // The ad is drawn above the page, so the app's own fixed bars (a header, a bottom menu) must stay on top of it:
    // the part of the spot under such a bar is cut off (ct / cb, from the top / bottom), like page content scrolling
    // under the bar. Hidden only when too little is left to be an ad.
    var ct = 0, cb = 0;
    if (vis) { var cx = Math.min(innerWidth - 1, Math.max(0, r.left + r.width / 2));
      function mine(y){ var t = doc.elementFromPoint(cx, y); return !t || t === el || el.contains(t) || t.contains(el); }
      // The longest uncovered stretch is what shows. Looking only from the two ends missed a FLOATING bottom menu: the gap
      // under it is page, so the ad was drawn over the whole menu (owner's phone 2026-12-23).
      var top = Math.max(0, r.top), bot = Math.min(innerHeight, r.bottom), a = top, b = top, from = -1, prev = top;
      function edge(yes, no){ for (var k = 0; k < 4; k++) { var m = (yes + no) / 2; if (mine(m)) yes = m; else no = m; } return yes; }
      function close(end){ if (from >= 0 && end - from > b - a) { a = from; b = end; } from = -1; }
      for (var y = top + 1; ; y = Math.min(y + 8, bot - 1)) {
        if (mine(y)) { if (from < 0) from = y <= top + 1 ? top : edge(y, prev); } else if (from >= 0) close(edge(prev, y));
        prev = y; if (y >= bot - 1) break; }
      close(bot);
      ct = Math.max(0, a - r.top); cb = Math.max(0, r.bottom - b);
      if (b - a < 40) vis = false; }
    return { l: Math.round(r.left * k), t: Math.round(r.top * k), w: Math.round(r.width * k), h: Math.round(r.height * k), ct: Math.round(ct * k), cb: Math.round(cb * k), visible: vis }; }
  // A spot picked on real content (a product card) gets its own empty slot right after it, a full row in grids, so the
  // ad sits between items instead of covering one; an empty placeholder the page made itself is used as it is.
  function slotFor(el, p, id){
    // Only an empty box is a placeholder: a tapped image or field has no text either, and the ad covered it (2026-12-08).
    if (/^(DIV|INS|SECTION|ASIDE|SPAN)$/.test(el.tagName) && !(el.textContent || '').trim() && !el.querySelector('img,video,canvas,svg,input,button,iframe,select,textarea')) return el;
    // In a grid the slot goes after the last item of the tapped item's row, so no item is left alone on its row.
    var end = el, top = el.offsetTop; while (end.nextElementSibling && !end.nextElementSibling.hasAttribute('data-fhta-slot') && end.nextElementSibling.offsetTop === top) end = end.nextElementSibling;
    var s = end.nextElementSibling; if (s && s.getAttribute('data-fhta-slot') === id) return s;
    var old = doc.querySelector('[data-fhta-slot="' + id + '"]'); if (old) { old.parentNode && old.parentNode.removeChild(old); }
    // Its own tag, not a div: spots are picked as "div.card:nth-of-type(3)", and a div slot shifted the count, so the next
    // spot in the same list matched nothing or the first ad's slot (2026-12-08).
    s = doc.createElement('fhta-ad'); s.setAttribute('data-fhta-slot', id);
    var h = p.format === 'native' ? (p.template === 'small' ? 96 : p.template === 'large' ? 340 : 300) : 110;
    // min-height too: in a COLUMN flex list (a list of cards) flex-basis 100% replaces the height and the slot was 0 px,
    // so the ad never showed (owner's phone 2026-12-08, a recipe list); flex-basis 100% is only for wrapping rows.
    s.style.cssText = 'display:block;grid-column:1/-1;flex:0 0 100%;width:100%;max-width:100%;height:' + h + 'px;min-height:' + h + 'px;margin:8px 0;box-sizing:border-box';
    if (end.parentNode) end.parentNode.insertBefore(s, end.nextSibling); return s; }
  function dropSlot(id){ try { Array.prototype.forEach.call(doc.querySelectorAll('[data-fhta-slot="' + id + '"]'), function(s){ s.parentNode && s.parentNode.removeChild(s); }); } catch (e) {} }
  function track(){ var a = ads(); if (!a) return; var live = {};
    P().forEach(function(p){ if ((p.format !== 'native' && p.format !== 'inline') || !pageOk(p.pages) || adFree()) return;
      // The id names the selector too: two selectors of one placement shared "_0", deleted each other's slot and the ad jumped.
      (p.where || []).forEach(function(sel, si){ q(sel).slice(0, 3).forEach(function(el, i){ var id = (p.id + '_' + si + '_' + i).slice(0, 40); live[id] = 1; el = slotFor(el, p, id); var rc = anchorRect(el); rc.template = p.template || 'medium'; rc.unit = p.adUnitId || '';
        if (p.format === 'native' && rc.h < 60 * (window.devicePixelRatio || 1)) { el.style.minHeight = (p.template === 'small' ? 88 : p.template === 'large' ? 320 : 240) + 'px'; rc = anchorRect(el); rc.template = p.template || 'medium'; rc.unit = p.adUnitId || ''; }
        try { if (p.format === 'native') a.placeNative(id, rc); else a.placeInlineBanner(id, rc); } catch (e) {} placed[id] = 1; }); }); });
    for (var id in placed) if (!live[id]) { try { a.removePlaced(id); } catch (e) {} dropSlot(id); delete placed[id]; } }
  var trackT = 0; function trackSoon(){ if (trackT) return; trackT = requestAnimationFrame(function(){ trackT = 0; track(); }); }
  ['scroll', 'resize', 'orientationchange'].forEach(function(n){ window.addEventListener(n, trackSoon, true); });
  function applyBanner(){ var a = ads(); if (!a) return; var b = null;
    P().forEach(function(p){ if ((p.format === 'banner' || p.format === 'collapsible') && !b) b = p; });
    if (!b) return;
    try { if (!adFree() && pageOk(b.pages)) { if (b.format === 'collapsible' && !applyBanner.loaded) { applyBanner.loaded = 1; a.loadCollapsibleBanner(b.adUnitId || null, b.position === 'top' ? 'top' : 'bottom'); } else a.showBanner(b.position === 'top' ? 'top' : 'bottom'); } else a.hideBanner(); } catch (e) {} }

  // ---- full-screen placements: interstitial, rewarded, rewarded interstitial, app open
  function gateOk(p, userAction){ try { return M.allowed(p.id, p.cooldownSec | 0, p.dailyCap | 0, p.notBeforeSec | 0, !!userAction); } catch (e) { return false; } }
  function fire(p, userAction, target, el){ var a = ads(); if (!a || adFree()) { pass(target, el); return; }
    if (p.format === 'interstitial') { try { if (a.isInterstitialLoaded() && gateOk(p, userAction)) a.showInterstitial(); } catch (e) {} pass(target, el); return; }
    if (p.format === 'app_open') { try { if (a.isAppOpenLoaded() && gateOk(p, userAction)) a.showAppOpen(); } catch (e) {} return; }
    // A rewarded interstitial "every N pages" shows by itself (Google's own intro screen lets people skip it), paced like an interstitial.
    if (p.format === 'rewarded_interstitial' && p.trigger === 'nav' && !userAction) { try { if (a.isRewardedInterstitialLoaded() && gateOk(p, false)) a.showRewardedInterstitial().then(function(){ try { M.shown(p.id); } catch (e) {} window.dispatchEvent(new CustomEvent('fhta:unlocked', { detail: { placement: p.id, event: p.event || '', earned: true } })); }, function(){}); } catch (e) {} return; }
    if (p.format === 'rewarded' || p.format === 'rewarded_interstitial') { offerReward(p, target, el); return; } }
  function offerReward(p, target, el){ var a = ads(); var ri = p.format === 'rewarded_interstitial';
    function done(ok){ if (el) pass(target, el); window.dispatchEvent(new CustomEvent('fhta:unlocked', { detail: { placement: p.id, event: p.event || '', earned: !!ok } })); }
    // No ad available: never block the user (AppMint rule) - the tap goes through for free.
    var ready = false; try { ready = ri ? a.isRewardedInterstitialLoaded() : a.isRewardedLoaded(); } catch (e) {}
    if (!ready) { toast(T.noAd); done(false); return; }
    var s = sheet('<h2>' + esc(p.title || T.adTitle) + '</h2><p>' + esc(p.text || T.adText) + '</p><button class="b p" id="__fhta_watch">' + esc(T.adButton) + '</button><button class="b s" id="__fhta_no">' + esc(T.close) + '</button>');
    s.querySelector('#__fhta_no').addEventListener('click', closeSheet);
    s.querySelector('#__fhta_watch').addEventListener('click', function(){ closeSheet(); try { M.action(); } catch (e) {}
      (ri ? a.showRewardedInterstitial() : a.showRewarded()).then(function(){ try { M.shown(p.id); } catch (e) {} done(true); }, function(err){ var m = String(err && err.message || ''); if (m === 'dismissed') return; toast(T.noAd); done(false); }); }); }
  function preload(){ var a = ads(); if (!a || adFree()) return; P().forEach(function(p){ try {
    if (p.format === 'rewarded_interstitial' && !a.isRewardedInterstitialLoaded()) a.loadRewardedInterstitial(p.adUnitId || null);
    else if (p.format === 'app_open' && !a.isAppOpenLoaded()) a.loadAppOpen(p.adUnitId || null); } catch (e) {} }); }
  function count(p){ try { return M.occurrence(p.id); } catch (e) { return 1; } }
  function every(p, n){ var e = p.every | 0; return e <= 1 || n % e === 0; }
  function nav(){ var n = 0; try { n = M.navigation(); } catch (e) {}
    P().forEach(function(p){ if (p.trigger !== 'nav' || !FULL[p.format] || p.format === 'app_open' || p.format === 'rewarded' || !pageOk(p.pages)) return; var c = count(p); if (n > 0 && every(p, c)) setTimeout(function(){ fire(p, false); }, 500); });
    (R.offers || []).forEach(function(o){ if (o && o.trigger === 'page' && pageOk(o.where)) offerHit(o); }); }
  // A folding banner asked for before the SDK started is refused (bannerFailed), so it is asked for again once ads start;
  // before, the flag stayed set and the app got a plain banner instead (2026-12-08).
  on('fhta:ads', function(d){ if (d.event === 'adsBack' || d.event === 'initialized') applyBanner.loaded = 0; if (d.event === 'initialized' || d.event === 'adFree' || d.event === 'adsBack') { applyBanner(); trackSoon(); } if (d.event === 'initialized' || d.event === 'adsBack') preload(); if (d.event === 'interstitialShown') { P().forEach(function(p){ if (p.format === 'interstitial') { try { M.shown(p.id); } catch (e) {} } }); } if (d.event === 'appOpenShown') { P().forEach(function(p){ if (p.format === 'app_open') { try { M.shown(p.id); } catch (e) {} } }); } });
  on('fhta:trigger', function(d){ var name = String(d.name || ''); if (!name) return; try { M.action(); } catch (e) {}
    P().forEach(function(p){ if (p.trigger !== 'event' || p.event !== name || !pageOk(p.pages)) return; var c = count(p); if (every(p, c)) fire(p, true); });
    (R.offers || []).forEach(function(o){ if (o && o.trigger === 'event' && o.event === name) offerHit(o); }); });
  on('fhta:offer', function(d){ var name = String(d.name || ''); (R.offers || []).forEach(function(o){ if (o && o.trigger === 'event' && o.event === name) offerHit(o); }); });
  on('fhta:resume', function(){ var back = false; try { back = M.resumed(); } catch (e) {} if (!back) return; P().forEach(function(p){ if (p.format === 'app_open' && p.trigger !== 'never') setTimeout(function(){ fire(p, true); }, 300); }); });
  on('fhta:pause', function(){});
  var ps = history.pushState;
  try { history.pushState = function(){ var r = ps.apply(this, arguments); route(); return r; }; } catch (e) {}
  window.addEventListener('popstate', route); window.addEventListener('hashchange', route);
  // Back/forward on a hash router fires popstate AND hashchange: one page change, counted once ("every 4 pages" came after 2).
  var lastUrl = location.href;
  function route(){ if (location.href === lastUrl) return; lastUrl = location.href; nav(); applyBanner(); trackSoon(); scheduleLocks(); }

  // ---- locks, offers and paywalls
  function paywalls(){ return (R.paywalls || []).filter(function(w){ return w && w.id; }); }
  function paywallFor(id){ var l = paywalls(); for (var i = 0; i < l.length; i++) if (l[i].id === id) return l[i]; return l[0] || { id: 'default', variant: 'single' }; }
  var lockT;
  function refreshLocks(){ clearTimeout(lockT); 
    // Open what is owned or not locked on this page first, then lock: two locks may name the same part on different pages.
    [true, false].forEach(function(opening){ (R.locks || []).forEach(function(l){ if (!l || !l.entitlement) return; var ok = has(l.entitlement) || !pageOk(l.pages), cls = l.mode === 'hide' ? '__fhta-hide' : '__fhta-lock'; if (ok !== opening) return;
    (l.where || []).forEach(function(sel){ q(sel).forEach(function(el){ if (ok) { el.classList.remove('__fhta-hide'); el.classList.remove('__fhta-lock'); } else el.classList.add(cls); }); }); }); }); }
  function scheduleLocks(){ clearTimeout(lockT); lockT = setTimeout(refreshLocks, 60); }
  function offerHit(o){ if (o.entitlement && has(o.entitlement)) return; var n = (parseInt(store('offer:' + o.id) || '0', 10) || 0) + 1; store('offer:' + o.id, String(n));
    var after = o.afterUses | 0, ev = o.every | 0; if (n < after) return; if (ev > 1 && (n - after) % ev !== 0) return; setTimeout(function(){ openPaywall(o.paywall || '', o.product || '', null, null); }, 300); }
  function period(iso){ var m = /^P(\d+)([DWMY])$/.exec(iso || ''); if (!m) return 1; var n = +m[1]; return m[2] === 'D' ? n / 30 : m[2] === 'W' ? n * 7 / 30 : m[2] === 'Y' ? n * 12 : n; }
  function fmtSave(pct){ return T.save.replace('{0}', String(pct)); }
  function openPaywall(wallId, productId, target, el, ent){ var b = bill(); var w = paywallFor(wallId); var list = products();
    if (!b) { toast(T.unavailable); return; }
    if (w.products && w.products.length) list = list.filter(function(p){ return w.products.indexOf(p.id) >= 0; });
    if (productId) list = list.slice().sort(function(a, c){ return (c.id === productId) - (a.id === productId) || (!!c.featured) - (!!a.featured); });
    if (!list.length) return;
    var title = esc(w.title || T.title), text = esc(w.text || T.text), buyL = w.buy || T.buy;
    var subs = list.filter(function(p){ return p.type === 'subscription'; });
    var variant = w.variant || (list.length === 1 && list[0].type !== 'subscription' ? 'single' : (subs.length && subs.length === list.length) ? 'plans' : list.every(function(p){ return p.type === 'consumable'; }) ? 'store' : 'list');
    if (variant === 'plans' && !subs.length) variant = 'list';
    var html = '<h2>' + title + '</h2><p>' + text + '</p>', rowsP = [];
    if (variant === 'plans') {
      // One row per plan of every subscription product (Plus monthly, Plus yearly, Max monthly ...), lowest tier first.
      subs.slice().sort(function(a, c){ return (a.tier | 0) - (c.tier | 0); }).forEach(function(sp){ var pls = (sp.plans && sp.plans.length) ? sp.plans : [{ basePlan: '', label: '' }];
        pls.forEach(function(pl){ rowsP.push({ pid: sp.id, plan: pl.basePlan || '', label: subs.length > 1 ? (sp.title || sp.id) + (pl.label ? ' · ' + pl.label : '') : (pl.label || sp.title || sp.id) }); }); });
      html += rowsP.map(function(r, i){ var own = ownedIds().indexOf(r.pid) >= 0; return '<button class="plan' + (i === 0 ? ' on' : '') + '" data-pid="' + esc(r.pid) + '" data-plan="' + esc(r.plan) + '"><b>' + esc(r.label) + (own ? ' · ' + esc(T.owned) : '') + '</b><small class="pp">…</small></button>'; }).join('') +
        '<button class="b p" id="__fhta_buy">' + esc(buyL) + '</button>'; }
    else if (variant === 'store') { html += '<div class="grid">' + list.map(function(p){ return '<div class="pr" data-pid="' + esc(p.id) + '"><b>' + esc(p.title || p.id) + '</b><small>' + esc((p.coins | 0) > 0 ? coinLabel(p) : (p.description || '')) + '</small><button class="b p">…</button></div>'; }).join('') + '</div>'; }
    else { html += list.map(function(p){ var own = has_(p); return '<div class="pr" data-pid="' + esc(p.id) + '"><div class="t"><b>' + esc(p.title || p.id) + '</b>' + ((p.type === 'consumable' && (p.coins | 0) > 0) ? '<small>' + esc(coinLabel(p)) + '</small>' : p.description ? '<small>' + esc(p.description) + '</small>' : '') + '</div><button class="b p"' + (own ? ' disabled' : '') + '>' + esc(own ? T.owned : buyL) + '</button></div>'; }).join(''); }
    html += '<button class="l" id="__fhta_restore">' + esc(T.restore) + '</button>';
    var s = sheet(html);
    s.querySelector('#__fhta_restore').addEventListener('click', function(){ restore(); });
    var selPid = rowsP.length ? rowsP[0].pid : '', selPlan = rowsP.length ? rowsP[0].plan : '';
    b.products(list.map(function(p){ return p.id; })).then(function(l){ var monthly = {}, worst = 0, n = 0;
      l.forEach(function(d){
        if (variant === 'plans') { (d.offers || []).forEach(function(o){ var ph = (o.phases || [])[(o.phases || []).length - 1]; var k = d.id + '|' + o.basePlan; if (ph && !monthly[k]) { monthly[k] = { price: ph.price, pm: ph.priceMicros / Math.max(0.1, period(ph.period)), period: ph.period }; worst = Math.max(worst, monthly[k].pm); n++; } }); if (!(d.offers || []).length && d.price) { monthly[d.id + '|'] = { price: d.price, pm: (d.priceMicros || 0) / Math.max(0.1, period(d.period)), period: d.period }; } return; }
        var row = s.querySelector('[data-pid="' + d.id + '"] .b'); if (!row) return; if (d.owned && !d.consumable) { row.textContent = T.owned; row.disabled = true; } else if (d.price) row.textContent = (variant === 'store' ? '' : buyL + ' · ') + d.price; });
      if (variant !== 'plans') return;
      // "Save X%" compares plans of the same product only (yearly against monthly), never a cheaper tier against a dearer one.
      Array.prototype.forEach.call(s.querySelectorAll('.plan'), function(pl){ var pid = pl.getAttribute('data-pid'), bp = pl.getAttribute('data-plan'); var m = monthly[pid + '|' + bp]; if (!m) { for (var k in monthly) if (k.indexOf(pid + '|') === 0) { m = monthly[k]; break; } } if (!m) return;
        pl.querySelector('.pp').textContent = m.price + (m.period ? ' / ' + String(m.period).replace(/^P1(?=[WMY])/, '').replace(/^P/, '').replace('M', ' month').replace('Y', ' year').replace('W', ' week').replace('D', ' days').trim() : '');
        var top = 0, cnt = 0; for (var k2 in monthly) if (k2.indexOf(pid + '|') === 0) { top = Math.max(top, monthly[k2].pm); cnt++; }
        if (cnt > 1 && top > m.pm + 1) { var sv = doc.createElement('span'); sv.className = 'sv'; sv.textContent = fmtSave(Math.round((1 - m.pm / top) * 100)); pl.appendChild(sv); } }); }).catch(function(){});
    s.addEventListener('click', function(e){ var pl = closest(e.target, '.plan'); if (pl) { Array.prototype.forEach.call(s.querySelectorAll('.plan'), function(x){ x.classList.remove('on'); }); pl.classList.add('on'); selPid = pl.getAttribute('data-pid') || ''; selPlan = pl.getAttribute('data-plan') || ''; return; }
      var btn = closest(e.target, '.b.p'); if (!btn || btn.disabled || btn.id === '__fhta_watch') return; var row = closest(e.target, '.pr'); var id = row ? row.getAttribute('data-pid') : (selPid || list[0].id); btn.disabled = true;
      var opts = {}; if (variant === 'plans' && selPlan) opts.offer = selPlan;
      // Owning another subscription of this paywall: Play swaps it (upgrade now and pay the difference, downgrade at renewal).
      var tgt = null, cur = null; products().forEach(function(x){ if (x.id === id) tgt = x; });
      if (tgt && tgt.type === 'subscription') subs.forEach(function(x){ if (!cur && x.id !== id && ownedIds().indexOf(x.id) >= 0) cur = x; });
      if (cur) { opts.replace = cur.id; opts.mode = (tgt.tier | 0) > (cur.tier | 0) ? 'upgrade' : (tgt.tier | 0) < (cur.tier | 0) ? 'downgrade' : 'auto'; }
      b.buy(id, opts).then(function(d){ afterBuy(id, d); closeSheet(); toast(T.thanks); if (el && (!productId || id === productId) && (!ent || has(ent) || products().some(function(x){ return x.id === id && grantsOf(x).indexOf(ent) >= 0; }))) pass(target, el); }, function(err){ btn.disabled = false; var c = err && err.code;
        if (c === 'cancelled') return; if (c === 'pending') { toast(T.pending); closeSheet(); } else if (c === 'already_owned') { refreshLocks(); closeSheet(); } else toast(T.failed); }); }); }
  function has_(p){ return p.type !== 'consumable' && ownedIds().indexOf(p.id) >= 0; }
  function afterBuy(id, purchase){ products().forEach(function(p){ if (p.id === id && p.type === 'consumable' && (p.coins | 0) > 0) addCoins(p.currency || 'coins', p.coins | 0, purchase || { id: id }); }); refreshLocks(); }
  function restore(){ var b = bill(); if (!b) { toast(T.unavailable); return; } b.restore().then(function(){ refreshLocks(); toast(T.restored); }, function(){ toast(T.failed); }); }
  var bl = bill(); if (bl) { try { bl.on(function(d){ if (d && d.event === 'purchase' && d.consumable && !d.restored) { /* coins are credited in afterBuy for taps; restored consumables credit here */ } if (d && d.event === 'purchase' && d.restored && d.consumable) afterBuy(d.id, d); scheduleLocks(); }); } catch (e) {}
    if (!bl.has) { bl.has = has; bl.coins = coins; bl.spendCoins = function(cur, n){ n = Math.max(0, n | 0); if (coins(cur) < n) return false; addCoins(cur, -n); return true; }; bl.addCoins = addCoins; bl.currencies = currencies; bl.setCoinStore = function(st){ coinStore = st || null; return refreshCoins(); }; bl.refreshCoins = refreshCoins;
      bl.offer = function(name){ window.dispatchEvent(new CustomEvent('fhta:offer', { detail: { name: String(name || '') } })); }; bl.openPaywall = function(id){ openPaywall(id || '', '', null, null); }; } }
  var ad0 = ads(); if (ad0 && !ad0.trigger) ad0.trigger = function(name){ window.dispatchEvent(new CustomEvent('fhta:trigger', { detail: { name: String(name || '') } })); };

  // ---- one capture-phase click handler for locks, offers, rewards and tap-triggered ads
  doc.addEventListener('click', function(e){ var t = e.target; if (t && t.nodeType !== 1) t = t.parentElement; if (!t || closest(t, '#__fhta_sheet')) return;
    var locks = R.locks || [];
    for (var i = 0; i < locks.length; i++) { var l = locks[i]; if (!l || !l.entitlement || has(l.entitlement) || !pageOk(l.pages)) continue; var el = closestAny(t, l.where); if (el) { if (el.__fhtaPass) return; e.preventDefault(); e.stopImmediatePropagation(); openPaywall(l.paywall || '', l.product || '', t, el, l.entitlement); return; } }
    var offers = R.offers || [];
    for (var k = 0; k < offers.length; k++) { var o = offers[k]; if (!o || o.trigger !== 'tap') continue; var oe = closestAny(t, o.where); if (oe && !oe.__fhtaPass) { offerHit(o); } }
    var pl = P();
    for (var j = 0; j < pl.length; j++) { var p = pl[j]; if (p.trigger !== 'tap' || !FULL[p.format] || p.format === 'app_open' || !pageOk(p.pages)) continue; var m = closestAny(t, p.where); if (!m) continue; if (m.__fhtaPass) return;
      try { M.action(); } catch (e2) {} var c = count(p); if (!every(p, c)) return;
      if (p.format === 'interstitial') { setTimeout(function(){ fire(p, true); }, 350); return; }
      e.preventDefault(); e.stopImmediatePropagation(); fire(p, true, t, m); return; }
  }, true);

  function apply(){ texts(); applyBanner(); refreshLocks(); trackSoon(); preload(); }
  var mo = null; try { mo = new MutationObserver(function(){ scheduleLocks(); trackSoon(); }); } catch (e) {}
  function watch(){ if (mo && doc.body) mo.observe(doc.body, { childList: true, subtree: true, attributes: false }); }
  if (doc.body) { apply(); watch(); } else doc.addEventListener('DOMContentLoaded', function(){ apply(); watch(); });
  nav();
  window.__fhtaMonetize = { update: function(){ try { var n = JSON.parse(M.rules()); if (n && n.rules) R = n.rules; } catch (e) {} apply(); }, restore: restore, open: function(id){ openPaywall(id || '', '', null, null); } };
  if (window.FreeApp) window.FreeApp.monetize = { open: function(id){ openPaywall(id || '', '', null, null); }, restore: restore, rules: function(){ return R; }, has: has, coins: coins, currencies: currencies,
    trigger: function(name){ window.dispatchEvent(new CustomEvent('fhta:trigger', { detail: { name: String(name || '') } })); },
    on: function(cb){ var h = function(e){ cb(e.detail); }; window.addEventListener('fhta:unlocked', h); window.addEventListener('fhta:coins', h); return function(){ window.removeEventListener('fhta:unlocked', h); window.removeEventListener('fhta:coins', h); }; } };
})();
"""
    }
}
