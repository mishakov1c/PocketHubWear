// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.wear

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

internal data class WorkoutTraceReport(val id: String, val body: String)

/** Caller gates capture and supplies only program-generated synthetic fields. */
internal object WorkoutTrace {
    private var archive: WorkoutTraceArchive? = null

    @Synchronized
    private fun archive(context: Context): WorkoutTraceArchive {
        archive?.let { return it }
        val app = context.applicationContext
        return WorkoutTraceArchive { File(app.noBackupFilesDir, "workout-trace-v2") }
            .also { archive = it }
    }

    fun open(context: Context, id: String, header: String) = archive(context).open(id, header)
    fun record(context: Context, id: String, stage: String, fields: String) =
        archive(context).record(id, stage, fields)
    fun close(context: Context, id: String, reason: String) = archive(context).close(id, reason)
    /** User-triggered only. May wait briefly for the dedicated archive worker. */
    fun reports(context: Context): List<WorkoutTraceReport> = archive(context).reports()
}

/** No file operation runs on open/record/close callers. */
internal class WorkoutTraceArchive(private val directory: () -> File) {
    internal companion object {
        const val MAX_SESSIONS = 6
        const val MAX_EVENTS = 1400
        private const val MAX_HEADER = 210
        private const val MAX_FIELDS = 195
        private const val MAX_STAGE = 24
        private const val MAX_REASON = 80
        private const val MAX_ARCHIVE_BYTES = 320 * 1024
        private const val MAX_DISK_FILES = 16
        private const val WRITE_DELAY_MS = 400L
        private val Id = Regex("[0-9a-f]{32}")
        private val Stage = Regex("[A-Za-z0-9_.:-]{1,$MAX_STAGE}")
        private val Name = Regex("workout-([0-9a-f]{32})\\.txt(?:\\.bak)?")
        private fun ascii(text: String, max: Int) = text.length <= max && text.all { it in ' '..'~' }
        private fun addLost(old: Int, increase: Int) =
            (old.toLong() + increase).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private class Entry(val id: String) {
        var order = 0L
        var header: String? = null
        var reason: String? = null
        var lost = 0
        var dirty = true
        val events = ArrayDeque<String>()
        fun append(line: String) {
            if (events.size == MAX_EVENTS) {
                events.removeFirst()
                lost = addLost(lost, 1)
            }
            events.addLast(line)
        }
        fun snapshot() = Snapshot(id, order, header ?: "-", reason, lost, events.toList())
    }

    private data class Snapshot(val id: String, val order: Long, val header: String,
        val reason: String?, val lost: Int, val events: List<String>) {
        fun diskBody() = buildString {
            append("W2\t").append(order).append('\t').append(id).append('\t').append(lost).append('\n')
            append(header).append('\n')
            append(reason ?: "").append('\n')
            events.forEach { append(it).append('\n') }
        }
        fun report(olderOmitted: Long) = WorkoutTraceReport(id, buildString {
            append("workout=").append(id).append(" state=").append(if (reason == null) "open" else "closed")
            append(" lost=").append(lost).append(" olderOmitted=").append(olderOmitted).append('\n')
            append("HEADER ").append(header).append('\n')
            events.forEach { append(it).append('\n') }
            if (reason != null) append("CLOSE ").append(reason).append('\n')
        })
    }

    private val lock = Any()
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "workout-trace-v2").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val entries = LinkedHashMap<String, Entry>()
    private val awaitingLoad = LinkedHashMap<String, Entry>()
    private val evicted = LinkedHashSet<String>()
    private val diskIds = LinkedHashSet<String>()
    private var largestOrder = 0L
    private var unsequencedOmitted = 0
    private var loaded = false
    private var scheduled: ScheduledFuture<*>? = null

    fun open(id: String, header: String) {
        if (!Id.matches(id)) return
        synchronized(lock) {
            if (id in evicted) return
            val entry = entries.getOrPut(id) { awaitingLoad.remove(id) ?: Entry(id) }
            if (entry.header == null) {
                val valid = header.isNotBlank() && ascii(header, MAX_HEADER)
                entry.header = if (valid) header else "header_unavailable"
                if (!valid) entry.lost = addLost(entry.lost, 1)
            }
            if (loaded && entry.order == 0L) entry.order = ++largestOrder
            entry.dirty = true
            trim()
            schedule(false)
        }
    }

    fun record(id: String, stage: String, fields: String) {
        if (!Id.matches(id)) return
        synchronized(lock) {
            val entry = entryForEvent(id) ?: return
            if (!Stage.matches(stage) || !ascii(fields, MAX_FIELDS)) entry.lost = addLost(entry.lost, 1)
            else entry.append(if (fields.isEmpty()) stage else "$stage $fields")
            entry.dirty = true
            schedule(false)
        }
    }

    fun close(id: String, reason: String) {
        if (!Id.matches(id)) return
        synchronized(lock) {
            val entry = entryForEvent(id) ?: return
            if (entry.reason == null) {
                val valid = reason.isNotBlank() && ascii(reason, MAX_REASON)
                entry.reason = if (valid) reason else "reason_unavailable"
                if (!valid) entry.lost = addLost(entry.lost, 1)
            }
            entry.dirty = true
            schedule(true)
        }
    }

    private fun entryForEvent(id: String): Entry? {
        entries[id]?.let { return it }
        if (loaded || id in evicted) return null
        val entry = awaitingLoad.getOrPut(id) { Entry(id) }
        if (awaitingLoad.size > MAX_SESSIONS) awaitingLoad.remove(awaitingLoad.keys.first())
        return entry
    }

    private fun trim() {
        while (entries.size > MAX_SESSIONS) {
            val id = entries.keys.first()
            if (entries.remove(id)?.order == 0L) unsequencedOmitted = addLost(unsequencedOmitted, 1)
            evicted.add(id)
            if (evicted.size > 32) evicted.remove(evicted.first())
        }
    }

    private fun schedule(immediate: Boolean) {
        if (scheduled != null && !immediate) return
        scheduled?.cancel(false)
        scheduled = worker.schedule({
            synchronized(lock) { scheduled = null }
            drain()
        }, if (immediate) 0 else WRITE_DELAY_MS, TimeUnit.MILLISECONDS)
    }

    private fun store(dir: File, id: String) = AtomicFile(File(dir, "workout-$id.txt"))

    private fun loadOnce(dir: File) {
        if (synchronized(lock) { loaded }) return
        val files = (dir.list() ?: emptyArray()).asSequence()
            .mapNotNull { Name.matchEntire(it)?.groupValues?.get(1) }
            .distinct().take(MAX_DISK_FILES).mapNotNull { read(dir, it) }.sortedBy { it.order }.toList()
        synchronized(lock) {
            val live = LinkedHashMap(entries)
            val deferred = LinkedHashMap(awaitingLoad)
            entries.clear()
            awaitingLoad.clear()
            for (old in files) {
                diskIds.add(old.id)
                largestOrder = maxOf(largestOrder, old.order)
                if (old.id in evicted) continue
                val memory = live.remove(old.id) ?: deferred.remove(old.id)
                val entry = Entry(old.id)
                entry.order = old.order
                entry.header = old.header
                entry.reason = old.reason ?: memory?.reason
                entry.lost = addLost(old.lost, memory?.lost ?: 0)
                old.events.forEach(entry::append)
                memory?.events?.forEach(entry::append)
                entry.dirty = memory != null
                entries[entry.id] = entry
            }
            largestOrder += unsequencedOmitted
            unsequencedOmitted = 0
            for ((id, entry) in live) {
                entry.order = ++largestOrder
                entries[id] = entry
            }
            loaded = true
            trim()
        }
    }

    private fun parse(bytes: ByteArray, expected: String): Snapshot? {
        if (bytes.isEmpty() || bytes.any { it != '\n'.code.toByte() &&
                it != '\t'.code.toByte() && it.toInt() !in 32..126 }) return null
        val content = bytes.toString(Charsets.US_ASCII)
        if (!content.endsWith('\n')) return null
        val lines = content.dropLast(1).split('\n')
        if (lines.size !in 3..(MAX_EVENTS + 3)) return null
        val meta = lines[0].split('\t')
        if (meta.size != 4 || meta[0] != "W2" || meta[2] != expected) return null
        val order = meta[1].toLongOrNull()?.takeIf { it >= 1L && it < Long.MAX_VALUE - MAX_DISK_FILES } ?: return null
        val lost = meta[3].toIntOrNull()?.takeIf { it >= 0 } ?: return null
        val header = lines[1].takeIf { ascii(it, MAX_HEADER) && it.isNotEmpty() } ?: return null
        val reason = lines[2].takeUnless { it.isEmpty() }
        if (reason != null && !ascii(reason, MAX_REASON)) return null
        val events = lines.drop(3)
        if (events.any { !ascii(it, MAX_STAGE + 1 + MAX_FIELDS) ||
                !Stage.matches(it.substringBefore(' ')) }) return null
        return Snapshot(expected, order, header, reason, lost, events)
    }

    private fun read(dir: File, id: String): Snapshot? = runCatching {
        store(dir, id).openRead().use { input ->
            val bytes = ByteArray(MAX_ARCHIVE_BYTES + 1)
            var used = 0
            while (used < bytes.size) {
                val count = input.read(bytes, used, bytes.size - used)
                if (count <= 0) break
                used += count
            }
            if (used >= bytes.size) null else parse(bytes.copyOf(used), id)
        }
    }.getOrNull()

    private fun drain() {
        val dir = directory()
        loadOnce(dir)
        val writes = synchronized(lock) {
            entries.values.filter { it.dirty }.map {
                it.dirty = false
                it.snapshot()
            }
        }
        if (writes.isNotEmpty()) dir.mkdirs()
        for (snapshot in writes) {
            val target = store(dir, snapshot.id)
            val persisted = runCatching {
                val out = target.startWrite()
                try {
                    out.write(snapshot.diskBody().toByteArray(Charsets.US_ASCII))
                    target.finishWrite(out)
                } catch (error: Exception) {
                    target.failWrite(out)
                    throw error
                }
            }.isSuccess
            synchronized(lock) {
                if (persisted) diskIds.add(snapshot.id)
                else entries[snapshot.id]?.takeIf { it.order == snapshot.order }?.dirty = true
            }
        }
        val removed = synchronized(lock) { diskIds.filter { it !in entries } }
        removed.forEach { id ->
            if (Id.matches(id) && runCatching { store(dir, id).delete() }.isSuccess)
                synchronized(lock) { diskIds.remove(id) }
        }
    }

    fun reports(): List<WorkoutTraceReport> = runCatching {
        worker.submit<List<WorkoutTraceReport>> {
            drain()
            snapshotReports()
        }.get(2, TimeUnit.SECONDS)
    }.getOrElse { snapshotReports() }

    private fun snapshotReports(): List<WorkoutTraceReport> {
        val (snapshots, omitted) = synchronized(lock) {
            entries.values.map(Entry::snapshot).asReversed() to
                (largestOrder - entries.size).coerceAtLeast(0L)
        }
        return snapshots.map { it.report(omitted) }
    }

    internal fun stopForTest() { worker.shutdownNow() }
}
