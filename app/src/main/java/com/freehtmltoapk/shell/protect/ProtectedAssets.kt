package com.freehtmltoapk.shell.protect

import android.content.res.AssetManager
import android.util.LruCache
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream

/**
 * Opens bundled web files, decrypting the ones the builder protected ("Protect my app's code").
 * Plain files (media, and everything in apps built without protection or by older builders) are
 * streamed untouched. Small protected files are kept decrypted in memory, because pages are served
 * with no-cache and the WebView asks for the same script or stylesheet again on every navigation.
 */
class ProtectedAssets(private val assets: AssetManager, private val key: ByteArray?) {
    private companion object {
        const val SMALL = 256 * 1024       // packed size up to which a file is cached
        const val CACHE_BYTES = 4 * 1024 * 1024
    }

    private val cache = object : LruCache<String, ByteArray>(CACHE_BYTES) {
        override fun sizeOf(k: String, v: ByteArray) = v.size + 64
    }

    /** The file's plaintext, or null when it is missing or cannot be opened (wrong key, edited file). */
    fun open(path: String): InputStream? {
        cache.get(path)?.let { return ByteArrayInputStream(it) }
        val raw = try { assets.open(path) } catch (e: IOException) { return null }
        try {
            val head = ByteArray(5)
            val n = AssetCipher.readFully(raw, head, head.size)
            val stream = PushbackInputStream(raw, head.size).apply { unread(head, 0, n) }
            if (!AssetCipher.isProtected(head, n)) return stream
            val k = key ?: run { stream.close(); return null }
            val small = runCatching { stream.available() }.getOrDefault(Int.MAX_VALUE) <= SMALL
            val plain = AssetCipher.open(stream, k)
            if (!small) return plain
            val bytes = plain.use { it.readBytes() }
            cache.put(path, bytes)
            return ByteArrayInputStream(bytes)
        } catch (e: IOException) {
            runCatching { raw.close() }
            return null
        }
    }
}
