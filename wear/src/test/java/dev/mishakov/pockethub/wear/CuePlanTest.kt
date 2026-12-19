package dev.mishakov.pockethub.wear

import org.junit.Assert.*
import org.junit.Test

class CuePlanTest {
    private val t = TimerKind.TABATA
    private val p = TimerKind.POMODORO
    private val bank = TimerBank()

    @Test fun allTabataPhasesHaveExactlyOneWarningAndOneBoundaryWithOneFinishAndNoDrift() {
        for (preset in listOf(Preset.TABATA_4, Preset.TABATA_8)) {
            val observed = mutableListOf<Pair<Long, Chime>>()
            val anchor = 70_101L
            bank.start(preset, anchor)
            var now = anchor
            do {
                val pulse = bank.drain(now)
                observed += now - anchor to pulse.cues.getValue(t)
                assertTrue(bank.drain(now).cues.isEmpty())
                if (pulse.running.isEmpty()) break
                now += pulse.running.single().untilCueMs
            } while (now <= anchor + preset.tabataLengthMs)
            val expected = mutableListOf(0L to Chime.START)
            repeat(preset.rounds * 2) { i ->
                val boundary = i / 2 * 30_000L + if (i % 2 == 0) 10_000L else 30_000L
                expected += boundary - 3_000L to Chime.THREE
                expected += boundary to if (i == preset.rounds * 2 - 1) Chime.FINISH else Chime.ZERO
            }
            assertEquals(expected, observed)
            assertFalse(bank.isRunning(now))
            bank.reset(t)
        }
    }

    @Test fun pauseDuringCountdownSkipsNothingAndResumeDoesNotReplay() {
        bank.start(Preset.TABATA_8, 0)
        bank.drain(0)
        assertEquals(Chime.THREE, bank.drain(7_130).cues[t])
        bank.toggle(t, 7_510, false)
        assertTrue(bank.drain(98_000).running.isEmpty())
        bank.toggle(t, 101_000, false)
        val resumed = bank.drain(101_000)
        assertTrue(resumed.cues.isEmpty())
        assertEquals(2_490L, resumed.running.single().untilCueMs)
        assertTrue(bank.drain(101_490).cues.isEmpty())
        assertTrue(bank.drain(102_490).cues.isEmpty())
        assertEquals(Chime.ZERO, bank.drain(103_490).cues[t])
        bank.reset(t)
        assertTrue(bank.drain(120_490).cues.isEmpty())
    }

    @Test fun pomodoroCyclesIncludingLongRestOnlyAlertAtBoundaries() {
        bank.start(Preset.POMODORO_10, 50)
        assertEquals(Chime.START, bank.drain(50).cues[p])
        var now = 50L
        repeat(8) { i ->
            now += 600_000L
            assertTrue(bank.drain(now - 3_000).cues.isEmpty())
            val rest = bank.drain(now + 200)
            assertEquals(Chime.CHANGE, rest.cues[p])
            assertEquals(if (i % 4 == 3) Phase.LONG_REST else Phase.REST, rest.running.single().reading.phase)
            now += if (i % 4 == 3) 300_000L else 120_000L
            assertEquals(Chime.CHANGE, bank.drain(now).cues[p])
            assertTrue(bank.drain(now + 15).cues.isEmpty())
        }
    }

    @Test fun wallDelaysAreCoalescedNotQueuedAndRestartSignalsAgain() {
        bank.start(Preset.TABATA_4, 0)
        bank.drain(0)
        assertTrue(bank.drain(9_200).cues.isEmpty())
        assertEquals(Chime.ZERO, bank.drain(10_100).cues[t])
        assertTrue(bank.drain(135_000).cues.isEmpty())
        bank.toggle(t, 140_000, true)
        assertEquals(Chime.START, bank.drain(140_000).cues[t])
    }

    @Test fun coincidentTransitionsRemainDistinctAndIndependent() {
        bank.start(Preset.POMODORO_10, 0)
        bank.drain(0)
        bank.start(Preset.TABATA_4, 480_000)
        assertEquals(mapOf(t to Chime.START), bank.drain(480_000).cues)
        val boundary = bank.drain(600_000)
        assertEquals(mapOf(t to Chime.FINISH, p to Chime.CHANGE), boundary.cues)
        assertEquals(p, boundary.running.single().kind)
        assertEquals(120_000L, boundary.running.single().untilCueMs)
        assertTrue(bank.drain(600_001).cues.isEmpty())
    }

    @Test fun warningIsOneDoublePulseAndFinishIsOneAscendingPhrase() {
        val warning = Chime.THREE.pattern
        assertEquals(740, warning.hz)
        assertArrayEquals(longArrayOf(0, 95, 95, 95), warning.timings)
        val pcm = warning.pcm()
        val beat = 95 * 48
        assertArrayEquals(pcm.copyOfRange(0, beat), pcm.copyOfRange(2 * beat, 3 * beat))
        assertArrayEquals(ByteArray(beat), pcm.copyOfRange(beat, 2 * beat))

        val finish = Chime.FINISH.pattern
        assertArrayEquals(longArrayOf(0, 160, 80, 160, 80, 470), finish.timings)
        val notes = finish.pcm()
        fun crossings(from: Int, to: Int): Int =
            (from * 48 + 3 until to * 48 step 2).count { notes[it - 2] < 0 && notes[it] >= 0 }
        assertEquals(125, crossings(0, 160))
        assertEquals(158, crossings(240, 400))
        // 1319 Hz * 470 ms = 619.93 cycles. The final negative half-cycle
        // returns to zero at the last frame of the click-free release ramp.
        assertEquals(620, crossings(480, 950))
        assertEquals(listOf(784, 988, 1319), listOf(finish.hz) + finish.laterNotes)
    }

    @Test fun signalsAreFiniteNonSilentPcmWithNoClicks() {
        for (cue in Chime.entries) {
            val pattern = cue.pattern
            val pcm = pattern.pcm()
            assertEquals(pattern.duration * 48L, pcm.size.toLong())
            assertTrue(pcm.any { it.toInt() != 0 })
            assertTrue(pcm.take(2).all { it.toInt() == 0 } && pcm.takeLast(2).all { it.toInt() == 0 })
            assertTrue(pattern.duration in 50L..1_500L)
        }
    }
}
