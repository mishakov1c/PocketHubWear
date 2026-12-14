package dev.mishakov.pockethub.wear

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.hypot

class WalletSymbolTest {
    private val cases = listOf(
        Triple(CardFormat.QR, BarcodeFormat.QR_CODE, "  Искра / 🚗\r\n"),
        Triple(CardFormat.EAN13, BarcodeFormat.EAN_13, "0123456789012"),
        Triple(CardFormat.EAN8, BarcodeFormat.EAN_8, "01234565"),
        Triple(CardFormat.UPCA, BarcodeFormat.UPC_A, "012345678905"),
        Triple(CardFormat.CODE128, BarcodeFormat.CODE_128, " 00-X ")
    )

    @Test fun allFiveRoundTripWithWhitespaceUtf8AndLeadingZeros() {
        for (size in listOf(320, 384, 466)) {
            for ((format, expected, value) in cases) verify(size, format, expected, value)
        }
        verify(466, CardFormat.CODE128, BarcodeFormat.CODE_128, "  TEST-001 ")
    }

    private fun verify(size: Int, format: CardFormat, expected: BarcodeFormat, value: String) {
        val symbol = WalletSymbol.encode(format, value)
        val area = requireNotNull(symbol.fit(size, size))
        assertTrue(area.unit >= 2)
        val radius = size / 2.0
        for (x in listOf(area.left, area.left + area.width)) {
            for (y in listOf(area.top, area.top + area.height)) {
                assertTrue(hypot(x - radius, y - radius) < radius)
            }
        }
        // Outside a circular display there is no white screen. Decode the actual rectangle
        // inside that circle, with only the symbol's own quiet zone available.
        val w = area.width
        val h = area.height
        val gray = ByteArray(w * h) { 0xff.toByte() }
        val qr = format == CardFormat.QR
        val quiet = area.unit * if (qr) 4 else 12
        symbol.draw(area) { l, t, r, b ->
            assertTrue(l - area.left >= quiet && r - area.left <= w - quiet)
            if (qr) assertTrue(t - area.top >= quiet && b - area.top <= h - quiet)
            assertEquals(0, (r - l) % area.unit)
            for (y in t - area.top until b - area.top) {
                gray.fill(0, y * w + l - area.left, y * w + r - area.left)
            }
        }
        val image = PlanarYUVLuminanceSource(gray, w, h, 0, 0, w, h, false)
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(expected))
        val decoded = MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(image)), hints)
        assertEquals(expected, decoded.barcodeFormat)
        assertTrue(decoded.text == value)
        symbol.clear()
        symbol.draw(area) { _, _, _, _ -> fail("Cleared symbol emitted ink") }
    }

    @Test fun denseSymbolsNeverGetTruncatedOrForcedIntoOnePixelBars() {
        assertNull(WalletSymbol.encode(CardFormat.CODE128, "X".repeat(48)).fit(466, 466))
        assertNull(WalletSymbol.encode(CardFormat.QR, "я".repeat(1024)).fit(320, 320))
        val normal = WalletSymbol.encode(CardFormat.QR, "test")
        assertNull(normal.fit(0, 320))
        assertNull(normal.fit(320, 0))
        assertNotNull(normal.fit(320, 284))
    }
}
