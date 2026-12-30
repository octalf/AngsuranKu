package com.freehtmltoapk.shell

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads from a server on the phone's own network (http://192.168.…, a computer on the same Wi-Fi) while that
 * network has no internet. Android's download manager waits for a network with working internet, so the file never
 * started (review 2026-12-21, a film server at home). The app fetches such a file itself; every other download stays
 * with the download manager.
 */
internal object LanDownload {
    /** Loopback, RFC 1918, link-local, IPv6 local addresses and .local names. Text only: no DNS lookup. */
    fun isLocalHost(host: String?): Boolean {
        val h = host.orEmpty().lowercase().trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h == "::1") return true
        val v4 = h.split('.')
        if (v4.size == 4 && v4.all { p -> p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' } }) {
            val o = v4.map { it.toInt() }
            return o.all { it <= 255 } && (o[0] == 10 || o[0] == 127 || (o[0] == 172 && o[1] in 16..31) ||
                (o[0] == 192 && o[1] == 168) || (o[0] == 169 && o[1] == 254))
        }
        val word = if (h.contains(':')) h.substringBefore(':').toIntOrNull(16) ?: return false else return false
        return (word and 0xfe00) == 0xfc00 || (word and 0xffc0) == 0xfe80
    }

    fun isLocalUrl(url: String): Boolean = runCatching { URL(url) }.getOrNull()?.let { (it.protocol == "http" || it.protocol == "https") && isLocalHost(it.host) } == true

    /** True when Android has not confirmed internet on the network in use (or there is none: a server on the phone itself). */
    fun withoutInternet(ctx: Context): Boolean {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** A connected GET of [url]; redirects are followed with each address's own cookies. */
    fun open(url: String, userAgent: String?, cookies: (String) -> String?): HttpURLConnection {
        var current = URL(url)
        repeat(6) {
            val c = current.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000; c.readTimeout = 60_000
            c.setRequestProperty("Accept-Encoding", "identity")
            userAgent?.takeIf { it.isNotBlank() }?.let { c.setRequestProperty("User-Agent", it) }
            cookies(current.toString())?.takeIf { it.isNotBlank() }?.let { c.setRequestProperty("Cookie", it) }
            val code = c.responseCode
            if (code == 200) return c
            val next = c.getHeaderField("Location")
            c.disconnect()
            if (code !in setOf(301, 302, 303, 307, 308) || next.isNullOrBlank()) throw IOException("HTTP $code")
            current = URL(current, next)
        }
        throw IOException("too many redirects")
    }
}
