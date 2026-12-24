package com.enderthor.kSafe.extension.pacing

/**
 * Work the rest of the route will take. Climbing is priced by physics (lifting rider + bike); the rest, per metre not
 * descending, by what this rider has needed so far. Keeping them apart matters: one pooled rate prices the climbs ahead
 * at a fast flat start's rate, and mean power × remaining time reads an opening climb as the whole ride. On 35 real
 * rides: ~5 % median error at 10–20 min, against ~+30 % with mean power.
 */
class RouteWork {
    private var gainM = 0.0
    private var flatM = 0.0
    private var kj = 0.0

    fun add(gainM: Double, flatM: Double, kj: Double) { this.gainM += gainM; this.flatM += flatM; this.kj += kj }

    fun kjFor(gainM: Double, flatM: Double, riderKg: Double): Double {
        val liftKjPerM = (riderKg + BIKE_KG) * 9.81 / 1000.0
        val flatKjPerM = ((kj - liftKjPerM * this.gainM + PRIOR_KJ_PER_M * PRIOR_M) / (this.flatM + PRIOR_M)).coerceAtLeast(0.0)
        return liftKjPerM * gainM + flatKjPerM * flatM
    }

    companion object {
        const val BIKE_KG = 10.0
        /** Starting point for the flat rate, weighing as much as [PRIOR_M] ridden. */
        const val PRIOR_KJ_PER_M = 0.017
        const val PRIOR_M = 3_000.0
    }
}
