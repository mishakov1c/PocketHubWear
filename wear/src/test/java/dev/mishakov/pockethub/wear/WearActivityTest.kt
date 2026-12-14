package dev.mishakov.pockethub.wear

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WearActivityTest {
    private fun advance(seconds: Long) =
        shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

    private fun WearActivity.checkTimerGeometry() {
        val root = requireViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val density = resources.displayMetrics.density
        val size = (resources.configuration.screenWidthDp * density).roundToInt()
        val spec = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        root.measure(spec, spec)
        root.layout(0, 0, size, size)
        val buttons = listOf(R.id.toggle, R.id.reset).map { requireViewById<ImageButton>(it) }
        assertTrue(buttons.first().right <= buttons.last().left)
        assertTrue(buttons.all { it.width >= 48 * density && it.height >= 48 * density })
        val clock = requireViewById<TextView>(R.id.clock)
        assertTrue(requireViewById<TextView>(R.id.phase).bottom <= clock.top)
        assertTrue(clock.bottom <= requireViewById<TextView>(R.id.round).top)
        assertTrue(clock.width >= 120 * density)
    }

    @Test fun tabataPauseResumeResetByRealButtons() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            assertTrue(requireViewById<Button>(R.id.first).performClick())
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            checkTimerGeometry()
            fun time() = requireViewById<TextView>(R.id.clock).text.toString()
            assertEquals("00:10", time())
            advance(10)
            assertEquals("00:20", time())
            assertEquals(getString(R.string.work), requireViewById<TextView>(R.id.phase).text.toString())
            assertTrue(requireViewById<ImageButton>(R.id.toggle).performClick())
            advance(15)
            assertEquals("00:20", time())
            assertTrue(requireViewById<ImageButton>(R.id.toggle).performClick())
            advance(1)
            assertEquals("00:19", time())
            assertTrue(requireViewById<ImageButton>(R.id.reset).performClick())
            assertEquals(getString(R.string.tabata_4), requireViewById<Button>(R.id.second).text.toString())
        }
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun smallRoundPomodoroRecalculatesAfterScreenPause() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            checkTimerGeometry()
            assertEquals("10:00", requireViewById<TextView>(R.id.clock).text.toString())
            controller.pause()
            advance(601)
            controller.resume()
            assertEquals("01:59", requireViewById<TextView>(R.id.clock).text.toString())
            assertEquals(getString(R.string.rest), requireViewById<TextView>(R.id.phase).text.toString())
            assertTrue(requireViewById<ImageButton>(R.id.reset).performClick())
        }
        controller.pause().stop().destroy()
    }
}
