package com.enderthor.kSafe.extension.pacing

import org.junit.Assert.assertEquals
import org.junit.Test

class RouteWorkTest {
    private val physical = 80 * 9.81 / 1000.0      // 70 kg rider + 10 kg bike

    @Test fun `before enough is learned the physical rate applies`() {
        val w = RouteWork(); w.add(49.0, 500.0)
        assertEquals(physical * 100, w.kjFor(100.0, 70.0), 1e-9)
    }

    @Test fun `the learned rate is used within the bounds and clamped outside them`() {
        fun rate(r: Double) = RouteWork().apply { add(100.0, 100 * physical * r) }.kjFor(1.0, 70.0) / physical
        assertEquals(1.1, rate(1.1), 1e-9)
        assertEquals(RouteWork.MAX_RATIO, rate(2.0), 1e-9)
        assertEquals(RouteWork.MIN_RATIO, rate(0.1), 1e-9)
    }
}
