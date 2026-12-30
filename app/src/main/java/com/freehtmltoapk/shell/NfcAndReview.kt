package com.freehtmltoapk.shell

import android.net.Uri
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import com.google.android.play.core.review.ReviewManagerFactory
import org.json.JSONArray
import org.json.JSONObject

/**
 * NFC tag reading/writing with reader mode (no intent filters, works only while the app is open).
 * Results: window event "fhta:nfc" {id, ok, mode, tagId, techs, records[]}.
 */
class NfcHelper(private val activity: MainActivity) {

    private val adapter: NfcAdapter? get() = NfcAdapter.getDefaultAdapter(activity)
    private var active = false
    private var pendingId: String? = null
    private var session = 0

    fun status(): String = when {
        !activity.hasDeclared(android.Manifest.permission.NFC) -> "not_enabled_in_app"
        adapter == null -> "unsupported"
        adapter?.isEnabled != true -> "disabled"
        else -> "ready"
    }

    private val flags = NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or
        NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NFC_BARCODE

    fun read(id: String) = listen(id) { tag -> describe(tag, "read") }

    /** [recordsJson]: [{type:"text"|"uri"|"mime", value:"…", mime?:"…", lang?:"en"}]. */
    fun write(id: String, recordsJson: String) {
        val message = try { buildMessage(JSONArray(recordsJson)) } catch (e: Exception) {
            activity.dispatchEvent("fhta:nfc", JSONObject().put("id", id).put("ok", false).put("error", "bad_records")); return
        }
        listen(id) { tag ->
            val ndef = Ndef.get(tag)
            if (ndef != null) {
                ndef.connect()
                try {
                    if (!ndef.isWritable) return@listen JSONObject().put("ok", false).put("error", "read_only")
                    if (ndef.maxSize < message.toByteArray().size) return@listen JSONObject().put("ok", false).put("error", "too_large")
                    ndef.writeNdefMessage(message)
                } finally { runCatching { ndef.close() } }
            } else {
                val formatable = NdefFormatable.get(tag) ?: return@listen JSONObject().put("ok", false).put("error", "not_ndef")
                formatable.connect()
                try { formatable.format(message) } finally { runCatching { formatable.close() } }
            }
            describe(tag, "write").put("written", message.records.size)
        }
    }

    /** UI thread only (callers hop there). One listener at a time; a newer read/write answers the older one with "replaced". */
    private fun listen(id: String, onTag: (Tag) -> JSONObject) = activity.runOnUiThread {
        val a = adapter
        val st = status()
        if (st != "ready" || a == null) { answer(id, JSONObject().put("ok", false).put("error", st)); return@runOnUiThread }
        stop("replaced")
        // enableReaderMode throws unless the activity is in the foreground (JS timers keep running in the background).
        if (!activity.isActivityResumed) { answer(id, JSONObject().put("ok", false).put("error", "not_in_foreground")); return@runOnUiThread }
        val token = ++session
        try {
            a.enableReaderMode(activity, { tag ->
                // Binder thread: do the tag I/O here, then settle state on the UI thread for this session only.
                val result = try { onTag(tag) } catch (e: Exception) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName) }
                activity.runOnUiThread {
                    if (token != session || pendingId != id) return@runOnUiThread
                    pendingId = null
                    disable()
                    answer(id, result)
                }
            }, flags, null)
            active = true
            pendingId = id
        } catch (e: Exception) {
            answer(id, JSONObject().put("ok", false).put("error", e.javaClass.simpleName))
        }
    }

    private fun answer(id: String, detail: JSONObject) = activity.dispatchEvent("fhta:nfc", detail.put("id", id))

    private fun disable() {
        if (!active) return
        active = false
        runCatching { adapter?.disableReaderMode(activity) }
    }

    /** UI thread. Stops listening; a still-waiting read/write is answered with {ok:false, error:[reason]}. */
    fun stop(reason: String = "stopped") {
        session++
        disable()
        pendingId?.let { answer(it, JSONObject().put("ok", false).put("error", reason)) }
        pendingId = null
    }

    private fun describe(tag: Tag, mode: String): JSONObject {
        val out = JSONObject().put("ok", true).put("mode", mode)
            .put("tagId", tag.id.joinToString("") { "%02X".format(it) })
            .put("techs", JSONArray(tag.techList.map { it.substringAfterLast('.') }))
        val records = JSONArray()
        Ndef.get(tag)?.let { ndef ->
            runCatching {
                ndef.connect()
                val msg = ndef.cachedNdefMessage ?: ndef.ndefMessage
                out.put("writable", ndef.isWritable).put("maxSize", ndef.maxSize)
                msg?.records?.forEach { records.put(recordJson(it)) }
            }
            runCatching { ndef.close() }
        }
        return out.put("records", records)
    }

    private fun recordJson(r: NdefRecord): JSONObject = try {
        val o = JSONObject()
        when {
            r.tnf == NdefRecord.TNF_WELL_KNOWN && r.type.contentEquals(NdefRecord.RTD_TEXT) -> {
                val p = r.payload
                require(p.isNotEmpty()) { "empty text record" }
                val utf16 = (p[0].toInt() and 0x80) != 0
                val langLen = p[0].toInt() and 0x3F
                require(1 + langLen <= p.size) { "bad language length" }
                o.put("type", "text").put("lang", String(p, 1, langLen, Charsets.US_ASCII))
                    .put("value", String(p, 1 + langLen, p.size - 1 - langLen, if (utf16) Charsets.UTF_16 else Charsets.UTF_8))
            }
            r.toUri() != null -> o.put("type", "uri").put("value", r.toUri().toString())
            r.tnf == NdefRecord.TNF_MIME_MEDIA -> o.put("type", "mime").put("mime", String(r.type, Charsets.US_ASCII)).put("value", String(r.payload, Charsets.UTF_8))
            else -> o.put("type", "unknown").put("tnf", r.tnf.toInt()).put("payloadHex", r.payload.joinToString("") { "%02X".format(it) })
        }
        o
    } catch (e: Exception) {
        // One malformed record must not abort the whole read: report it and keep the others.
        JSONObject().put("type", "unknown").put("tnf", r.tnf.toInt()).put("error", "malformed")
    }

    private fun buildMessage(a: JSONArray): NdefMessage {
        require(a.length() in 1..16)
        val records = (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val value = o.getString("value")
            when (o.optString("type", "text")) {
                "uri" -> NdefRecord.createUri(Uri.parse(value))
                "mime" -> NdefRecord.createMime(o.optString("mime", "text/plain"), value.toByteArray())
                else -> NdefRecord.createTextRecord(o.optString("lang", "en"), value)
            }
        }
        return NdefMessage(records.toTypedArray())
    }
}

/** Google Play in-app review; falls back to the store page when Play can't show the dialog. */
object InAppReview {
    fun request(activity: MainActivity, id: String, fallbackToStore: Boolean) {
        // "playReviewTest" (config only, never set by the builder UI): Google's FakeReviewManager, so a page's
        // handling of the review result can be tested without the Play Store.
        val manager = if (activity.config.playReviewTest) com.google.android.play.core.review.testing.FakeReviewManager(activity) else ReviewManagerFactory.create(activity)
        manager.requestReviewFlow().addOnCompleteListener { req ->
            if (req.isSuccessful) {
                manager.launchReviewFlow(activity, req.result).addOnCompleteListener {
                    // Play never says whether a review was left (by design); "shown" means the flow finished.
                    activity.dispatchEvent("fhta:review", JSONObject().put("id", id).put("ok", true).put("shown", true))
                }
            } else {
                var opened = false
                if (fallbackToStore) {
                    // Try the Play Store app; without it (or when package visibility hides it) use the web listing.
                    val market = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("market://details?id=" + activity.packageName))
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    opened = try { activity.startActivity(market); true } catch (e: Exception) { false }
                    if (!opened) { activity.openExternal("https://play.google.com/store/apps/details?id=" + activity.packageName); opened = true }
                }
                activity.dispatchEvent("fhta:review", JSONObject().put("id", id).put("ok", false).put("error", "unavailable").put("openedStore", opened))
            }
        }
    }
}
