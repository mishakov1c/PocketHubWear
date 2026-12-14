package dev.mishakov.pockethub.wear

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30, 35, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WearActivityTest {
    @Before fun enableSystemGestures() = enableWatchBack()

    private fun advance(seconds: Long) =
        shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

    private fun WearActivity.checkTimerGeometry(): Pair<Int, Int> {
        val root = requireNotNull(requireViewById<ViewGroup>(android.R.id.content).getChildAt(0))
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

        val half = size / 2f
        val inside = size * (0.435f - 0.043f)
        for (id in listOf(R.id.title, R.id.phase, R.id.clock, R.id.round)) {
            val label = requireViewById<TextView>(id)
            val x = maxOf(abs(label.left + label.paddingLeft - half), abs(label.right - label.paddingRight - half))
            val y = maxOf(abs(label.top - half), abs(label.bottom - half))
            assertTrue(hypot(x, y) <= inside)
            assertEquals(1, label.lineCount)
            assertEquals(label.text.length, requireNotNull(label.layout).getLineEnd(0))
        }
        val row = requireViewById<ViewGroup>(R.id.actions)
        val inset = resources.getDimensionPixelSize(R.dimen.action_inset)
        for (button in buttons) {
            val dx = abs(row.left + button.left + button.width / 2f - half)
            val dy = abs(row.top + button.top + button.height / 2f - half)
            // Visible disc entirely inside the track; full 48 dp hit box inside the watch.
            assertTrue(hypot(dx, dy) + button.width / 2f - inset < inside)
            assertTrue(hypot(dx + button.width / 2f, dy + button.height / 2f) < half)
        }
        return (row.left + buttons.first().left) to (row.top + buttons.first().top)
    }

    @Test fun russianWalletShowsOnlyEmptyState() = checkWallet("Кошелек")

    @Test
    @Config(qualifiers = "en-rUS-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun smallEnglishWalletShowsOnlyEmptyState() = checkWallet("Wallet")

    private fun checkWallet(expected: String) {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            val wallet = requireViewById<Button>(R.id.wallet)
            assertEquals(expected, wallet.text.toString())
            assertTrue(wallet.performClick())
            assertEquals(expected, requireViewById<TextView>(R.id.title).text.toString())
            assertEquals(getString(R.string.wallet_empty), requireViewById<TextView>(R.id.wallet_status).text.toString())
            watchBack()
            assertTrue(requireViewById<Button>(R.id.first).performClick())
            assertNull(findViewById<View>(R.id.wallet))
        }
        controller.pause().stop().destroy()
    }

    @Test
    @Config(qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun longRussianCaptionsStayInsideSmallRing() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            requireViewById<Button>(R.id.second).performClick()
            requireViewById<Button>(R.id.second).performClick()
            controller.pause()
            advance(46L * 60L + 1L)
            controller.resume()
            assertEquals("Долгий отдых", requireViewById<TextView>(R.id.phase).text.toString())
            val before = checkTimerGeometry()
            requireViewById<ImageButton>(R.id.toggle).performClick()
            assertEquals(before, checkTimerGeometry())
            requireViewById<ImageButton>(R.id.reset).performClick()
        }
        controller.pause().stop().destroy()
    }

    @Test fun tabataPauseResumeResetByRealButtons() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            assertTrue(requireViewById<Button>(R.id.first).performClick())
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            val position = checkTimerGeometry()
            val toggle = requireViewById<ImageButton>(R.id.toggle)
            assertEquals("Приостановить", toggle.contentDescription.toString())
            fun time() = requireViewById<TextView>(R.id.clock).text.toString()
            assertEquals("00:10", time())
            advance(10)
            assertEquals("00:20", time())
            assertEquals(getString(R.string.work), requireViewById<TextView>(R.id.phase).text.toString())
            assertTrue(requireViewById<ImageButton>(R.id.toggle).performClick())
            assertEquals("Продолжить", toggle.contentDescription.toString())
            assertEquals(position, checkTimerGeometry())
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
    @Config(qualifiers = "en-rUS-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun smallRoundPomodoroRecalculatesAfterScreenPause() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            assertTrue(requireViewById<Button>(R.id.second).performClick())
            val position = checkTimerGeometry()
            val toggle = requireViewById<ImageButton>(R.id.toggle)
            assertEquals("Pause", toggle.contentDescription.toString())
            assertTrue(toggle.performClick())
            assertEquals("Resume", toggle.contentDescription.toString())
            assertEquals(position, checkTimerGeometry())
            assertTrue(toggle.performClick())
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
