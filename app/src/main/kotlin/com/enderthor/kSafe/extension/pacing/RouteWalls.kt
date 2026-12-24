package com.enderthor.kSafe.extension.pacing

import kotlin.math.roundToLong

/** A short, very steep stretch on the route, in riding-direction distances. Negative grades = a descent. */
data class Wall(val startM: Double, val endM: Double, val avgGradePct: Double, val maxGradePct: Double) {
    val lengthM: Double get() = endM - startM
    val key: Long get() = startM.roundToLong()
}

/**
 * Steep-wall detector on the route elevation profile: ≥ [LONG_GRADE_PCT] averaged over [LONG_WINDOW_M], or
 * ≥ [SHORT_GRADE_PCT] over [SHORT_WINDOW_M] (a short kick). Ramps closer than [MERGE_GAP_M] are one wall, unless a steep descent lies between them.
 * Limited by the profile's point spacing: a kick shorter than it is averaged out. The Karoo profile is also smoother
 * than the road (field 2026-12-08: a real 20 % ramp reads 14.8 % / 50 m), so the limits sit below what they aim for.
 * Descents use the same limits: over 92 field rides that gives as many warnings as the climbs (3.7 vs 3.2 per 20 km).
 */
object RouteWalls {
    const val LONG_WINDOW_M = 100.0
    const val LONG_GRADE_PCT = 13.0
    const val SHORT_WINDOW_M = 50.0
    const val SHORT_GRADE_PCT = 16.0
    private const val STEP_M = 10.0
    private const val MERGE_GAP_M = 100.0
    /** Start / end trimmed to where the slope really is steep (the windows overhang flat ground). */
    private const val EDGE_GRADE_PCT = 10.0
    private const val MAX_PLAUSIBLE_GRADE_PCT = 40.0

    /** Climbs and descents, in riding order. */
    fun detect(p: ElevationProfile): List<Wall> =
        (climbs(p) + climbs(p.flipped()).map { it.copy(avgGradePct = -it.avgGradePct, maxGradePct = -it.maxGradePct) })
            .sortedBy { it.startM }

    private fun climbs(p: ElevationProfile): List<Wall> {
        val spans = ArrayList<DoubleArray>()   // [from, to, windowGrade]
        for (a in windowStarts(p)) {
            if (a + SHORT_WINDOW_M <= p.totalM) {
                val g50 = grade(p, a, a + SHORT_WINDOW_M)
                if (g50 >= SHORT_GRADE_PCT) spans += doubleArrayOf(a, a + SHORT_WINDOW_M, g50)
            }
            if (a + LONG_WINDOW_M <= p.totalM) {
                val g100 = grade(p, a, a + LONG_WINDOW_M)
                if (g100 >= LONG_GRADE_PCT) spans += doubleArrayOf(a, a + LONG_WINDOW_M, g100)
            }
        }
        if (spans.isEmpty()) return emptyList()
        spans.sortBy { it[0] }
        val out = ArrayList<Wall>()
        var from = spans[0][0]; var to = spans[0][1]
        for (s in spans.drop(1)) {
            // A gap that is steep the other way splits them: the second one needs its own warning.
            if (s[0] <= to || (s[0] - to <= MERGE_GAP_M && grade(p, to, s[0]) > -EDGE_GRADE_PCT)) to = maxOf(to, s[1])
            else { out += wall(p, from, to); from = s[0]; to = s[1] }
        }
        out += wall(p, from, to)
        // A one-point jump (bridge, tunnel, cliff edge in the data) is not a ridden ramp.
        return out.filter { it.avgGradePct <= MAX_PLAUSIBLE_GRADE_PCT }
    }

    /** The 10 m grid plus every window edge on a profile point: on a piecewise-linear profile the steepest window
     *  of a given length has an edge on a point, so an off-grid ramp is never averaged under its threshold. */
    private fun windowStarts(p: ElevationProfile): DoubleArray {
        val bp = p.breakpoints
        val out = ArrayList<Double>((p.totalM / STEP_M).toInt() + 3 * bp.size + 1)
        var a = 0.0
        while (a < p.totalM) { out += a; a += STEP_M }
        for (d in bp) { out += d; out += d - SHORT_WINDOW_M; out += d - LONG_WINDOW_M }
        return out.filter { it >= 0.0 }.sorted().toDoubleArray()
    }

    private fun wall(p: ElevationProfile, from: Double, to: Double): Wall {
        var s = from; var e = to
        while (e - s > STEP_M && grade(p, s, s + STEP_M) < EDGE_GRADE_PCT) s += STEP_M
        while (e - s > STEP_M && grade(p, e - STEP_M, e) < EDGE_GRADE_PCT) e -= STEP_M
        var max = 0.0; var x = s
        while (x + SHORT_WINDOW_M <= e + 1e-6) { max = maxOf(max, grade(p, x, x + SHORT_WINDOW_M)); x += STEP_M }
        if (max == 0.0) max = grade(p, s, e)   // wall shorter than the short window after trimming
        return Wall(s, e, grade(p, s, e), max)
    }

    private fun grade(p: ElevationProfile, a: Double, b: Double) = (p.eleAt(b) - p.eleAt(a)) / (b - a) * 100.0
}
