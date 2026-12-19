package dev.mishakov.pockethub.wear

import android.content.Context
import android.os.SystemClock
import android.view.View
import android.widget.Switch
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36], qualifiers = "ru-rRU-sw192dp-w192dp-h192dp-round-watch-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class WatchModulesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val preferences get() = app.getSharedPreferences(WatchModules.FILE, Context.MODE_PRIVATE)
    private val timers get() = TimerService.timers

    @Before fun setup() {
        enableWatchBack()
        clear()
    }

    @After fun clear() {
        preferences.edit().clear().apply()
        TimerKind.entries.forEach { timers.reset(it) }
    }

    private fun WearActivity.push(id: Int) = assertTrue(requireViewById<View>(id).performClick())
    private fun WearActivity.switchModule(id: Int, expected: Int) {
        val control = requireViewById<Switch>(id)
        assertTrue(control.isEnabled && control.isShown)
        val before = control.isChecked
        // Switch notifies the checked listener even without a separate View.OnClickListener.
        control.performClick()
        assertEquals(!before, control.isChecked)
        assertEquals(expected, preferences.getInt(WatchModules.KEY, 0))
    }

    private fun WearActivity.editor() {
        push(R.id.watch_settings)
        push(R.id.modules)
    }

    private fun WearActivity.checkHome(mask: Int) {
        assertNull(findViewById<View>(R.id.about))
        assertTrue(requireViewById<View>(R.id.watch_settings).isShown)
        WatchModule.entries.forEach { module ->
            val shown = mask and module.bit != 0
            val button = requireViewById<View>(module.button)
            assertEquals(shown, button.isShown)
            assertEquals(shown, button.isEnabled)
        }
    }

    @Test fun defaultAllSingleSurvivesRestartAndLastSwitchIsLocked() {
        val first = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(first.get()) {
            checkHome(7)
            editor()
            // A dragged thumb changes the checked value without calling performClick.
            requireViewById<Switch>(R.id.module_wallet).isChecked = false
            assertEquals(3, preferences.getInt(WatchModules.KEY, 0))
            switchModule(R.id.module_pomodoro, 1)
            val tabata = requireViewById<Switch>(R.id.module_tabata)
            assertTrue(tabata.isChecked)
            assertFalse(tabata.isEnabled)
            assertEquals("Минимум один", requireViewById<TextView>(R.id.modules_hint).text.toString())
            watchBack()
            push(R.id.watch_back)
            checkHome(1)
        }
        first.pause().stop().destroy()
        val second = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(second.get()) {
            checkHome(1)
            editor()
            switchModule(R.id.module_wallet, 5)
            assertTrue(requireViewById<Switch>(R.id.module_tabata).isEnabled)
            switchModule(R.id.module_tabata, 4)
            assertFalse(requireViewById<Switch>(R.id.module_wallet).isEnabled)
            watchBack()
            watchBack()
            checkHome(4)
            push(R.id.wallet)
            assertTrue(wallet.active)
        }
        second.pause().stop().destroy()
    }

    @Test fun runningAndPausedTimersRemainReachableAndUnmodified() {
        val now = SystemClock.elapsedRealtime()
        timers.start(Preset.TABATA_8, now)
        timers.start(Preset.POMODORO_25, now)
        timers.toggle(TimerKind.POMODORO, now, restart = false)
        val running = timers[TimerKind.TABATA]
        val paused = timers[TimerKind.POMODORO]
        preferences.edit().putInt(WatchModules.KEY, 4).apply()
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        with(controller.get()) {
            checkHome(7)
            editor()
            for (id in listOf(R.id.module_tabata, R.id.module_pomodoro)) {
                val control = requireViewById<Switch>(id)
                assertTrue(control.isChecked)
                assertFalse(control.isEnabled)
                assertEquals(getString(R.string.module_active), control.stateDescription)
            }
            switchModule(R.id.module_wallet, 3)
            watchBack()
            watchBack()
            checkHome(3)
            assertSame(running, timers[TimerKind.TABATA])
            assertSame(paused, timers[TimerKind.POMODORO])
            assertTrue(paused!!.paused)
        }
        controller.pause().stop().destroy()
    }

    @Test @Config(qualifiers = "en-rUS-sw160dp-w160dp-h160dp-round-watch-xhdpi")
    fun invalidMasksNeverHideAllAndEverySingleModuleProvidesSettings() {
        for (mask in listOf(0, 8, -1, 1, 2, 4)) {
            preferences.edit().putInt(WatchModules.KEY, mask).apply()
            val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
            with(controller.get()) {
                checkHome(if (mask in 1..7) mask else 7)
                editor()
                assertTrue(WatchModule.entries.any { requireViewById<Switch>(it.toggle).isChecked })
            }
            controller.pause().stop().destroy()
        }
    }
}
