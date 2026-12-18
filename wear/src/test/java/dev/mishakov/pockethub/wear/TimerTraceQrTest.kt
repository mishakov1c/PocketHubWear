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

    @Test fun selectedWorkoutSummaryRecordsKnownOutcomesAndDecodesAsOneRoundPage() {
        val id = "a1b2c3d4000000000000000000001234"
        val body = """
            workout=$id state=closed lost=0 olderOmitted=2
            HEADER tabata
            PLAN cue=WORK1_3 due=900
            DECIDE cue=WORK1_3 result=selected
            AUDIO cue=WORK1_3 result=submitted a=1
            AUDIO cue=WORK1_3 result=marker a=1
            PLAN cue=WORK1_2 due=1900
            DECIDE cue=WORK1_2 result=missed
            CLOSE completed
        """.trimIndent()
        val summary = workoutTraceQrSummary(id, body)
        assertEquals("ID a1b2c3d4 C1 L0 O2\nP2 H2 A1 E1 S1 F0\nG WORK1_2", summary)
        val packet = "PHW-AUDIO 3 1/1\n$summary"
        for (viewport in listOf(192, 202, 454)) {
            val side = TraceQrGeometry.from(viewport, viewport).side
            val bitmap = requireNotNull(traceQrBitmap(packet, side))
            val colors = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(colors, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val luminance = RGBLuminanceSource(bitmap.width, bitmap.height, colors)
            assertEquals(packet, MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(luminance))).text)
        }
    }

    @Test fun supersededPcmMarkerCannotCertifyFallbackAndLegacyIsUnknown() {
        val id = "a1b2c3d4000000000000000000001234"
        val body = """
            workout=$id state=closed lost=0 olderOmitted=0
            HEADER tabata
            PLAN cue=REST2_1 due=100
            DECIDE cue=REST2_1 result=selected
            AUDIO cue=REST2_1 result=exception a=1
            AUDIO cue=REST2_1 result=fallback-accepted a=2 end=unobservable
            AUDIO cue=REST2_1 result=marker a=1
            CLOSE completed
        """.trimIndent()
        assertEquals("ID a1b2c3d4 C0 L0 O0\nP1 H1 A1 E0 S0 F0\nG REST2_1", workoutTraceQrSummary(id, body))
        assertEquals("ID a1b2c3d4 C? L? O?\nP? H? A? E? S? F?\nG ?", workoutTraceQrSummary(id, "legacy data"))
        assertEquals("closed", workoutTraceState(body))
        assertNull(workoutTraceState("legacy data"))
        assertTrue(workoutTraceQrDetails(body).all { it.length <= 80 })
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
