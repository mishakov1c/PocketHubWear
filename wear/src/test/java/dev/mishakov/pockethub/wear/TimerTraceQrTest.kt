// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.wear

import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.hypot

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimerTraceQrTest {
    @Test fun actualSquareRemainsInsideRoundSafeAreaAtAllSupportedSizes() {
        for ((w, h) in listOf(192 to 192, 202 to 202, 454 to 454, 384 to 410, 410 to 384)) {
            val geo = TraceQrGeometry.from(w, h)
            val halfSide = geo.side / 2.0
            for (dx in listOf(-halfSide, halfSide)) for (dy in listOf(-halfSide, halfSide)) {
                assertTrue(hypot(geo.centerX + dx - w / 2.0, geo.centerY + dy - h / 2.0) < geo.diameter * .47)
            }
        }
    }

    @Test fun compactIndependentSummaryAndOptionalDetailsDecodeWithWholeModules() {
        val body = (0 until 40).joinToString("\n") { i ->
            "t=${i * 100} TICK kind=TABATA r=${1 + i / 5} phase=WORK left=1000 cue=THREE late=${300 + i} cpuLate=5"
        } + "\nt=101 AUDIO track start success\nt=102 END track marker done\nt=200 AUDIO failed=3\nt=205 SKIP wake stale"
        val pages = timerTraceQrPages(body)
        assertEquals("T40 A1 H1 F1 S1\nL339 D5 R8 @39", pages.first())
        assertTrue(pages.drop(1).all { it.length <= 80 })
        assertEquals("W1:1000/TH+300", pages[1].substringBefore(' '))
        for (viewport in listOf(192, 202, 454)) {
            val side = TraceQrGeometry.from(viewport, viewport).side
            for ((i, page) in pages.withIndex()) {
                val packet = "PHW-AUDIO 2 ${i + 1}/${pages.size}\n$page"
                val bitmap = requireNotNull(traceQrBitmap(packet, side))
                assertTrue(bitmap.width <= side)
                val colors = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(colors, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                assertTrue(colors.take(bitmap.width * 4).all { it == android.graphics.Color.WHITE })
                val luminance = RGBLuminanceSource(bitmap.width, bitmap.height, colors)
                assertEquals(packet, MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(luminance))).text)
            }
        }
    }
}
