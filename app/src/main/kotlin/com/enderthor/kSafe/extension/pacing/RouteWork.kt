package com.enderthor.kSafe.extension.pacing

/**
 * Work the rest of the route will take, from the work this rider has needed per unit of [ElevationProfile.climbCost]
 * so far on it. A mean-power × remaining-time projection reads an opening climb as the whole ride (35 real rides:
 * ~+30 % at 10–20 min, against ~10 % this way).
 */
class RouteWork {
    private var cost = 0.0
    private var kj = 0.0

    fun add(cost: Double, kj: Double) { if (cost > 0 && kj >= 0) { this.cost += cost; this.kj += kj } }

    /** kJ for a stretch of [cost]; null until [MIN_COST_M] has been ridden with work measured. */
    fun kjFor(cost: Double): Double? = if (this.cost >= MIN_COST_M) kj / this.cost * cost else null

    companion object { const val MIN_COST_M = 50.0 }
}
