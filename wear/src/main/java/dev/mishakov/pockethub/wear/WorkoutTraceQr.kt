// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.pockethub.wear

/** A selected workout's compact, bounded export. No values from launch intents or other logs. */
private val workoutField = Regex("(?:^| )([A-Za-z]+)=([A-Za-z0-9_-]{1,40})(?= |$)")
private val workoutCue = Regex("[A-Za-z0-9_-]{1,18}")
private val workoutIdPattern = Regex("[0-9a-f]{32}")
private val audioObserved = setOf("marker", "frames-consumed")
private val audioFailed = setOf("not-playing", "short-head", "fallback-rejected", "exception")
private val audioSuppressed = setOf("muted", "voice-zero", "coalesced", "voice-inflight")
private val audioKnown = audioObserved + audioFailed + audioSuppressed

private fun workoutFields(line: String) =
    workoutField.findAll(line).associate { it.groupValues[1] to it.groupValues[2] }

internal fun workoutTraceShortId(id: String) = if (workoutIdPattern.matches(id)) id.take(8) else "????????"

internal fun workoutTraceState(body: String): String? =
    workoutFields(body.lineSequence().firstOrNull().orEmpty())["state"]?.takeIf { it == "open" || it == "closed" }

internal fun workoutTraceQrSummary(id: String, body: String): String {
    val lines = body.lineSequence().take(1002).toList()
    val meta = workoutFields(lines.firstOrNull().orEmpty())
    val lost = meta["lost"]?.toIntOrNull()?.takeIf { it >= 0 }
    val older = meta["olderOmitted"]?.toIntOrNull()?.takeIf { it >= 0 }
    val plan = linkedSetOf<String>()
    val decisions = mutableMapOf<String, String>()
    val starts = mutableSetOf<String>()
    val outcomes = mutableMapOf<String, String>()
    val attempts = mutableMapOf<String, Int>()
    val gap = mutableListOf<Pair<Int, String>>()
    val observedOrder = mutableMapOf<String, Int>()
    for ((index, line) in lines.withIndex()) {
        val stage = line.substringBefore(' ')
        if (stage !in listOf("PLAN", "DECIDE", "AUDIO", "GAP")) continue
        val fields = workoutFields(line)
        val cue = fields["cue"]?.takeIf(workoutCue::matches)
        val result = fields["result"]
        when (stage) {
            "PLAN" -> if (cue != null) { plan.add(cue); observedOrder[cue] = index }
            "DECIDE" -> if (cue != null && result in listOf("selected", "missed", "coalesced")) {
                decisions[cue] = requireNotNull(result)
                observedOrder[cue] = index
                if (result != "selected") gap += index to cue
            }
            "AUDIO" -> if (cue != null && result != null) {
                val attempt = fields["a"]?.toIntOrNull()
                val current = attempts[cue]
                // Ignore late callbacks from a PCM attempt superseded by a
                // newer retry/fallback for the same expected cue.
                if (attempt == null || current == null || attempt >= current) {
                    if (attempt != null && (current == null || attempt > current)) {
                        attempts[cue] = attempt
                        outcomes.remove(cue)
                    }
                    observedOrder[cue] = index
                    if (result == "submitted" || result == "fallback-accepted") starts.add(cue)
                    if (result in audioKnown || result == "fallback-accepted") outcomes[cue] = result
                }
            }
            "GAP" -> fields["last"]?.takeIf(workoutCue::matches)?.let { gap += index to it }
        }
    }
    val incomplete = plan.filter {
        decisions[it] == null || (decisions[it] == "selected" && outcomes[it] !in audioKnown)
    }
    for (cue in plan) {
        val outcome = outcomes[cue]
        if (cue in incomplete || outcome in audioFailed || outcome in audioSuppressed)
            gap += (observedOrder[cue] ?: 0) to cue
    }
    val lastGap = gap.maxByOrNull { it.first }?.second?.take(14) ?: "-"
    val metricsAvailable = workoutIdPattern.matches(id) && meta["workout"] == id && plan.isNotEmpty()
    val completeness = when {
        !metricsAvailable || lost == null || meta["state"] !in listOf("open", "closed") -> "?"
        lost != 0 || meta["state"] != "closed" || incomplete.isNotEmpty() || lines.size >= 1002 -> "0"
        else -> "1"
    }
    fun compact(value: Int?) = value?.coerceAtMost(999)?.toString() ?: "?"
    val counters = if (metricsAvailable) {
        val planned = compact(plan.size)
        val handled = compact(plan.count { decisions.containsKey(it) })
        val started = compact(plan.count { it in starts })
        val ended = compact(plan.count { outcomes[it] in audioObserved })
        val skipped = compact(plan.count { decisions[it] in listOf("missed", "coalesced") || outcomes[it] in audioSuppressed })
        val failed = compact(plan.count { outcomes[it] in audioFailed })
        "P$planned H$handled A$started E$ended S$skipped F$failed"
    } else "P? H? A? E? S? F?"
    return "ID ${workoutTraceShortId(id)} C$completeness L${compact(lost)} O${compact(older)}\n$counters\nG ${if (metricsAvailable) lastGap else "?"}"
}

internal fun workoutTraceQrDetails(body: String): List<String> =
    body.lineSequence().take(1002)
        .filter { it.startsWith("GAP ") || it.startsWith("DECIDE ") || it.startsWith("AUDIO ") }
        .filter { line -> line.all { it in ' '..'~' } }
        .toList().takeLast(5).map { it.take(80) }
