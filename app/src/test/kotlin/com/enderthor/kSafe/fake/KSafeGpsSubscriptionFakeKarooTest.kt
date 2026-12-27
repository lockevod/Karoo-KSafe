package com.enderthor.kSafe.fake

import com.enderthor.kSafe.data.KSafeConfig
import com.enderthor.kSafe.extension.KSafeExtension
import com.enderthor.kSafe.extension.pacing.TestPolyline
import fi.nikosavola.karooext.testing.robolectric.FakeKarooRule
import io.hammerhead.karooext.models.DataType
import io.hammerhead.karooext.models.OnLocationChanged
import io.hammerhead.karooext.models.OnNavigationState
import io.hammerhead.karooext.models.OnStreamState
import io.hammerhead.karooext.models.RideState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.time.Duration.Companion.seconds

// Battery: every open GPS subscription is ~1 Binder call + JSON decode per second.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class KSafeGpsSubscriptionFakeKarooTest {
    private val fakeKaroo = FakeKarooRule()
    private val ksafe = KSafeFakeKarooRule(fakeKaroo)

    @get:Rule val rules: RuleChain = RuleChain.outerRule(ksafe).around(fakeKaroo)

    private val karoo get() = fakeKaroo

    private fun samplerSubscribed() = OnLocationChanged.Params in karoo.system.consumerParams
    private fun pacingSubscribed() =
        OnStreamState.StartStreaming(DataType.Type.LOCATION) in karoo.system.consumerParams
    private fun cached() = KSafeExtension.getInstance()!!.getCurrentLocation()

    @Test
    fun `each sample ends on a live fix, not on the replayed one, and unsubscribes`() {
        ksafe.seed(KSafeConfig(updateCheckEnabled = false))
        karoo.system.setLocation(60.17, 24.94)
        ksafe.startExtension()
        ksafe.settle(10.seconds)
        assertFalse("subscribed between samples", samplerSubscribed())

        // The fake replays the last position on subscribe: possibly old, so the sample is not over.
        ksafe.settleUntil(40.seconds) { true.takeIf { cached() == 60.17 to 24.94 } }
        assertTrue("a replay alone must not end the sample", samplerSubscribed())

        karoo.system.setLocation(60.20, 24.99)
        ksafe.settleUntil(5.seconds, step = 1.seconds) { true.takeIf { cached() == 60.20 to 24.99 } }
        ksafe.settle(2.seconds)
        assertFalse("still subscribed after the live fix", samplerSubscribed())

        ksafe.settleUntil(40.seconds, step = 5.seconds) { true.takeIf { samplerSubscribed() } }
    }

    @Test
    fun `a second replay after a lost subscription is not taken for a live fix`() {
        ksafe.seed(KSafeConfig(updateCheckEnabled = false))
        karoo.system.setLocation(60.17, 24.94)
        ksafe.startExtension()
        ksafe.settleUntil(40.seconds) { true.takeIf { cached() == 60.17 to 24.94 } }

        val first = locationConsumerId()
        assertTrue(karoo.system.completeConsumer(first))
        // Longer than the resubscription delay, shorter than the 30 s to the next sample.
        ksafe.settle(15.seconds)
        assertTrue("the second replay ended the sample", samplerSubscribed())
        assertTrue("never resubscribed", locationConsumerId() != first)
    }

    private fun locationConsumerId() =
        karoo.system.consumerIds[karoo.system.consumerParams.indexOf(OnLocationChanged.Params)]

    @Test
    fun `without GPS the sampler keeps waiting and takes the first fix that appears`() {
        ksafe.seed(KSafeConfig(updateCheckEnabled = false))
        ksafe.startExtension()
        ksafe.settleUntil(40.seconds, step = 5.seconds) { true.takeIf { samplerSubscribed() } }
        ksafe.settle(60.seconds)
        assertEquals(0.0 to 0.0, cached())

        karoo.system.setLocation(60.17, 24.94)
        ksafe.settleUntil(5.seconds, step = 1.seconds) { true.takeIf { cached() == 60.17 to 24.94 } }
    }

    @Test
    fun `pacing subscribes to GPS only while a route is loaded`() {
        ksafe.seed(KSafeConfig(updateCheckEnabled = false, pacingEnabled = true))
        ksafe.startExtension()
        karoo.system.setRideState(RideState.Recording)
        ksafe.settle(5.seconds)
        assertFalse("no route: nothing to project onto", pacingSubscribed())

        karoo.system.setNavigation(route())
        ksafe.settleUntil(10.seconds, step = 1.seconds) { true.takeIf { pacingSubscribed() } }

        karoo.system.setNavigation(OnNavigationState.NavigationState.Idle)
        ksafe.settleUntil(10.seconds, step = 1.seconds) { true.takeIf { !pacingSubscribed() } }

        // A second route in the same ride gets its position back.
        karoo.system.setNavigation(route())
        ksafe.settleUntil(10.seconds, step = 1.seconds) { true.takeIf { pacingSubscribed() } }

        karoo.system.setRideState(RideState.Idle)
        ksafe.settleUntil(10.seconds, step = 1.seconds) { true.takeIf { !pacingSubscribed() } }
    }

    private fun route() = OnNavigationState.NavigationState.NavigatingRoute(
        routePolyline = TestPolyline.latLng(listOf(0.0 to 0.0, 0.0 to 0.2)),
        routeDistance = 22_264.0,
        routeElevationPolyline = TestPolyline.elev(listOf(0.0 to 100.0, 22_264.0 to 450.0)),
        rejoinPolyline = null, rejoinDistance = null, name = "t", reversed = false, breadcrumb = false,
        pois = emptyList(), climbs = emptyList(),
    )
}
