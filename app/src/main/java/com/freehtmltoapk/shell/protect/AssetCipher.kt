package com.freehtmltoapk.shell.protect

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Reader for the builders' protected web files ("FHTE" v1; writers: apkcore AssetProtector and
 * website/worker/lib/protect.js; notes: docs/APP_PROTECTION.md). Pure JVM, no Android classes.
 *
 *   "FHTE" | 0x01 | flags (bit0: raw-deflated) | 8-byte nonce prefix | AES-256-GCM chunks (64 KiB + tag),
 *   chunk i: nonce = prefix || BE32(i), AAD = 1 for the last chunk, else 0.
 */
object AssetCipher {
    const val HEADER = 14
    private const val CHUNK = 65536
    private const val TAG = 16

    /** True when [head] (the first [n] >= 5 bytes of a file) starts a protected file. */
    fun isProtected(head: ByteArray, n: Int) =
        n >= 5 && head[0] == 'F'.code.toByte() && head[1] == 'H'.code.toByte() && head[2] == 'T'.code.toByte() && head[3] == 'E'.code.toByte() && head[4] == 1.toByte()

    /** key = p1 XOR p2 XOR SHA-256("fhta-assets-v1:" + package); null when the config carries no key. */
    fun key(p1: String, p2: String, packageName: String): ByteArray? {
        val a = unhex(p1) ?: return null
        val b = unhex(p2) ?: return null
        if (a.size != 32 || b.size != 32) return null
        val mask = MessageDigest.getInstance("SHA-256").digest("fhta-assets-v1:$packageName".toByteArray())
        return ByteArray(32) { (a[it].toInt() xor b[it].toInt() xor mask[it].toInt()).toByte() }
    }

    /**
     * Plaintext stream over a protected file; [source] is positioned at byte 0. Decrypts chunk by
     * chunk as it is read. A wrong key or an edited file fails with IOException, never bad data.
     */
    fun open(source: InputStream, key: ByteArray): InputStream {
        val head = ByteArray(HEADER)
        if (readFully(source, head, HEADER) != HEADER || !isProtected(head, HEADER)) throw IOException("Not a protected file")
        val chunks = Chunks(source, SecretKeySpec(key, "AES"), head.copyOfRange(6, 14))
        if (head[5].toInt() and 1 == 0) return chunks
        return object : InflaterInputStream(chunks, Inflater(true), 8192) {
            // InflaterInputStream answers 0/1; callers use this as a size hint, so give the packed bytes left.
            override fun available() = chunks.available()
            override fun close() { try { super.close() } finally { inf.end() } }
        }
    }

    private class Chunks(private val src: InputStream, private val key: SecretKeySpec, private val prefix: ByteArray) : InputStream() {
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val packed = ByteArray(CHUNK + TAG)
        private var plain = ByteArray(0)
        private var pos = 0
        private var index = 0
        private var ahead = -2 // next byte of the source, -1 at its end, -2 not read yet
        private var done = false

        private fun fill(): Boolean {
            if (done) return false
            var n = 0
            if (ahead >= 0) { packed[0] = ahead.toByte(); n = 1 }
            n += readFully(src, packed, packed.size - n, n)
            ahead = if (n == packed.size) src.read() else -1
            val last = ahead < 0
            if (n < TAG) throw IOException("Protected file is cut short")
            val nonce = prefix + byteArrayOf((index ushr 24).toByte(), (index ushr 16).toByte(), (index ushr 8).toByte(), index.toByte())
            try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
                cipher.updateAAD(byteArrayOf(if (last) 1 else 0))
                plain = cipher.doFinal(packed, 0, n)
            } catch (e: java.security.GeneralSecurityException) {
                throw IOException("Protected file could not be opened", e)
            }
            pos = 0; index++; done = last
            return true
        }

        override fun read(): Int {
            while (pos >= plain.size) if (!fill()) return -1
            return plain[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= plain.size) if (!fill()) return -1
            val take = minOf(len, plain.size - pos)
            System.arraycopy(plain, pos, b, off, take)
            pos += take
            return take
        }

        override fun available() = (plain.size - pos) + runCatching { src.available() }.getOrDefault(0)
        override fun close() = src.close()
    }

    /** Reads up to [n] bytes into [buf] at [off], looping past short reads. Returns the count read. */
    fun readFully(s: InputStream, buf: ByteArray, n: Int, off: Int = 0): Int {
        var got = 0
        while (got < n) { val r = s.read(buf, off + got, n - got); if (r < 0) break; got += r }
        return got
    }

    private fun unhex(s: String): ByteArray? {
        if (s.isEmpty() || s.length % 2 != 0) return null
        return runCatching { ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }.getOrNull()
    }
}
