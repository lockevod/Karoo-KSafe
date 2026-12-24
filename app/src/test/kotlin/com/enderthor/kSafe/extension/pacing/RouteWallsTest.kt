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

    // Codex review: a ramp off the 10 m grid must not be averaged below its threshold.
    @Test fun `a 50 m kick at 19 percent off the sampling grid is a wall`() {
        assertEquals(1, RouteWalls.detect(profile(0.0 to 100.0, 1_005.0 to 100.0, 1_055.0 to 109.5, 3_000.0 to 109.5)).size)
    }

    @Test fun `a 100 m ramp at 15_5 percent off the grid is a wall`() {
        assertEquals(1, RouteWalls.detect(profile(0.0 to 100.0, 1_003.0 to 100.0, 1_103.0 to 115.5, 3_000.0 to 115.5)).size)
    }

    @Test fun `an elevation spike is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_010.0 to 109.0, 3_000.0 to 109.0)).isEmpty())
    }

    @Test fun `a long 12 percent climb is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_500.0 to 160.0, 3_000.0 to 160.0)).isEmpty())
    }

    @Test fun `15 percent over only 60 m is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_060.0 to 109.0, 3_000.0 to 109.0)).isEmpty())
    }

    @Test fun `a steep descent is a wall with negative grades`() {
        val w = RouteWalls.detect(profile(0.0 to 200.0, 1_000.0 to 200.0, 1_200.0 to 160.0, 3_000.0 to 160.0)).single()
        assertEquals(1_000.0, w.startM, 15.0)
        assertEquals(1_200.0, w.endM, 15.0)
        assertEquals(-20.0, w.avgGradePct, 1.0)
        assertEquals(-20.0, w.maxGradePct, 0.5)
    }

    @Test fun `a long 12 percent descent is not a wall`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 200.0, 1_000.0 to 200.0, 1_500.0 to 140.0, 3_000.0 to 140.0)).isEmpty())
    }

    @Test fun `a drop in the data is not a descent`() {
        assertTrue(RouteWalls.detect(profile(0.0 to 200.0, 1_000.0 to 200.0, 1_060.0 to 140.0, 3_000.0 to 140.0)).isEmpty())
    }

    @Test fun `climb and descent over a crest are two walls in riding order`() {
        val w = RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_200.0 to 140.0, 1_400.0 to 100.0, 3_000.0 to 100.0))
        assertEquals(listOf(true, false), w.map { it.maxGradePct > 0 })
        assertTrue(w[0].startM < w[1].startM)
    }

    // Review: a ramp between two descents must not hide the second one.
    @Test fun `two descents with a steep ramp between them are two descents`() {
        val w = RouteWalls.detect(profile(0.0 to 200.0, 3_000.0 to 200.0, 3_100.0 to 180.0, 3_180.0 to 196.0,
            3_330.0 to 166.0, 6_000.0 to 166.0))
        assertEquals(listOf(-1, 1, -1), w.map { if (it.maxGradePct < 0) -1 else 1 })
        assertEquals(3_180.0, w[2].startM, 15.0)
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

    // Field 2026-12-08: a real 20 % ramp the Karoo profile smooths to 13.5 % over 100 m.
    @Test fun `a ramp smoothed to 13_5 percent over 100 m is a wall`() {
        assertEquals(1, RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_100.0 to 113.5, 3_000.0 to 113.5)).size)
    }

    @Test fun `a 17 percent kick of 50 m is a wall`() {
        assertEquals(1, RouteWalls.detect(profile(0.0 to 100.0, 1_000.0 to 100.0, 1_050.0 to 108.5, 3_000.0 to 108.5)).size)
    }
}
