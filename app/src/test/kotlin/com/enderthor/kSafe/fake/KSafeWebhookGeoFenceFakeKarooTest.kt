package com.enderthor.kSafe.fake

import com.enderthor.kSafe.R
import com.enderthor.kSafe.data.KSafeConfig
import com.enderthor.kSafe.extension.KSafeExtension
import fi.nikosavola.karooext.testing.HttpResponses
import fi.nikosavola.karooext.testing.robolectric.FakeKarooRule
import io.hammerhead.karooext.models.OnLocationChanged
import io.hammerhead.karooext.models.SystemNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KSafeWebhookGeoFenceFakeKarooTest {
    private val fakeKaroo = FakeKarooRule()
    private val ksafe = KSafeFakeKarooRule(fakeKaroo)

    @get:Rule val rules: RuleChain = RuleChain.outerRule(ksafe).around(fakeKaroo)

    private val karoo get() = fakeKaroo
    private val target = 60.17 to 24.94

    private val far = 60.20 to 24.94   // several km north of the target
    private val base = KSafeConfig(
        updateCheckEnabled = false,
        webhook1Enabled = true,
        webhook1Label = "Garage",
        webhook1Url = "https://hooks.example.com/garage",
        webhook1Method = "POST",
        webhook1Body = """{"open":true}""",
        webhook1GeoEnabled = true,
        webhook1GeoLat = target.first,
        webhook1GeoLon = target.second,
        webhook1GeoRadiusM = 50,
    )

    /** Taps with [replayed] as the position the Karoo repeats on subscribe, then sends [live] if given. */
    private fun tapNote(replayed: Pair<Double, Double>, live: Pair<Double, Double>?, config: KSafeConfig = base): String {
        ksafe.seed(config)
        karoo.system.responder = HttpResponses.success("ok".toByteArray())
        karoo.system.setLocation(replayed.first, replayed.second)
        ksafe.startExtension().bonusAction("trigger-webhook-1")
        ksafe.settleUntil(1.seconds, step = 100.milliseconds) {
            true.takeIf { OnLocationChanged.Params in karoo.system.consumerParams }
        }
        live?.let { karoo.system.setLocation(it.first, it.second) }
        return note()
    }

    private fun note() = ksafe.settleUntil(10.seconds, step = 1.seconds) {
        karoo.system.effectsOf<SystemNotification>().firstOrNull { it.header == "Garage" }
    }.message

    @Test
    fun `a geo-fenced tap inside the radius fires the request, whatever position was replayed`() {
        assertEquals("Garage ✓", tapNote(replayed = far, live = target))
        assertEquals(1, karoo.system.httpRequests.size)
    }

    @Test
    fun `a geo-fenced tap outside the radius is blocked before any request`() {
        val note = tapNote(replayed = target, live = far)
        assertTrue("expected a too-far block, got: $note", note.contains("max 50m"))
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a replayed position alone never opens the geo-fence`() {
        assertEquals(karoo.app.getString(R.string.webhook_blocked_no_gps), tapNote(replayed = target, live = null))
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a position replayed to the background sampler does not open the geo-fence either`() {
        ksafe.seed(base)
        karoo.system.setLocation(target.first, target.second)
        val host = ksafe.startExtension()
        ksafe.settleUntil(40.seconds, step = 1.seconds) {
            true.takeIf { KSafeExtension.getInstance()!!.getCurrentLocation() == target }
        }

        host.bonusAction("trigger-webhook-1")   // within the 5 s reuse window of that sample

        assertEquals(karoo.app.getString(R.string.webhook_blocked_no_gps), note())
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a geo-fenced tap without a GPS fix is blocked`() {
        ksafe.seed(base)
        val host = ksafe.startExtension()

        host.bonusAction("trigger-webhook-1")

        // getFreshFix waits out its 3 s one-shot timeout before reporting no fix.
        val note = ksafe.settleUntil(20.seconds) {
            karoo.system.effectsOf<SystemNotification>().firstOrNull { it.header == "Garage" }
        }
        assertEquals(karoo.app.getString(R.string.webhook_blocked_no_gps), note.message)
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a geo-fenced tap with no target configured is blocked`() {
        val note = tapNote(target, target, base.copy(webhook1GeoLat = 0.0, webhook1GeoLon = 0.0))
        assertEquals(karoo.app.getString(R.string.webhook_blocked_no_target), note)
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a disabled webhook slot is blocked before any request`() {
        ksafe.seed(base.copy(webhook1Enabled = false))
        val host = ksafe.startExtension()

        host.bonusAction("trigger-webhook-1")

        val note = karoo.awaitEffect<SystemNotification> { it.header == "Garage" }
        assertEquals(karoo.app.getString(R.string.webhook_blocked_disabled), note.message)
        assertTrue(karoo.system.httpRequests.isEmpty())
    }

    @Test
    fun `a webhook with no URL is blocked before any request`() {
        ksafe.seed(base.copy(webhook1Url = ""))
        val host = ksafe.startExtension()

        host.bonusAction("trigger-webhook-1")

        val note = karoo.awaitEffect<SystemNotification> { it.header == "Garage" }
        assertEquals(karoo.app.getString(R.string.webhook_blocked_no_url), note.message)
        assertTrue(karoo.system.httpRequests.isEmpty())
    }
}
