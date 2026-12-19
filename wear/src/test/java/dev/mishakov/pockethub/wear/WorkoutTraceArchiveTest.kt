// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WorkoutTraceArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    @Test fun restartKeepsCompletedWorkoutsAndAssociatesLateSamplesToOldId() {
        val root = temp.newFolder()
        val a = WorkoutTraceArchive { root }
        val b = WorkoutTraceArchive { root }
        try {
            for (n in 1..3) {
                a.open(id(n), "kind=TABATA rounds=8")
                a.record(id(n), "cue", "event=$n")
                a.close(id(n), "finished")
            }
            assertEquals(listOf(id(3), id(2), id(1)), a.reports().map { it.id })
            a.stopForTest()
            // Callback may be earlier than the asynchronous restart file read.
            b.record(id(1), "audio_end", "id=11")
            b.open(id(4), "kind=TABATA rounds=4")
            b.record(id(4), "cue", "event=4")
            val out = b.reports()
            assertEquals(listOf(id(4), id(3), id(2), id(1)), out.map { it.id })
            assertTrue(out.last().body.contains("state=closed"))
            assertTrue(out.last().body.contains("audio_end id=11"))
            assertTrue(out.last().body.contains("CLOSE finished"))
            assertFalse(out.first().body.contains("audio_end id=11"))
        } finally {
            a.stopForTest()
            b.stopForTest()
        }
    }

    @Test fun rotationRetainsNewestWithVisibleLossAndDoesNotTouchLegacyFile() {
        val root = temp.newFolder()
        val legacy = root.resolve("timer-audio-trace-v1.txt")
        legacy.writeText("legacy capture")
        val a = WorkoutTraceArchive { root }
        try {
            for (n in 1..(WorkoutTraceArchive.MAX_SESSIONS + 2)) {
                a.open(id(n), "kind=TABATA")
                a.record(id(n), "cue", "n=$n")
                a.close(id(n), "finished")
                a.reports()
            }
            val newest = WorkoutTraceArchive.MAX_SESSIONS + 2
            // A stale callback must not resurrect a discarded session.
            a.record(id(1), "stale", "unexpected")
            repeat(WorkoutTraceArchive.MAX_EVENTS + 3) { a.record(id(newest), "cue", "i=$it") }
            a.record(id(newest), "cue", "rejected\nline")
            val retained = a.reports()
            assertEquals((newest downTo 3).map(::id), retained.map { it.id })
            assertTrue(retained.first().body.contains("lost=5 olderOmitted=2"))
            assertFalse(retained.first().body.contains("cue i=0\n"))
            assertFalse(retained.first().body.contains("rejected"))
            assertEquals("legacy capture", legacy.readText())
            assertEquals(WorkoutTraceArchive.MAX_SESSIONS,
                root.list()!!.count { it.startsWith("workout-") && it.endsWith(".txt") })
        } finally { a.stopForTest() }
    }

    @Test fun timerCallsNeverWaitForTheStorageDirectory() {
        val root = temp.newFolder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val a = WorkoutTraceArchive {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            root
        }
        try {
            a.open(id(1), "kind=TABATA")
            a.close(id(1), "finished")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            a.open(id(2), "kind=POMODORO")
            a.record(id(2), "tick", "event=2")
            a.record(id(1), "audio_end", "event=1")
            release.countDown()
            val result = a.reports()
            assertEquals(listOf(id(2), id(1)), result.map { it.id })
            assertTrue(result.last().body.contains("audio_end event=1"))
        } finally {
            release.countDown()
            a.stopForTest()
        }
    }
}
