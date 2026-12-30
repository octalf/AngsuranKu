package com.freehtmltoapk.shell

import java.net.HttpURLConnection
import java.net.URL

/** The one HTTP call of FreeApp.notifyUser (PushManager.notifyUser), on the push thread. */
internal object NotifyUser {
    /** POSTs [json] to [url]; the status and the answer's text. Throws IOException when there is no connection. */
    fun post(url: String, json: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15_000; c.readTimeout = 20_000
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
            return code to text
        } finally { c.disconnect() }
    }
}
