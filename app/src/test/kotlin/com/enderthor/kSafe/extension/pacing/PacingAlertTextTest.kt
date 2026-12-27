package com.enderthor.kSafe.extension.pacing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PacingAlertTextTest {
    private val conserve = PacingAlert(AlertSource.PACING, PacingState.CONSERVE, "CONSERVE#1", 2.1, 6.0, 7.0, 210, 0.8, null, false)
    private val fuel = PacingAlert(AlertSource.FUEL_HINT, null, "FUEL#1", 6.0, null, null, null, null, 80, false)
    private val intensity = PacingAlert(AlertSource.PACING, null, "INTENSITY#1", 2.1, 6.0, 7.0, null, null, null, false)
    private val wPrime = PacingAlert(AlertSource.W_PRIME, null, "W#1", 1.5, 2.0, 6.0, 250, 0.35, null, false)

    @Test fun `conserve puts the ceiling first`() {
        val t = PacingAlertText.render(conserve, es = true)
        assertEquals("Conserva para el puerto", t.title)
        assertEquals("Puerto en 2,1 km: ≤210 W", t.detail)
        assertEquals("Climb in 2.1 km: ≤210 W", PacingAlertText.render(conserve, es = false).detail)
    }

    @Test fun `conserve without a ceiling or block falls back`() {
        assertEquals("Climb in 2.1 km: ride it easy", PacingAlertText.render(conserve.copy(ceilingW = null), false).detail)
        assertEquals("Save energy", PacingAlertText.render(conserve.copy(blockKm = null, key = "CONSERVE#cond"), false).title)
    }

    @Test fun `high margin never says push`() {
        for (es in listOf(true, false)) {
            val t = PacingAlertText.render(conserve.copy(state = PacingState.HIGH_MARGIN, key = "HIGH_MARGIN#2", ceilingW = 260), es)
            assertEquals(if (es) "Margen alto" else "High margin", t.title)
            assertEquals(if (es) "Puerto en 2,1 km: hasta ~260 W" else "Climb in 2.1 km: up to ~260 W", t.detail)
            for (w in listOf("push", "aprieta", "ataca")) assertFalse(t.detail.contains(w, ignoreCase = true))
        }
    }

    @Test fun `unlogged fuel wording is cautious`() {
        assertEquals("Puerto en 6,0 km: ~80 g, come", PacingAlertText.render(fuel, true).detail)
        assertEquals("Climb in 6.0 km: ~80 g short", PacingAlertText.render(fuel.copy(withLogs = true), false).detail)
        // Without a climb distance the cautious wording stands alone.
        assertEquals("~80 g sin registrar. Come", PacingAlertText.render(fuel.copy(blockKm = null), true).detail)
    }

    @Test fun `w prime shows the balance percent`() {
        assertEquals("W′ 35 %: suelta antes", PacingAlertText.render(wPrime, true).detail)
        assertEquals("W′ 35%: ease off first", PacingAlertText.render(wPrime, false).detail)
    }

    @Test fun `intensity cue says ease off before the climb`() {
        val es = PacingAlertText.render(intensity, true); val en = PacingAlertText.render(intensity, false)
        assertEquals("Suelta antes del puerto", es.title); assertEquals("Puerto en 2,1 km: suelta el ritmo", es.detail)
        assertEquals("Ease off before the climb", en.title); assertEquals("Climb in 2.1 km: ease the pace", en.detail)
        assertEquals("Suelta el ritmo", PacingAlertText.render(intensity.copy(blockKm = null), true).detail)
    }

    @Test fun `a steep descent says so, without minus signs`() {
        val d = PacingAlert(AlertSource.WALL, null, "WALL#r#13730", 0.25, 1.64, -24.0, null, null, null, false, avgGradePct = -16.0)
        val es = PacingAlertText.render(d, true); val en = PacingAlertText.render(d, false)
        assertEquals("Bajada 24 %", es.title); assertEquals("En 250 m: 1640 m, media 16 %", es.detail)
        assertEquals("24% descent", en.title); assertEquals("In 250 m: 1640 m, avg 16%", en.detail)
        assertEquals("Rampa 24 %", PacingAlertText.render(d.copy(blockGradePct = 24.0, avgGradePct = 16.0), true).title)
    }

    @Test fun `every detail fits the 34 chars the device shows`() {
        val wall = PacingAlert(AlertSource.WALL, null, "WALL#r#1", 0.6, 12.34, -24.0, null, null, null, false, avgGradePct = -16.0)
        val alerts = listOf(
            wall, wall.copy(blockGradePct = 24.0, avgGradePct = 16.0), wall.copy(blockLenKm = null, avgGradePct = null),
            wall.copy(blockGradePct = 24.0, blockLenKm = null, avgGradePct = null),
            conserve, conserve.copy(blockKm = 123.4, ceilingW = 1260), conserve.copy(ceilingW = null, blockKm = 99.9, blockLenKm = 25.3, blockGradePct = 12.4),
            conserve.copy(blockKm = null), conserve.copy(state = PacingState.HIGH_MARGIN, blockKm = 123.4, ceilingW = 1260),
            conserve.copy(state = PacingState.HIGH_MARGIN, ceilingW = null), conserve.copy(state = PacingState.KEEP),
            fuel, fuel.copy(grams = 1200), fuel.copy(grams = 1200, withLogs = true), fuel.copy(grams = null, blockKm = 123.4), fuel.copy(grams = 1200, blockKm = 123.4), fuel.copy(grams = 1200, blockKm = 123.4, withLogs = true),
            wPrime, wPrime.copy(wPct = 1.0), wPrime.copy(wPct = null),
            intensity, intensity.copy(blockKm = 10.0), intensity.copy(blockKm = 123.4), intensity.copy(blockKm = null),
        )
        for (a in alerts) for (es in listOf(true, false)) {
            val t = PacingAlertText.render(a, es)
            if (a.blockKm != null && a.state != PacingState.KEEP && a.source == AlertSource.PACING)
                assertTrue(t.detail, t.detail.startsWith(if (es) "Puerto en " else "Climb in "))   // never readable as the climb's length
            assertTrue("'${t.detail}' (${t.detail.length})", t.detail.length <= 34)
            assertTrue(t.title.length <= 40)
        }
    }

    @Test fun `detail is hard-capped at 90`() {
        val d = PacingAlertText.render(conserve.copy(blockKm = 1.23456789e100), true).detail
        assertTrue(d.length <= 90); assertTrue(d.endsWith("…"))
    }
}
