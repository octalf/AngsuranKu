package com.freehtmltoapk.shell

import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.EnumMap

/** Feeds synthetic camera frames (padded row stride, landscape sensor orientation) to the scanner's decoder. */
class LumaDecoderTest {

    private fun reader() = MultiFormatReader().apply {
        setHints(EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply { put(DecodeHintType.TRY_HARDER, true) })
    }

    /** Renders [format] into a grey 1280x720 Y plane whose rows are padded to [rowStride]; [rotate] draws it turned 90°. */
    private fun frame(text: String, format: BarcodeFormat, codeW: Int, codeH: Int, rotate: Boolean, rowStride: Int = 1344): ByteArray {
        val w = 1280; val h = 720
        val m = MultiFormatWriter().encode(text, format, codeW, codeH)
        val y = ByteArray(rowStride * h) { 0x90.toByte() }
        val ox = (w - (if (rotate) m.height else m.width)) / 2
        val oy = (h - (if (rotate) m.width else m.height)) / 2
        for (my in 0 until m.height) for (mx in 0 until m.width) {
            val (px, py) = if (rotate) Pair(my, m.width - 1 - mx) else Pair(mx, my)
            y[(oy + py) * rowStride + ox + px] = if (m[mx, my]) 0x10 else 0xF0.toByte()
        }
        return y
    }

    @Test fun decodesQrWithPaddedStride() {
        val r = LumaDecoder.decode(reader(), frame("https://example.com/qr?x=1", BarcodeFormat.QR_CODE, 400, 400, false), 1280, 720, 1344)
        assertEquals("https://example.com/qr?x=1", r?.text)
        assertEquals(BarcodeFormat.QR_CODE, r?.barcodeFormat)
    }

    @Test fun decodesEanHeldUprightViaRotatedRetry() {
        // A product barcode held vertically in a portrait UI lies sideways in the landscape sensor frame.
        val r = LumaDecoder.decode(reader(), frame("4006381333931", BarcodeFormat.EAN_13, 600, 200, true), 1280, 720, 1344)
        assertEquals("4006381333931", r?.text)
        assertEquals(BarcodeFormat.EAN_13, r?.barcodeFormat)
    }

    @Test fun emptyFrameGivesNull() {
        assertNull(LumaDecoder.decode(reader(), ByteArray(1344 * 720) { 0x80.toByte() }, 1280, 720, 1344))
    }
}
