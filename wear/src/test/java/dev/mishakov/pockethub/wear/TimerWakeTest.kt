package dev.mishakov.pockethub.wear

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 36])
class TimerWakeTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun normalTabataHasAnIdleGapThenOneCountdownWakeAndABoundaryBackup() {
        val bank = TimerBank()
        val anchor = 20_000L
        bank.start(Preset.TABATA_4, anchor)
        fun next(offset: Long) = WakePlan.next(bank.drain(anchor + offset).running, anchor + offset)
        assertEquals(WakePlan(TimerKind.TABATA, anchor + 5_500L), next(0))
        assertEquals(WakePlan(TimerKind.TABATA, anchor + 10_000L), next(5_500))
        assertEquals(WakePlan(TimerKind.TABATA, anchor + 10_000L), next(9_000))
        assertEquals(WakePlan(TimerKind.TABATA, anchor + 25_500L), next(10_000))
        assertNull(next(120_000))
    }

    @Test fun earlierPomodoroWakeDoesNotSuppressTabataAndPausedClocksHaveNoWake() {
        val bank = TimerBank()
        bank.start(Preset.POMODORO_10, 0)
        bank.start(Preset.TABATA_4, 598_000)
        val armed = bank.drain(598_000).running
        assertEquals(WakePlan(TimerKind.POMODORO, 600_000), WakePlan.next(armed, 598_000))
        bank.toggle(TimerKind.POMODORO, 598_000, false)
        assertEquals(WakePlan(TimerKind.TABATA, 603_500),
            WakePlan.next(bank.drain(598_000).running, 598_000))
        bank.toggle(TimerKind.TABATA, 598_000, false)
        assertNull(WakePlan.next(bank.drain(598_000).running, 598_000))
    }

    @Test fun equalDeadlinesPickTheSameWakeAfterCheckpointReordersTheTimers() {
        val now = 600_000L
        val tabata = Session(Preset.TABATA_4, now)
        val pomodoro = Session(Preset.POMODORO_10, 5_500L)
        val first = Running(tabata, tabata.read(now))
        val second = Running(pomodoro, pomodoro.read(now))
        val expected = WakePlan(TimerKind.TABATA, now + 5_500L)
        assertEquals(expected, WakePlan.next(listOf(first, second), now))
        assertEquals(expected, WakePlan.next(listOf(second, first), now))
    }

    @Test fun badOrIncompleteWakeIntentsAreRejected() {
        val action = "dev.mishakov.pockethub.wear.TIMER_WAKE"
        assertNull(TimerWake.read(Intent(Intent.ACTION_MAIN)))
        for (uri in listOf("pockethubwear://timer/OTHER/400", "pockethubwear://timer/TABATA/-3",
            "pockethubwear://timer/TABATA/2/3", "https://timer/TABATA/5")) {
            assertNull(uri, TimerWake.read(Intent(action, Uri.parse(uri))))
        }
        assertEquals(WakePlan(TimerKind.POMODORO, 14),
            TimerWake.read(Intent(action, Uri.parse("pockethubwear://timer/POMODORO/14"))))
    }

    @Test fun customCheckpointIsSameBootAndExactAndHasNoPausedSession() {
        val prefs = TimerCheckpointStore(app)
        val sampled = 900L
        val plan = TimerPlan(TimerKind.TABATA, 15, 25, 15, 6)
        val active = Session(plan, 200L)
        val paused = Session(Preset.POMODORO_25, 200L).pause(sampled)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val next = requireNotNull(WakePlan.next(listOf(Running(active, active.read(sampled))), sampled))
        prefs.save(next, sampled, listOf(active, paused))
        val record = requireNotNull(prefs.load(next.atMs))
        assertEquals(listOf(active), record.sessions)
        assertEquals(next, record.alarm)
        assertNull(prefs.load(next.atMs + 120_001L))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)
        assertNull(prefs.load(next.atMs))
        prefs.clear()
    }
}
