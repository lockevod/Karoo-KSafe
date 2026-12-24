package com.enderthor.kSafe.extension.pacing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteWorkTest {
    private val lift = 80 * 9.81 / 1000.0      // 70 kg rider + 10 kg bike, kJ per metre climbed

    @Test fun `with nothing learned climbs are physics and the flat is the prior`() {
        assertEquals(lift * 100 + 17.0, RouteWork().kjFor(100.0, 1_000.0, 70.0), 1e-9)
    }

    @Test fun `a hard flat start raises the flat, never the climb`() {
        val w = RouteWork(); w.add(0.0, 20_000.0, 500.0)
        assertEquals(lift * 1_000, w.kjFor(1_000.0, 0.0, 70.0), 1e-9)
        assertEquals(24.0, w.kjFor(0.0, 1_000.0, 70.0), 0.5)
    }

    @Test fun `a long flat ride is projected near its own rate`() {      // 200 W at 30 km/h = 24 kJ/km
        val w = RouteWork(); w.add(0.0, 20_000.0, 480.0)
        assertEquals(24.0 * 80, w.kjFor(0.0, 80_000.0, 70.0), 100.0)
    }

    @Test fun `less work than the climbing alone never makes the flat negative`() {
        val w = RouteWork(); w.add(1_000.0, 0.0, 100.0)
        assertTrue(w.kjFor(0.0, 1_000.0, 70.0) >= 0.0)
    }

    @Test fun `descents are free and the route past the profile counts as flat`() {
        val p = ElevationProfile(doubleArrayOf(0.0, 1_000.0, 2_000.0, 3_000.0), doubleArrayOf(100.0, 100.0, 40.0, 40.0))
        assertEquals(2_000.0, p.pedalledBetween(0.0, 3_000.0), 100.0)
        assertEquals(50_000.0, p.pedalledBetween(3_000.0, 53_000.0), 1e-6)
        assertEquals(50_000.0, p.pedalledBetween(10_000.0, 60_000.0), 1e-6)
    }
}
