package com.freehtmltoapk.shell

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/** Files from a server on the phone's own Wi-Fi with no internet (review 2026-12-21): fetched by the app itself. */
class LanDownloadTest {
    @Test fun onlyTheUsersOwnNetworkIsLocal() {
        for (u in listOf("http://192.168.1.20/film.mp4", "http://10.0.0.5:8080/a", "http://172.16.3.4/", "http://localhost:8000/x", "http://nas.local/a", "https://[fe80::1]/a"))
            assertTrue(u, LanDownload.isLocalUrl(u))
        for (u in listOf("https://example.com/a", "http://172.32.0.1/", "http://192.169.1.1/", "http://10.example.com/", "http://999.1.1.1/", "ftp://192.168.1.2/a", "blob:http://192.168.1.2/a", "", "fdroid.org"))
            assertFalse(u, LanDownload.isLocalUrl(u))
    }

    @Test fun fetchesThroughARedirectWithEachAddressesCookies() {
        val body = ByteArray(300_000) { (it * 31).toByte() }
        val seen = java.util.Collections.synchronizedList(ArrayList<String?>())
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (true) {
                val sock = try { server.accept() } catch (e: IOException) { break }
                sock.use {
                    val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile { l -> l.isNotEmpty() }.toList()
                    fun head(n: String) = lines.firstOrNull { l -> l.startsWith("$n:", true) }?.substringAfter(':')?.trim()
                    val path = lines.first().split(' ')[1]
                    if (path != "/no") seen += path + " " + head("Cookie") + " " + head("User-Agent")
                    val out = it.getOutputStream()
                    out.write((when (path) {
                        "/go" -> "HTTP/1.1 302 Found\r\nLocation: /film\r\nContent-Length: 0"
                        "/film" -> "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}"
                        else -> "HTTP/1.1 403 Forbidden\r\nContent-Length: 0"
                    } + "\r\nConnection: close\r\n\r\n").toByteArray())
                    if (path == "/film") out.write(body)
                    out.flush()
                }
            }
        }.apply { isDaemon = true }.start()
        server.use {
            val base = "http://127.0.0.1:${server.localPort}"
            val c = LanDownload.open("$base/go", "Agent") { if (it.endsWith("/go")) "a=1" else "b=2" }
            assertArrayEquals(body, c.inputStream.use { it.readBytes() })
            assertEquals(listOf("/go a=1 Agent", "/film b=2 Agent"), seen)
            assertThrows(IOException::class.java) { LanDownload.open("$base/no", null) { null } }
        }
    }
}
