package com.enderthor.kSafe.extension.pacing

/** WALL (steep ramp or descent just ahead) is held back only by an emergency or a medical alert, never by the pacing gap.
 *  WELLNESS = the heart-rate drift warning: advice, so it gaps the rest but not a WALL. */
enum class AlertSource(val priority: Int) { EMERGENCY(0), MEDICAL(1), WALL(2), WELLNESS(3), W_PRIME(4), PACING(5), FUEL_HINT(6), FUEL_DEFICIT(7), FUEL_TIME(8) }
data class AlertCandidate(val source: AlertSource, val key: String, val severity: Double)
/** [bypass]: a rule that would have dropped the candidate was waived (logged as PACE_ADV bypass=). */
data class ArbiterVerdict(val fire: Boolean, val suppressedBy: String?, val bypass: String? = null)

/** Cross-source arbitration (spec §3.8). Drop, never queue. Lower priority number = more important. */
class AlertArbiter {
    private val lastBySource = HashMap<AlertSource, Long>()
    private val lastByKey = HashMap<String, Pair<Long, Double>>()
    private var lastPacing: Triple<Long, String, Double>? = null

    fun evaluate(c: AlertCandidate, nowMs: Long, emergencyActive: Boolean): ArbiterVerdict {
        if (emergencyActive && c.source != AlertSource.EMERGENCY) return ArbiterVerdict(false, "emergency")
        // Pacing / W′ advice keeps GAP_MS after ANY alert the rider saw; other sources only after a more important one.
        val pacing = c.source == AlertSource.PACING || c.source == AlertSource.W_PRIME
        // A wall warning is a 12 s terrain cue: it holds the rest back only while it is on screen, so it never eats a climb's advice.
        for ((src, at) in lastBySource) if ((pacing || (src != c.source && src.priority <= c.source.priority)) &&
            nowMs - at < (if (src == AlertSource.WALL) WALL_GAP_MS else GAP_MS))
            return ArbiterVerdict(false, "gap:${src.name}")
        var bypass: String? = null
        if (pacing) {
            lastPacing?.let { (at, key, sev) ->
                val harderLaterBlock = block(key) != block(c.key) && c.severity > sev
                // The ease-off cue is a heads-up, not the block's advice: it never blocks that block's
                // CONSERVE / HIGH_MARGIN (still 3 min after it, by the gap above).
                val afterCue = key.startsWith(PacingAdvisor.INTENSITY_KEY_PREFIX) && block(key) == block(c.key) &&
                    (c.key.startsWith("${PacingState.CONSERVE}#") || c.key.startsWith("${PacingState.HIGH_MARGIN}#"))
                if (nowMs - at < PACING_RATE_MS) {
                    if (afterCue) bypass = "after_cue"
                    else if (!harderLaterBlock) return ArbiterVerdict(false, "pacing_rate")
                }
            }
        }
        lastByKey[c.key]?.let { (at, sev) ->
            if (nowMs - at < REPEAT_MS && c.severity < sev + WORSE_DELTA) return ArbiterVerdict(false, "repeat")
        }
        return ArbiterVerdict(true, null, bypass)
    }

    fun recordFired(source: AlertSource, key: String, severity: Double, nowMs: Long) {
        lastBySource[source] = nowMs; lastByKey[key] = nowMs to severity
        if (source == AlertSource.PACING || source == AlertSource.W_PRIME) lastPacing = Triple(nowMs, key, severity)
    }

    /** An alert fired by another subsystem (carbs, hydration, medical, wellness). */
    fun recordExternal(source: AlertSource, nowMs: Long) { lastBySource[source] = nowMs }

    private fun block(key: String) = key.substringAfter('#', "")

    companion object {
        const val GAP_MS = 3 * 60_000L
        const val WALL_GAP_MS = 20_000L
        const val PACING_RATE_MS = 10 * 60_000L
        const val REPEAT_MS = 30 * 60_000L
        const val WORSE_DELTA = 0.1
    }
}
