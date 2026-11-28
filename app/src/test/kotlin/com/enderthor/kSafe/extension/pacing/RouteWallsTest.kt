package com.enderthor.kSafe.extension.pacing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteWallsTest {
    /** Piecewise-linear profile from (distance m, elevation m) points. */
    private fun profile(vararg pts: Pair<Double, Double>) =
        ElevationProfile(DoubleArray(pts.size) { pts[it].first }, DoubleArray(pts.size) { pts[it].second })

    @Test fun `16 percent over 200 m is one wall`() {
        val w = RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_200.0 to 132.0, 3_000.0 to 132.0)).single()
        assertEquals(1_000.0, w.startM, 15.0)
        assertEquals(1_200.0, w.endM, 15.0)
        assertEquals(16.0, w.avgGradePct, 1.0)
        assertEquals(16.0, w.maxGradePct, 0.5)
    }

    @Test fun `a 60 m kick at 20 percent is a wall`() {
        val w = RouteWalls.detect(profile(0.0 to 100.0, 2_000.0 to 100.0, 2_060.0 to 112.0, 3_000.0 to 112.0)).single()
        assertEquals(2_000.0, w.startM, 15.0)
        assertEquals(20.0, w.maxGradePct, 0.5)
    }

    @Test fun `a long 12 percent climb is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_500.0 to 160.0, 3_000.0 to 160.0)).isEmpty())
    }

    @Test fun `16 percent over only 60 m is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_060.0 to 109.6, 3_000.0 to 109.6)).isEmpty())
    }

    @Test fun `a steep descent is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 200.0, 1_000.0 to 200.0, 1_200.0 to 160.0, 3_000.0 to 160.0)).isEmpty())
    }

    @Test fun `two ramps 50 m apart are one wall`() {
        val w = RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_150.0 to 125.0, 1_200.0 to 125.0,
            1_350.0 to 150.0, 3_000.0 to 150.0)).single()
        assertEquals(1_000.0, w.startM, 15.0)
        assertEquals(1_350.0, w.endM, 15.0)
    }

    @Test fun `two ramps 1 km apart are two walls`() {
        assertEquals(2, RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_150.0 to 125.0, 2_150.0 to 125.0,
            2_300.0 to 150.0, 3_000.0 to 150.0)).size)
    }
}
