package com.freehtmltoapk.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadNamesTest {
    private val ext = mapOf("application/pdf" to "pdf", "image/png" to "png", "application/zip" to "zip",
        "application/vnd.android.package-archive" to "apk", "text/html" to "html", "application/octet-stream" to "bin")
    private val mime = ext.entries.associate { (k, v) -> v to k }
    private fun name(url: String, cd: String?, m: String?) = DownloadNames.fileName(url, cd, m, { ext[it] }, { mime[it] })

    @Test fun apkServedAsOctetStreamKeepsApk() {
        // The reported case: Instagram-v452.apk was saved as Instagram-v452.bin.
        assertEquals("Instagram-v452.apk", name("https://cdn.example.com/files/Instagram-v452.apk?token=abc", null, "application/octet-stream"))
        assertEquals("Instagram-v452.apk", name("https://cdn.example.com/dl", "attachment; filename=\"Instagram-v452.apk\"", "application/octet-stream"))
        assertEquals("Instagram-v452.apk", name("https://cdn.example.com/dl", "attachment; filename=Instagram-v452.apk", "binary/octet-stream"))
        assertEquals("app.apk", name("https://x.com/app.apk", null, "application/force-download"))
        assertEquals("app.apk", name("https://x.com/app.apk", null, null))
        assertEquals("app.apk", name("https://x.com/app.apk", null, ""))
    }

    @Test fun otherPackageFormatsAreKept() {
        assertEquals("YouTube.xapk", name("https://x.com/YouTube.xapk", null, "application/octet-stream"))
        assertEquals("bundle.apks", name("https://x.com/get", "attachment; filename=\"bundle.apks\"", "application/zip"))
        assertEquals("game.obb", name("https://x.com/game.obb", null, "application/octet-stream"))
    }

    @Test fun rfc5987FilenameWins() {
        assertEquals("Müzik.apk", name("https://x.com/dl", "attachment; filename=\"Muzik.apk\"; filename*=UTF-8''M%C3%BCzik.apk", "application/octet-stream"))
        assertEquals("Ödev raporu.pdf", name("https://x.com/dl", "attachment; filename*=utf-8''%C3%96dev%20raporu.pdf", "application/pdf"))
    }

    @Test fun urlSegmentIsDecoded() {
        assertEquals("İnstagram Piko.apk", name("https://x.com/a/%C4%B0nstagram%20Piko.apk", null, "application/octet-stream"))
    }

    @Test fun scriptNamesGetTheRealType() {
        assertEquals("download.pdf", name("https://x.com/download.php?id=4", null, "application/pdf"))
        assertEquals("report.pdf", name("https://x.com/report.bin", null, "application/pdf"))
        assertEquals("invoice.pdf", name("https://x.com/invoice", null, "application/pdf"))
    }

    @Test fun genericTypeAddsNoBinExtension() {
        assertEquals("file", name("https://x.com/file", null, "application/octet-stream"))
        assertEquals("download", name("https://x.com/", null, "application/octet-stream"))
    }

    @Test fun unsafeCharactersAreRemoved() {
        assertEquals("evil.apk", name("https://x.com/dl", "attachment; filename=\"../../evil.apk\"", null))
        assertEquals("a_b.apk", name("https://x.com/dl", "attachment; filename=\"a:b.apk\"", null))
    }

    @Test fun mimeForSaving() {
        assertEquals(DownloadNames.APK_MIME, DownloadNames.mimeFor("x.apk", "application/octet-stream"))
        assertEquals(DownloadNames.APK_MIME, DownloadNames.mimeFor("x.apk", "text/plain"))
        assertEquals("application/pdf", DownloadNames.mimeFor("x.pdf", "application/octet-stream"))
        assertEquals("image/png", DownloadNames.mimeFor("x.png", "image/png"))
        assertEquals("application/octet-stream", DownloadNames.mimeFor("x.weird", null))
    }
}
