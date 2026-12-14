package dev.mishakov.pockethub.wear

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.common.BitMatrix

/** A transient monochrome symbol, never a photo. Matrix dimensions include quiet zones. */
internal class WalletSymbol private constructor(private val modules: BitMatrix) {
    companion object {
        fun encode(format: CardFormat, payload: String): WalletSymbol {
            val kind = when (format) {
                CardFormat.QR -> BarcodeFormat.QR_CODE
                CardFormat.EAN13 -> BarcodeFormat.EAN_13
                CardFormat.EAN8 -> BarcodeFormat.EAN_8
                CardFormat.UPCA -> BarcodeFormat.UPC_A
                CardFormat.CODE128 -> BarcodeFormat.CODE_128
            }
            // ZXing QR margins apply to each side, while 1D margins are the combined width.
            val hints = mutableMapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 24)
            if (format == CardFormat.QR) {
                hints[EncodeHintType.MARGIN] = 4
                hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
            }
            return WalletSymbol(MultiFormatWriter().encode(payload, kind, 1, 1, hints))
        }
    }

    /** All four corners, including whitespace, must stay inside the round display. */
    fun fit(width: Int, height: Int): SymbolArea? {
        val diameter = minOf(width, height) - 4 // allow for rounding and the display edge
        if (diameter <= 0) return null
        val linear = modules.height == 1
        val span = diameter * (if (linear) 92 else 70) / 100
        val unit = span / modules.width
        if (unit < 2) return null // prefer an explicit fallback over an unreadable or cropped code
        val w = unit * modules.width
        val h = if (linear) diameter * 32 / 100 else w
        return SymbolArea((width - w) / 2, (height - h) / 2, w, h, unit)
    }

    /** Whole pixels only, no interpolation. The caller supplies the white background. */
    fun draw(area: SymbolArea, ink: (left: Int, top: Int, right: Int, bottom: Int) -> Unit) {
        val barHeight = if (modules.height == 1) area.height else area.unit
        for (row in 0 until modules.height) {
            val y = area.top + row * barHeight
            var column = 0
            while (column < modules.width) {
                if (!modules[column, row]) {
                    column++
                    continue
                }
                val start = column
                do { column++ } while (column < modules.width && modules[column, row])
                ink(area.left + start * area.unit, y, area.left + column * area.unit, y + barHeight)
            }
        }
    }

    fun clear() = modules.clear()
    override fun toString() = "WalletSymbol([redacted])"
}

internal data class SymbolArea(val left: Int, val top: Int, val width: Int, val height: Int, val unit: Int)
