package dev.mishakov.pockethub.wear

import android.Manifest
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlin.math.hypot
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@Config(sdk = [30, 35], qualifiers = "ru-rRU-sw160dp-w160dp-h160dp-round-watch-xhdpi")
class CustomTimerUiTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val timers get() = TimerService.timers

    @Before fun prepare() {
        enableWatchBack()
        if (Build.VERSION.SDK_INT >= 33) shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences(CustomPresets.FILE, Context.MODE_PRIVATE).edit().clear().apply()
        TimerKind.entries.forEach { timers.reset(it) }
    }

    @After fun cleanup() {
        TimerKind.entries.forEach { timers.reset(it) }
    }

    private fun WearActivity.text(id: Int) = requireViewById<TextView>(id).text.toString()
    private fun WearActivity.press(id: Int) {
        assertTrue(requireViewById<View>(id).performClick())
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun bounds(view: View, relativeTo: View): Rect {
        val offset = IntArray(2)
        val other = IntArray(2)
        view.getLocationInWindow(offset)
        relativeTo.getLocationInWindow(other)
        val x = offset[0] - other[0]
        val y = offset[1] - other[1]
        return Rect(x, y, x + view.width, y + view.height)
    }

    // Real layouts at watch DIP sizes, including a fully reachable 48dp hit
    // area after scrolling, not just visibility flags on off-screen views.
    private fun WearActivity.reach(id: Int, scrollId: Int = R.id.custom_scroll) {
        val scroll = requireViewById<ScrollView>(scrollId)
        val view = requireViewById<View>(id)
        val density = resources.displayMetrics.density
        val size = (resources.configuration.screenWidthDp * density).roundToInt()
        val exact = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
        scroll.measure(exact, exact)
        scroll.layout(0, 0, size, size)
        val start = bounds(view, scroll)
        scroll.scrollTo(0, scroll.scrollY + start.centerY() - size / 2)
        val rect = bounds(view, scroll)
        assertTrue("Hit area for " + resources.getResourceEntryName(id) + ": " + rect,
            view.isFocusable && rect.width() >= 48 * density && rect.height() >= 48 * density)
        assertTrue("Control clips in viewport: " + rect,
            rect.top >= scroll.paddingTop - 1 && rect.bottom <= size - scroll.paddingBottom + 1)
        val half = size / 2.0
        for (x in listOf(rect.left, rect.right)) for (y in listOf(rect.top, rect.bottom)) {
            assertTrue("Control clips on round screen: " + rect, hypot(x - half, y - half) <= half + density)
        }
    }

    private fun WearActivity.set(id: Int, text: String) {
        reach(id)
        press(id)
        requireViewById<EditText>(R.id.custom_value).setText(text)
        reach(R.id.custom_confirm)
        press(R.id.custom_confirm)
    }

    @Test fun russianTabataStartsFromSavedCustomPlanOnSmallRoundWatch() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        val w = controller.get()
        try {
            w.press(R.id.first)
            assertEquals("8 × 20/10 с", w.text(R.id.first))
            assertEquals("4 × 20/10 с", w.text(R.id.second))
            assertEquals("Свой", w.text(R.id.custom))
            w.reach(R.id.custom, R.id.start_scroll)
            w.reach(R.id.sound, R.id.start_scroll)
            w.reach(R.id.vibration, R.id.start_scroll)
            w.press(R.id.custom)
            assertEquals("Свой · Табата", w.text(R.id.custom_heading))
            w.reach(R.id.custom_prepare)
            w.press(R.id.custom_prepare)
            val input = w.requireViewById<EditText>(R.id.custom_value)
            assertEquals("10", input.text.toString())
            assertEquals("Уменьшить: Подготовка",
                w.requireViewById<Button>(R.id.custom_minus).contentDescription.toString())
            w.reach(R.id.custom_minus)
            w.reach(R.id.custom_plus)
            input.setText("9")
            w.press(R.id.custom_confirm)
            assertTrue(w.text(R.id.custom_range).startsWith("Введите "))
            assertNull(timers[TimerKind.TABATA])
            w.press(R.id.custom_minus)
            assertEquals("0", input.text.toString())
            w.press(R.id.custom_plus)
            assertEquals("10", input.text.toString())
            input.setText("0")
            w.press(R.id.custom_confirm)
            w.set(R.id.custom_work, "37")
            w.set(R.id.custom_rest, "19")
            w.set(R.id.custom_rounds, "12")
            assertNull(timers[TimerKind.TABATA])
            assertEquals(Preset.TABATA_8.plan, CustomPresets.read(w, TimerKind.TABATA))
            w.reach(R.id.custom_start)
            w.press(R.id.custom_start)
            val running = requireNotNull(timers[TimerKind.TABATA])
            val chosen = TimerPlan(TimerKind.TABATA, 0, 37, 19, 12)
            assertEquals(chosen, running.plan)
            assertEquals(chosen, CustomPresets.read(w, TimerKind.TABATA))
            assertEquals(Preset.POMODORO_25.plan, CustomPresets.read(w, TimerKind.POMODORO))
            assertEquals("00:37", w.text(R.id.clock))
            assertTrue(w.text(R.id.round).endsWith("1/12"))
            w.press(R.id.toggle)
            assertTrue(requireNotNull(timers[TimerKind.TABATA]).paused)
            CustomPresets.save(w, chosen.copy(rounds = 7))
            w.press(R.id.toggle)
            assertEquals(chosen, timers[TimerKind.TABATA]?.plan)
            w.press(R.id.reset)
            assertEquals("8 × 20/10 с", w.text(R.id.first))
            w.press(R.id.custom)
            assertTrue(w.text(R.id.custom_rounds).endsWith("7"))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-sw192dp-w192dp-h192dp-round-watch-xhdpi")
    fun englishPomodoroFieldsSaveWithoutStartingAndRestoreDraftAfterRecreation() {
        val controller = Robolectric.buildActivity(WearActivity::class.java).setup()
        try {
            var w = controller.get()
            w.press(R.id.second)
            assertEquals("25/5/15 min", w.text(R.id.first))
            assertEquals("Custom", w.text(R.id.custom))
            w.press(R.id.custom)
            w.set(R.id.custom_focus, "45")
            w.set(R.id.custom_short, "7")
            w.press(R.id.custom_long)
            w.requireViewById<EditText>(R.id.custom_value).setText("22")

            w = controller.recreate().get()
            assertEquals("Long break", w.text(R.id.custom_heading))
            assertEquals("22", w.text(R.id.custom_value))
            assertEquals(Preset.POMODORO_25.plan, CustomPresets.read(w, TimerKind.POMODORO))
            w.press(R.id.custom_confirm)
            assertEquals("Focus\n45 min", w.text(R.id.custom_focus))
            assertNull(w.findViewById<View>(R.id.custom_rounds))
            w.reach(R.id.custom_save)
            w.press(R.id.custom_save)
            val chosen = TimerPlan(TimerKind.POMODORO, 0, 2_700, 420, 4, 1_320)
            assertEquals(chosen, CustomPresets.read(w, TimerKind.POMODORO))
            assertNull(timers[TimerKind.POMODORO])
            w.press(R.id.custom)
            w.set(R.id.custom_focus, "46")
            w.watchBack()
            assertEquals("Custom", w.text(R.id.custom))
            assertEquals(chosen, CustomPresets.read(w, TimerKind.POMODORO))
            w.press(R.id.custom)
            assertEquals("Focus\n45 min", w.text(R.id.custom_focus))
            w.press(R.id.custom_start)
            assertEquals("45:00", w.text(R.id.clock))
            assertFalse(requireNotNull(timers[TimerKind.POMODORO]).paused)
            assertEquals(chosen, timers[TimerKind.POMODORO]?.plan)
            w.press(R.id.reset)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun storedTabsAndLegacySignalOptionsRemainSeparate() {
        val prefs = app.getSharedPreferences(CustomPresets.FILE, Context.MODE_PRIVATE)
        val t = Preset.TABATA_4.plan.copy(prepareSeconds = 0)
        val p = Preset.POMODORO_10.plan.copy(workSeconds = 18 * 60)
        SignalOptions(sound = false, vibration = true).save(app, TimerKind.TABATA)
        CustomPresets.save(app, t)
        CustomPresets.save(app, p)
        assertEquals(t, CustomPresets.read(app, TimerKind.TABATA))
        assertEquals(p, CustomPresets.read(app, TimerKind.POMODORO))
        assertFalse(SignalOptions.read(app, TimerKind.TABATA).sound)
        prefs.edit().putInt(TimerKind.TABATA.name, 4).apply()
        assertEquals(Preset.TABATA_8.plan, CustomPresets.read(app, TimerKind.TABATA))
        assertEquals(4, prefs.getInt(TimerKind.TABATA.name, -1))
        assertEquals(p, CustomPresets.read(app, TimerKind.POMODORO))
    }
}
