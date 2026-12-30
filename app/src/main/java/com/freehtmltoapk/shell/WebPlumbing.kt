package com.freehtmltoapk.shell

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

/**
 * Runs before page scripts (injected into served HTML, and as early as possible for remote
 * pages) so "export" buttons and http:// APIs work the way they do in a desktop browser.
 */
object EarlyShim {

    fun script(proxyHttp: Boolean) = """
(function(){
  if (window.__fhtaEarly) return; window.__fhtaEarly = true;
  // crypto.randomUUID arrived in Chrome 92; libraries (PyScript, many SDKs) call it unguarded.
  if (window.crypto && crypto.getRandomValues && !crypto.randomUUID) {
    crypto.randomUUID = function(){ var b = crypto.getRandomValues(new Uint8Array(16)); b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128;
      var h = Array.prototype.map.call(b, function(x){ return (x + 256).toString(16).slice(1); }).join('');
      return h.slice(0, 8) + '-' + h.slice(8, 12) + '-' + h.slice(12, 16) + '-' + h.slice(16, 20) + '-' + h.slice(20); };
  }
  // Older WebViews (before Chrome 99, still on many phones) lack canvas roundRect: polyfill it.
  if (window.CanvasRenderingContext2D && !CanvasRenderingContext2D.prototype.roundRect) {
    CanvasRenderingContext2D.prototype.roundRect = function(x, y, w, h, r){
      var rr = Array.isArray(r) ? (r[0] || 0) : (typeof r === 'object' && r ? (r.x || 0) : (r || 0));
      rr = Math.max(0, Math.min(rr, Math.abs(w) / 2, Math.abs(h) / 2));
      this.moveTo(x + rr, y); this.arcTo(x + w, y, x + w, y + h, rr); this.arcTo(x + w, y + h, x, y + h, rr);
      this.arcTo(x, y + h, x, y, rr); this.arcTo(x, y, x + w, y, rr); this.closePath(); return this;
    };
  }
  // Small ES2021+ built-ins missing before Chrome 92-97 (still common on phones); libraries call them unguarded.
  function poly(o, k, f){ try { if (o && !o[k]) Object.defineProperty(o, k, {value: f, writable: true, configurable: true}); } catch(e){} }
  function at(n){ n = Math.trunc(n) || 0; if (n < 0) n += this.length; return (n < 0 || n >= this.length) ? undefined : this[n]; }
  poly(Array.prototype, "at", at); poly(String.prototype, "at", at);
  try { poly(Object.getPrototypeOf(Int8Array.prototype), "at", at); } catch(e){}
  poly(Object, "hasOwn", function(o, k){ return Object.prototype.hasOwnProperty.call(o, k); });
  poly(Array.prototype, "findLast", function(f, t){ for (var i = this.length - 1; i >= 0; i--) if (f.call(t, this[i], i, this)) return this[i]; });
  poly(Array.prototype, "findLastIndex", function(f, t){ for (var i = this.length - 1; i >= 0; i--) if (f.call(t, this[i], i, this)) return i; return -1; });
  // structuredClone (Chrome 98): deep copy with cycles, Date, RegExp, Map, Set, buffers and typed arrays.
  poly(window, "structuredClone", function(v){
    var seen = new Map();
    function c(x){
      if (x === null || typeof x !== "object") { if (typeof x === "function" || typeof x === "symbol") throw new DOMException("value could not be cloned", "DataCloneError"); return x; }
      if (seen.has(x)) return seen.get(x);
      var r, t = Object.prototype.toString.call(x);
      if (t === "[object Date]") r = new Date(x.getTime());
      else if (t === "[object RegExp]") r = new RegExp(x.source, x.flags);
      else if (t === "[object ArrayBuffer]") r = x.slice(0);
      else if (ArrayBuffer.isView(x)) r = new x.constructor(c(x.buffer), x.byteOffset, x instanceof DataView ? x.byteLength : x.length);
      else if (t === "[object Blob]" || t === "[object File]") r = x;
      else if (t === "[object Map]") { r = new Map(); seen.set(x, r); x.forEach(function(val, k){ r.set(c(k), c(val)); }); return r; }
      else if (t === "[object Set]") { r = new Set(); seen.set(x, r); x.forEach(function(val){ r.add(c(val)); }); return r; }
      else if (x instanceof Error) { r = new x.constructor(x.message); seen.set(x, r); if (x.stack) r.stack = x.stack; return r; }
      else { r = Array.isArray(x) ? [] : {}; seen.set(x, r); Object.keys(x).forEach(function(k){ r[k] = c(x[k]); }); return r; }
      seen.set(x, r); return r;
    }
    return c(v);
  });
  var A = function(){ return window.AndroidApp; };
  // Keep created blobs alive: pages often revoke the URL right after a.click().
  var blobs = {};
  var oc = URL.createObjectURL, orv = URL.revokeObjectURL;
  URL.createObjectURL = function(o){ var u = oc.call(URL, o); try { if (o instanceof Blob) blobs[u] = o; } catch(e){} return u; };
  URL.revokeObjectURL = function(u){ setTimeout(function(){ delete blobs[u]; orv.call(URL, u); }, 60000); };
  function nameFor(name, type){
    if (name) return name;
    var ext = (type || '').split('/')[1] || 'bin';
    ext = ext.split(';')[0].replace('plain','txt').replace('jpeg','jpg').replace('svg+xml','svg').replace('vnd.openxmlformats-officedocument.spreadsheetml.sheet','xlsx');
    return 'download-' + Date.now() + '.' + ext;
  }
  function saveBlob(blob, name){
    var r = new FileReader();
    r.onload = function(){ A().saveBase64File(nameFor(name, blob.type), blob.type || '', r.result); };
    r.readAsDataURL(blob);
  }
  function save(url, name){
    if (!A()) return false;
    if (url.indexOf('data:') === 0) {
      var type = url.substring(5, url.search(/[;,]/));
      A().saveBase64File(nameFor(name, type), type, url.indexOf(';base64,') > 0 ? url : 'data:' + type + ';base64,' + btoa(unescape(decodeURIComponent(url.substring(url.indexOf(',') + 1)))));
      return true;
    }
    if (blobs[url]) { saveBlob(blobs[url], name); return true; }
    fetch(url).then(function(r){ return r.blob(); }).then(function(b){ saveBlob(b, name); })
      .catch(function(){ A().toast('Download failed'); });
    return true;
  }
  function isFile(h){ return typeof h === 'string' && (h.indexOf('blob:') === 0 || h.indexOf('data:') === 0); }
  document.addEventListener('click', function(e){
    var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    if (a && isFile(a.href) && save(a.href, a.getAttribute('download'))) { e.preventDefault(); e.stopImmediatePropagation(); }
  }, true);
  var ac = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function(){
    if (isFile(this.href) && save(this.href, this.getAttribute('download'))) return;
    return ac.call(this);
  };
  var de = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function(ev){
    if (this instanceof HTMLAnchorElement && ev && ev.type === 'click' && !this.isConnected && isFile(this.href) && save(this.href, this.getAttribute('download'))) return false;
    return de.call(this, ev);
  };
  var wo = window.open;
  window.open = function(u){ if (isFile(u) && save(u, null)) return null; return wo.apply(window, arguments); };
  // File System Access API polyfill (WebView has none): collect writes, save on close.
  if (!window.showSaveFilePicker) window.showSaveFilePicker = function(opts){
    var name = (opts && opts.suggestedName) || 'file';
    return Promise.resolve({ kind: 'file', name: name, createWritable: function(){
      var parts = [];
      return Promise.resolve({
        write: function(d){ parts.push(d && d.data !== undefined ? d.data : d); return Promise.resolve(); },
        close: function(){ saveBlob(new Blob(parts), name); return Promise.resolve(); },
        abort: function(){ parts = []; return Promise.resolve(); }
      });
    }});
  };
  ${if (proxyHttp) PROXY_JS else ""}
})();
"""

    // http:// requests from the https asset origin are mixed content; route them through the native proxy.
    private const val PROXY_JS = """
  (function(){
  // Only our own local pages are https-with-http-subresources; remote sites keep their own networking.
  if (location.origin !== 'https://appassets.androidplatform.net') return;
  var P = 'https://appassets.androidplatform.net/__fhta_proxy?u=';
  var MAXB = 1500000;
  function abs(u){ try { return new URL(u, location.href).href; } catch(e){ return null; } }
  function isHttp(u){ var a = abs(u); return !!a && a.indexOf('http://') === 0; }
  function px(u){ var a = abs(u); return a && a.indexOf('http://') === 0 ? P + encodeURIComponent(a) : u; }
  function b64(buf){ var b = new Uint8Array(buf), s = '', i; for (i = 0; i < b.length; i += 32768) s += String.fromCharCode.apply(null, b.subarray(i, i + 32768)); return btoa(s); }
  // Request bodies are invisible to shouldInterceptRequest, so they travel base64 in the query (b=).
  function bodyBytes(body){
    if (body == null) return Promise.resolve(null);
    if (typeof body === 'string') return Promise.resolve(new TextEncoder().encode(body).buffer);
    if (body instanceof URLSearchParams) return Promise.resolve(new TextEncoder().encode(body.toString()).buffer);
    if (body instanceof ArrayBuffer) return Promise.resolve(body);
    if (ArrayBuffer.isView(body)) return Promise.resolve(body.buffer.slice(body.byteOffset, body.byteOffset + body.byteLength));
    if (body instanceof Blob) return body.arrayBuffer();
    if (body instanceof FormData) return new Response(body).arrayBuffer();
    return Promise.resolve(new TextEncoder().encode(String(body)).buffer);
  }
  function withBody(url, buf){
    if (!buf || !buf.byteLength) return url;
    if (buf.byteLength > MAXB) throw new TypeError('Request body too large for the http:// bridge (1.5 MB); use FreeApp.http');
    return url + '&b=' + encodeURIComponent(b64(buf));
  }
  var of = window.fetch;
  window.fetch = function(input, init){
    var url = (typeof input === 'string' || input instanceof URL) ? String(input) : (input && input.url);
    if (!url || !isHttp(url)) return of.call(window, input, init);
    init = init || {};
    var method = (init.method || (input && input.method) || 'GET').toUpperCase();
    var target = px(url);
    if (method === 'GET' || method === 'HEAD') return of.call(window, input instanceof Request ? new Request(target, input) : target, init);
    var body = init.body !== undefined ? init.body : (input instanceof Request ? input.clone().arrayBuffer() : null);
    var ct = (init.headers && (init.headers['Content-Type'] || init.headers['content-type'])) || (body instanceof URLSearchParams ? 'application/x-www-form-urlencoded;charset=UTF-8' : null);
    return Promise.resolve(body).then(bodyBytes).then(function(buf){
      var next = {}; for (var k in init) next[k] = init[k];
      delete next.body; next.method = method;
      if (ct) { var h = new Headers(init.headers || {}); h.set('Content-Type', ct); next.headers = h; }
      return of.call(window, withBody(target, buf), next);
    });
  };
  var xo = XMLHttpRequest.prototype.open, xs = XMLHttpRequest.prototype.send, xh = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function(m, u){
    var a = Array.prototype.slice.call(arguments);
    this.__fhta = isHttp(String(u)) ? { a: a.slice(), headers: [] } : null;
    if (this.__fhta) a[1] = px(String(u));
    return xo.apply(this, a);
  };
  XMLHttpRequest.prototype.setRequestHeader = function(k, v){ if (this.__fhta) this.__fhta.headers.push([k, v]); return xh.call(this, k, v); };
  XMLHttpRequest.prototype.send = function(body){
    var st = this.__fhta, m = st && String(st.a[0]).toUpperCase();
    if (!st || body == null || m === 'GET' || m === 'HEAD') return xs.call(this, body);
    var x = this;
    // Synchronous XHR can't wait for Blob reads; strings and buffers are converted inline.
    function go(buf){
      var a = st.a.slice(); a[1] = withBody(px(String(a[1])), buf);
      xo.apply(x, a); st.headers.forEach(function(h){ xh.call(x, h[0], h[1]); });
      if (typeof body === 'string' && !st.headers.some(function(h){ return /^content-type$/i.test(h[0]); })) xh.call(x, 'Content-Type', 'text/plain;charset=UTF-8');
      return xs.call(x, null);
    }
    if (typeof body === 'string') return go(new TextEncoder().encode(body).buffer);
    if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return go(ArrayBuffer.isView(body) ? body.buffer.slice(body.byteOffset, body.byteOffset + body.byteLength) : body);
    bodyBytes(body).then(go);
  };
  var tags = [HTMLImageElement, HTMLMediaElement, HTMLSourceElement, HTMLScriptElement, HTMLIFrameElement, HTMLEmbedElement, HTMLTrackElement];
  tags.forEach(function(C){
    if (!C) return;
    var d = Object.getOwnPropertyDescriptor(C.prototype, 'src'); if (!d || !d.set) return;
    Object.defineProperty(C.prototype, 'src', { get: d.get, set: function(v){ d.set.call(this, px(String(v))); }, configurable: true });
  });
  var sa = Element.prototype.setAttribute;
  Element.prototype.setAttribute = function(n, v){
    var ln = String(n).toLowerCase();
    if ((ln === 'src' || ln === 'poster' || (ln === 'href' && this.tagName === 'LINK')) && isHttp(String(v))) v = px(String(v));
    return sa.call(this, n, v);
  };
  // Elements inserted as HTML strings (innerHTML, insertAdjacentHTML) bypass the setters above.
  new MutationObserver(function(list){
    list.forEach(function(r){ r.addedNodes.forEach(function(n){
      if (n.nodeType !== 1) return;
      [n].concat(Array.prototype.slice.call(n.querySelectorAll ? n.querySelectorAll('[src],[poster],link[href]') : [])).forEach(function(e){
        ['src', 'poster'].concat(e.tagName === 'LINK' ? ['href'] : []).forEach(function(att){
          var v = e.getAttribute && e.getAttribute(att); if (v && v.indexOf('http://') === 0) sa.call(e, att, px(v));
        });
      });
    }); });
  }).observe(document.documentElement || document, { childList: true, subtree: true });
  })();
"""
}

/** Server-side rewrite of http:// sub-resources written directly in local HTML (src, poster, stylesheet href). */
object ProxyRewrite {
    private val ATTR = Regex("""(\s(?:src|poster|data-src)\s*=\s*)(["'])(http://[^"'\s>]+)\2""", RegexOption.IGNORE_CASE)
    private val LINK = Regex("""<link\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val HREF = Regex("""(\shref\s*=\s*)(["'])(http://[^"'\s>]+)\2""", RegexOption.IGNORE_CASE)
    private fun px(u: String) = "/__fhta_proxy?u=" + android.net.Uri.encode(android.text.Html.fromHtml(u, 0).toString())
    fun html(src: String): String {
        if (!src.contains("http://")) return src
        val a = ATTR.replace(src) { m -> m.groupValues[1] + m.groupValues[2] + px(m.groupValues[3]) + m.groupValues[2] }
        return LINK.replace(a) { tag -> HREF.replace(tag.value) { m -> m.groupValues[1] + m.groupValues[2] + px(m.groupValues[3]) + m.groupValues[2] } }
    }
}

/** Native HTTP used by the cleartext proxy and by FreeApp.http (CORS-free). */
object NativeHttp {
    private val HOP = setOf("transfer-encoding", "connection", "keep-alive", "content-encoding", "content-length",
        "access-control-allow-origin", "access-control-allow-credentials", "access-control-allow-headers", "access-control-allow-methods")
    private val CORS = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Allow-Methods" to "GET, POST, PUT, PATCH, DELETE, HEAD, OPTIONS",
        "Access-Control-Allow-Headers" to "*",
        "Access-Control-Expose-Headers" to "*",
    )

    class Result(val status: Int, val reason: String, val headers: Map<String, String>, val mime: String, val charset: String?, val body: InputStream)

    /** Loopback, link-local, RFC 1918 and IPv6 unique-local addresses: never reachable from web content unless configured. */
    private fun isPrivate(a: java.net.InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isAnyLocalAddress) return true
        val b = a.address
        return b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc
    }

    private fun checkTarget(u: URL, allowPrivate: Boolean) {
        if (u.protocol != "http" && u.protocol != "https") throw SecurityException("unsupported scheme")
        if (allowPrivate) return
        val host = u.host ?: throw SecurityException("no host")
        if (java.net.InetAddress.getAllByName(host).any(::isPrivate)) throw SecurityException("private address blocked")
    }

    fun open(url: String, method: String, headers: Map<String, String>, body: ByteArray?, userAgent: String?, timeoutMs: Int = 20000, allowPrivate: Boolean = false): Result {
        var current = URL(url)
        var redirects = 0
        var curMethod = method.uppercase()
        var curBody = body
        val curHeaders = LinkedHashMap(headers)
        while (true) {
            checkTarget(current, allowPrivate)
            val c = current.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false // follow manually so http<->https hops work
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.requestMethod = curMethod
            for ((k, v) in curHeaders) if (k.lowercase() !in setOf("host", "origin", "referer", "accept-encoding", "content-length")) c.setRequestProperty(k, v)
            c.setRequestProperty("Accept-Encoding", "gzip, deflate")
            if (!userAgent.isNullOrBlank()) c.setRequestProperty("User-Agent", userAgent)
            if (curBody != null && curMethod !in setOf("GET", "HEAD")) { c.doOutput = true; c.outputStream.use { it.write(curBody) } }
            val code = c.responseCode
            if (code in 300..399 && redirects < 5) {
                val loc = c.getHeaderField("Location")
                if (loc != null) {
                    val next = URL(current, loc)
                    // Credentials never follow a redirect to another host; 301/302/303 become GET like a browser.
                    if (!next.host.equals(current.host, true)) curHeaders.keys.removeAll { it.lowercase() == "authorization" || it.lowercase() == "cookie" }
                    if (code in setOf(301, 302, 303) && curMethod != "HEAD") { curMethod = "GET"; curBody = null; curHeaders.keys.removeAll { it.lowercase() == "content-type" } }
                    current = next; redirects++; c.disconnect(); continue
                }
            }
            val raw = (if (code >= 400) c.errorStream else c.inputStream) ?: ByteArrayInputStream(ByteArray(0))
            val stream = when (c.contentEncoding?.lowercase()) {
                "gzip" -> GZIPInputStream(raw)
                "deflate" -> InflaterInputStream(raw)
                else -> raw
            }
            val type = c.contentType ?: "application/octet-stream"
            val mime = type.substringBefore(';').trim()
            val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE).find(type)?.groupValues?.get(1)?.trim()
            val out = LinkedHashMap<String, String>()
            c.headerFields.forEach { (k, v) -> if (k != null && k.lowercase() !in HOP && v.isNotEmpty()) out[k] = v.joinToString(", ") }
            out.putAll(CORS)
            return Result(code, c.responseMessage ?: "OK", out, mime, charset, stream)
        }
    }

    /** shouldInterceptRequest handler for /__fhta_proxy?u=http://…[&b=base64 body] (any method). */
    fun proxy(request: WebResourceRequest, userAgent: String?, allowed: Boolean = true, allowPrivate: Boolean = false): WebResourceResponse {
        if (!allowed) return error(403, "origin") // only the app's own pages may use the proxy
        if (request.method.equals("OPTIONS", true)) return WebResourceResponse("text/plain", "utf-8", 204, "No Content", CORS, ByteArrayInputStream(ByteArray(0)))
        val target = request.url.getQueryParameter("u") ?: return error(400, "missing url")
        if (!target.startsWith("http://") && !target.startsWith("https://")) return error(400, "bad url")
        return try {
            val body = request.url.getQueryParameter("b")?.let { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }
            val r = open(target, request.method, request.requestHeaders, body, userAgent, allowPrivate = allowPrivate)
            val binary = !(r.mime.startsWith("text/") || r.mime.contains("json") || r.mime.contains("javascript") || r.mime.contains("xml") || r.mime.contains("mpegurl"))
            val reason = r.reason.ifBlank { "OK" }
            // HLS playlists list segment URLs; rewrite http:// ones so they come back through us.
            if (r.mime.contains("mpegurl") || target.substringBefore('?').endsWith(".m3u8")) {
                val text = r.body.bufferedReader().use { it.readText() }
                val base = URL(target)
                val rewritten = text.lines().joinToString("\n") { line ->
                    if (line.isBlank() || line.startsWith("#")) line
                    else {
                        val abs = URL(base, line.trim()).toString()
                        if (abs.startsWith("http://")) "/__fhta_proxy?u=" + android.net.Uri.encode(abs) else abs
                    }
                }
                return WebResourceResponse(r.mime, "utf-8", r.status, reason, r.headers, rewritten.byteInputStream())
            }
            WebResourceResponse(r.mime, if (binary) null else (r.charset ?: "utf-8"), r.status, reason, r.headers, r.body)
        } catch (e: Exception) {
            error(502, e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }

    private fun error(code: Int, msg: String) =
        WebResourceResponse("text/plain", "utf-8", code, when (code) { 400 -> "Bad Request"; 403 -> "Forbidden"; else -> "Bad Gateway" }, CORS, msg.byteInputStream())

    /** FreeApp.http: full request incl. body; response body as text or base64. */
    fun request(json: String, userAgent: String?, allowPrivate: Boolean = false): JSONObject {
        val o = JSONObject(json)
        val headers = HashMap<String, String>()
        o.optJSONObject("headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
        val body = when {
            o.has("bodyBase64") -> android.util.Base64.decode(o.getString("bodyBase64"), android.util.Base64.DEFAULT)
            o.has("body") -> o.getString("body").toByteArray()
            else -> null
        }
        val r = open(o.getString("url"), o.optString("method", "GET"), headers, body, userAgent, o.optInt("timeout", 20000), allowPrivate)
        val bytes = r.body.use { s -> s.readBytes().also { require(it.size <= 32 * 1024 * 1024) { "Response too large" } } }
        val res = JSONObject().put("status", r.status).put("ok", r.status in 200..299).put("headers", JSONObject(r.headers as Map<*, *>)).put("type", r.mime)
        val textual = r.mime.startsWith("text/") || r.mime.contains("json") || r.mime.contains("xml") || r.mime.contains("javascript")
        return if (textual && !o.optBoolean("binary")) res.put("body", String(bytes, charset(r.charset ?: "UTF-8")))
        else res.put("bodyBase64", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
    }
}
