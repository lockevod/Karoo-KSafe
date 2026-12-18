package com.enderthor.kSafe.extension.managers

import com.enderthor.kSafe.extension.managers.BuzzerClient.BeepResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmergencyBeepsSilentTest {
    private fun silent(
        audio: Boolean = false, headset: Boolean = false, setting: Boolean = true,
        bound: Boolean = true, last: BeepResult? = BeepResult.NEVER_CALLED,
    ) = emergencyBeepsSilent(audio, headset, setting, bound, last)

    @Test fun `audio on and no headset is never silent`() =
        assertFalse(silent(audio = true, setting = false, bound = false))

    @Test fun `muted with a working bypass is not silent`() = assertFalse(silent())

    @Test fun `muted with the buzzer setting off is silent`() = assertTrue(silent(setting = false))

    @Test fun `muted with the HAL unbound is silent`() = assertTrue(silent(bound = false))

    @Test fun `muted with a bound but failing HAL is silent`() {
        assertTrue(silent(last = BeepResult.GATED_BY_SECURITY))
        assertTrue(silent(last = BeepResult.TRANSACT_THREW))
        assertTrue(silent(last = BeepResult.TRANSACT_RETURNED_FALSE))
        assertFalse(silent(last = BeepResult.SUCCESS))
    }

    @Test fun `headset blocks SDK beeps even with audio on`() {
        assertTrue(silent(audio = true, headset = true, setting = false))
        assertFalse(silent(audio = true, headset = true))
    }
}
