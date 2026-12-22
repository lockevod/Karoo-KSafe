package com.enderthor.kSafe.extension.pacing

/**
 * Work the rest of the route will take, from the work this rider has needed per unit of [ElevationProfile.climbCost]
 * so far on it. A mean-power × remaining-time projection reads an opening climb as the whole ride (35 real rides:
 * ~+30 % at 10–20 min, against ~10 % this way).
 *
 * The learned rate stays within [MIN_RATIO]–[MAX_RATIO] of the physical one (lifting rider + bike one metre): a fast
 * flat start costs far more per unit than a climb does, and unbounded it would price the climbs ahead at that rate.
 */
class RouteWork {
    private var cost = 0.0
    private var kj = 0.0

    fun add(cost: Double, kj: Double) { if (cost > 0 && kj >= 0) { this.cost += cost; this.kj += kj } }

    /** kJ for a stretch of [cost]. Until [MIN_COST_M] has been ridden with work measured, the physical rate alone. */
    fun kjFor(cost: Double, riderKg: Double): Double {
        val physical = (riderKg + BIKE_KG) * 9.81 / 1000.0
        val rate = if (this.cost >= MIN_COST_M) (kj / this.cost).coerceIn(MIN_RATIO * physical, MAX_RATIO * physical) else physical
        return rate * cost
    }

    companion object {
        const val MIN_COST_M = 50.0
        const val BIKE_KG = 10.0
        const val MIN_RATIO = 0.8
        const val MAX_RATIO = 1.25
    }
}
