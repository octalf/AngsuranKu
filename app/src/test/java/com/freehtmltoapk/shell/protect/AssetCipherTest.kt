package com.freehtmltoapk.shell.protect

import com.freehtmltoapk.core.AssetProtector
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shell's reader against both writers: the on-device packer (apkcore AssetProtector, called
 * directly) and the website Worker (through apkcore/src/test/resources/fhte-vectors.txt).
 */
class AssetCipherTest {
    private val key = ByteArray(32) { it.toByte() }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun pattern(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }
    private fun decrypt(blob: ByteArray, k: ByteArray = key) = AssetCipher.open(ByteArrayInputStream(blob), k).use { it.readBytes() }
    private fun vectors() = listOf("../apkcore/src/test/resources/fhte-vectors.txt", "apkcore/src/test/resources/fhte-vectors.txt").map(::File).first { it.isFile }
        .readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split("|") }

    /** Hands out one to three bytes per read, like a slow asset stream. */
    private class Trickle(private val b: ByteArray) : InputStream() {
        private var p = 0
        override fun read() = if (p < b.size) b[p++].toInt() and 0xFF else -1
        override fun read(out: ByteArray, off: Int, len: Int): Int {
            if (p >= b.size) return -1
            val n = minOf(len, 1 + p % 3, b.size - p)
            System.arraycopy(b, p, out, off, n); p += n
            return n
        }
    }

    @Test
    fun roundTripWithThePacker() {
        val script = "function f(){return 'some script text';}\n".repeat(9000).toByteArray()
        for (data in listOf(ByteArray(0), "<h1>Hello ✓</h1>".toByteArray(), script, pattern(65535), pattern(65536), pattern(65537), pattern(131072), pattern(200000))) {
            for (deflate in listOf(true, false)) {
                val blob = AssetProtector.encrypt(data, key, deflate)
                assertTrue(AssetCipher.isProtected(blob, blob.size))
                assertArrayEquals("${data.size} bytes, deflate=$deflate", data, decrypt(blob))
            }
        }
    }

    @Test
    fun shortReadsFromTheSource() {
        val data = pattern(70000)
        assertArrayEquals(data, AssetCipher.open(Trickle(AssetProtector.encrypt(data, key, false)), key).use { it.readBytes() })
    }

    @Test
    fun readsWhatTheWorkerWrote() {
        val v = vectors()
        val deflated = v.first { it[0] == "deflated" }
        assertArrayEquals(unhex(deflated[2]), decrypt(unhex(deflated[3]), unhex(deflated[1])))
        val k = v.first { it[0] == "key" }
        assertArrayEquals(unhex(k[4]), AssetCipher.key(k[2], k[3], k[1]))
        assertFalse(unhex(k[4]).contentEquals(AssetCipher.key(k[2], k[3], k[1] + "x")))
    }

    @Test
    fun keyFromThePackersShares() {
        val k = AssetProtector.newKey("com.example.app")
        assertArrayEquals(k.key, AssetCipher.key(k.p1, k.p2, "com.example.app"))
        assertArrayEquals("<p>x</p>".toByteArray(), decrypt(AssetProtector.encrypt("<p>x</p>".toByteArray(), k.key), AssetCipher.key(k.p1, k.p2, "com.example.app")!!))
        // A config without (or with broken) shares means "built without protection".
        assertNull(AssetCipher.key("", "", "com.example.app"))
        assertNull(AssetCipher.key("zz".repeat(32), k.p2, "com.example.app"))
        assertNull(AssetCipher.key(k.p1.dropLast(2), k.p2, "com.example.app"))
    }

    @Test
    fun wrongKeyFails() {
        val other = key.clone().also { it[31] = 99 }
        for (deflate in listOf(true, false)) {
            val blob = AssetProtector.encrypt(pattern(1000), key, deflate)
            assertThrows(IOException::class.java) { decrypt(blob, other) }
        }
        // Another app's key (same shares, different package) does not open the file either.
        val k = AssetProtector.newKey("com.example.app")
        val blob = AssetProtector.encrypt("<p>x</p>".toByteArray(), k.key)
        assertThrows(IOException::class.java) { decrypt(blob, AssetCipher.key(k.p1, k.p2, "com.example.other")!!) }
    }

    @Test
    fun editedOrCutFilesFail() {
        val blob = AssetProtector.encrypt(pattern(150000), key, false)
        val step = 65536 + 16
        assertThrows(IOException::class.java) { decrypt(blob.clone().also { it[100] = (it[100] + 1).toByte() }) }
        assertThrows(IOException::class.java) { decrypt(blob.clone().also { it[blob.size - 1] = (it[blob.size - 1] + 1).toByte() }) }
        assertThrows("cut after a whole chunk", IOException::class.java) { decrypt(blob.copyOf(14 + step)) }
        assertThrows("cut mid-chunk", IOException::class.java) { decrypt(blob.copyOf(blob.size - 5)) }
        assertThrows("header only", IOException::class.java) { decrypt(blob.copyOf(14)) }
        val swapped = blob.clone()
        System.arraycopy(blob, 14 + step, swapped, 14, step); System.arraycopy(blob, 14, swapped, 14 + step, step)
        assertThrows("reordered chunks", IOException::class.java) { decrypt(swapped) }
    }

    @Test
    fun plainFilesAreNotMistakenForProtectedOnes() {
        for (s in listOf("<!doctype html>", "FHTML is fun", "FHT", "", "FHTE\u0002 future version")) {
            val b = s.toByteArray(Charsets.ISO_8859_1)
            assertFalse(s, AssetCipher.isProtected(b, b.size))
        }
        assertThrows(IOException::class.java) { decrypt("<!doctype html><title>plain</title>".toByteArray()) }
        assertEquals(14, AssetCipher.HEADER)
    }

    @Test
    fun largeFileIsStreamedInChunks() {
        // 3 MB of text: reading the first bytes must not need the whole file.
        val data = ByteArray(3 * 1024 * 1024) { ('a' + it % 26).code.toByte() }
        val blob = AssetProtector.encrypt(data, key, false)
        var consumed = 0
        val counting = object : ByteArrayInputStream(blob) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, len).also { if (it > 0) consumed += it }
            override fun read() = super.read().also { if (it >= 0) consumed++ }
        }
        AssetCipher.open(counting, key).use { s ->
            val first = ByteArray(100)
            assertEquals(100, AssetCipher.readFully(s, first, 100))
            assertArrayEquals(data.copyOf(100), first)
            assertTrue("read $consumed bytes for the first 100", consumed < 200_000)
        }
    }
}
