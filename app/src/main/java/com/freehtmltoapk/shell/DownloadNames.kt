package com.freehtmltoapk.shell

/**
 * Picks the file name and type for a WebView download. Android's URLUtil.guessFileName replaces a
 * real extension with ".bin" whenever the server sends a generic type (application/octet-stream),
 * so "Instagram-v452.apk" was saved as "Instagram-v452.bin" and would not open as an installer.
 *
 * Order: Content-Disposition (filename* then filename), then the last URL path segment, then the
 * fallback name. A known extension is never replaced because of a generic MIME type; an extension is
 * only added when the name has none. Pure Kotlin so it is unit tested on the JVM.
 */
object DownloadNames {

    const val APK_MIME = "application/vnd.android.package-archive"

    /** Extensions we must keep even when the platform MIME table does not know them. */
    private val knownExt = mapOf(
        "apk" to APK_MIME, "apks" to "application/octet-stream", "xapk" to "application/octet-stream",
        "apkm" to "application/octet-stream", "aab" to "application/octet-stream", "obb" to "application/octet-stream",
        "zip" to "application/zip", "rar" to "application/vnd.rar", "7z" to "application/x-7z-compressed",
        "pdf" to "application/pdf", "mp3" to "audio/mpeg", "mp4" to "video/mp4", "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "gif" to "image/gif",
        "txt" to "text/plain", "csv" to "text/csv", "json" to "application/json",
    )

    fun isGeneric(mime: String?): Boolean {
        val m = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return m.isEmpty() || m == "application/octet-stream" || m.startsWith("binary/") ||
            m == "application/force-download" || m == "application/x-download" || m == "application/download" ||
            m == "application/unknown"
    }

    /**
     * @param extFromMime platform lookup (MimeTypeMap) of an extension for a MIME type.
     * @param mimeFromExt platform lookup of a MIME type for an extension.
     */
    fun fileName(
        url: String, contentDisposition: String?, mimeType: String?,
        extFromMime: (String) -> String? = { null }, mimeFromExt: (String) -> String? = { null },
    ): String {
        var name = fromDisposition(contentDisposition) ?: fromUrl(url) ?: "download"
        name = sanitize(name)
        val mime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        val ext = extensionOf(name)
        if (ext == null) {
            if (!isGeneric(mime)) extFromMime(mime)?.let { name = "$name.$it" }
        } else if (!isGeneric(mime) && ext in setOf("bin", "dat", "tmp", "htm", "html", "php", "asp", "aspx", "jsp", "cgi")) {
            // A server-side script name ("get.php") or a placeholder extension with a real type: use the type.
            val real = extFromMime(mime)
            if (real != null && real != ext && (mimeFromExt(ext) ?: knownExt[ext]) != mime) name = name.dropLast(ext.length) + real
        }
        return name.take(120)
    }

    /** The MIME type to save with: a real type from the name beats a generic server type. */
    fun mimeFor(name: String, mimeType: String?, mimeFromExt: (String) -> String? = { null }): String {
        val ext = extensionOf(name)
        val byExt = ext?.let { knownExt[it] ?: mimeFromExt(it) }
        if (ext == "apk") return APK_MIME
        val m = mimeType?.substringBefore(';')?.trim().orEmpty()
        return if (isGeneric(m)) byExt ?: "application/octet-stream" else m
    }

    fun extensionOf(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return null
        val e = name.substring(dot + 1).lowercase()
        return e.takeIf { it.length in 1..8 && it.all { c -> c.isLetterOrDigit() } }
    }

    fun sanitize(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        return base.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trim('.').ifBlank { "download" }
    }

    /** RFC 6266 / 5987: filename*=UTF-8''na%C3%AFve.apk wins over filename="x.apk". */
    fun fromDisposition(cd: String?): String? {
        if (cd.isNullOrBlank()) return null
        Regex("""filename\*\s*=\s*([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val charset = m.groupValues[1].ifBlank { "UTF-8" }
            val v = runCatching { percentDecode(m.groupValues[2].trim().trim('"'), charset) }.getOrNull()
            if (!v.isNullOrBlank()) return v
        }
        Regex("""filename\s*=\s*"((?:[^"\\]|\\.)*)"""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val v = m.groupValues[1].replace(Regex("""\\(.)"""), "$1")
            if (v.isNotBlank()) return if (v.contains('%')) runCatching { percentDecode(v, "UTF-8") }.getOrDefault(v) else v
        }
        Regex("""filename\s*=\s*([^;"]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val v = m.groupValues[1].trim()
            if (v.isNotBlank()) return if (v.contains('%')) runCatching { percentDecode(v, "UTF-8") }.getOrDefault(v) else v
        }
        return null
    }

    fun fromUrl(url: String): String? {
        if (url.startsWith("data:") || url.startsWith("blob:")) return null
        val path = url.substringBefore('#').substringBefore('?').substringAfter("://", url)
        val afterHost = if (url.contains("://")) path.substringAfter('/', "") else path
        val seg = afterHost.trimEnd('/').substringAfterLast('/')
        if (seg.isBlank()) return null
        return runCatching { percentDecode(seg, "UTF-8") }.getOrDefault(seg).ifBlank { null }
    }

    private fun percentDecode(s: String, charset: String): String {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length) {
                val hex = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) { out.write(hex); i += 3; continue }
            }
            out.write(c.toString().toByteArray(Charsets.UTF_8)); i++
        }
        return String(out.toByteArray(), runCatching { charset(charset) }.getOrDefault(Charsets.UTF_8))
    }
}
