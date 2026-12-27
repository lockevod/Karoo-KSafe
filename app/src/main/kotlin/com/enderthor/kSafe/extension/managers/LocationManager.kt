package com.enderthor.kSafe.extension.managers

import com.enderthor.kSafe.BuildConfig
import com.enderthor.kSafe.extension.streamLocation
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.OnLocationChanged
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** An immutable GPS fix — latitude, longitude and the wall-clock time it was sampled. */
data class GpsFix(val lat: Double, val lng: Double, val sampleTimeMs: Long)

/**
 * Tracks the device's GPS position.
 *
 * The background sampler started by [start] subscribes every [LOCATION_SAMPLE_MS] just long
 * enough to take a live fix, so no GPS subscription stays open between samples.
 *
 * The accuracy contract for emergency dispatch is owned by [getFreshLocationLink], not
 * by the cached value:
 *  - If the cache is fresh enough ([REUSE_CACHED_FRESH_MS]), reuse it — covers a
 *    thundering-herd of emergency messages fired within seconds of each other (rare).
 *  - Otherwise OPEN A FRESH ONE-SHOT CONSUMER and take a live SDK emission. Cost
 *    ~1-5 s for the fresh fix, but the message contains the rider's actual current
 *    location, not an older sample.
 *
 * Net effect: ~240 GPS events/h instead of ~3600. An alert gets a near-real-time fix when
 * GPS answers within its timeout, and otherwise the last background sample.
 */
class LocationManager(
    private val karooSystem: KarooSystemService,
    private val scope: CoroutineScope
) {
    // (Constants in the companion object at the bottom of the file.)

    // @Volatile: the fix is written from the location-stream coroutine on Default and
    // read from any dispatcher when an emergency builds the {location} link. Storing
    // lat+lng+timestamp as a single immutable [GpsFix] behind ONE volatile reference
    // means a reader always gets a self-consistent triple — it can never pair a
    // latitude from one sample with a longitude from the next. Reference writes are
    // atomic; volatile supplies the cross-thread visibility.
    @Volatile private var lastFix: GpsFix? = null
    /** First event of a subscription: maybe an old position replayed by the Karoo, so its age is unknown.
     *  Good enough as a last known position (SOS text), never as proof of where the rider is now
     *  (geo-fence, 5 s reuse). Null once a live event arrives. */
    @Volatile private var replayedFix: GpsFix? = null
    // @Volatile + @Synchronized start()/stop(): the connect callback fires on a Karoo binder
    // thread and can re-enter start() on a rapid reconnect. Without serialisation two concurrent
    // start() calls could both read the prior locationJob, both cancel it, both launch, and lose
    // one assignment — orphaning a GPS collector coroutine for the rest of the service lifetime.
    @Volatile private var locationJob: Job? = null

    /** The last known position, live or replayed, or null if none yet. */
    fun currentFix(): GpsFix? = replayedFix ?: lastFix

    /** Stores event number [index] of a subscription; returns the fix only when it is live. */
    private fun store(index: Int, event: OnLocationChanged): GpsFix? {
        val fix = GpsFix(event.lat, event.lng, System.currentTimeMillis())
        if (index == 0) { replayedFix = fix; return null }
        lastFix = fix
        replayedFix = null
        return fix
    }

    @Synchronized
    fun start() {
        // Defensive cancel of any prior job — Karoo system reconnects can re-fire
        // the connect callback while a previous collector is still alive. Without
        // this an orphaned collector would leak forever (its reference is
        // overwritten by the new `locationJob =` below so stop() can't reach it).
        locationJob?.cancel()
        locationJob = scope.launch {
            // K6 — retry-on-throw wrapper. Without this, an upstream exception
            // (RemoteException during a Karoo Companion rebind, IllegalStateException
            // from a service-binder hiccup, NoSuchElementException on an empty flow,
            // etc.) would terminate the collector coroutine permanently. The connect
            // callback only re-runs start() on a connected=true transition — a
            // companion-side throw with no disconnect callback never re-fires it,
            // so currentFix() would return a stale GpsFix for the rest of the ride
            // and any webhook geo-fence would compute distances against obsolete
            // coordinates. Emergency dispatch isn't affected (getFreshLocationLink
            // opens its own one-shot consumer with H5's broad catch), but webhook
            // geo-fence and the rider's last-known-position calibration log entries
            // would silently degrade.
            // RETAINED DELIBERATELY, even though streamLocation() now retries internally.
            // retryKarooStream sits INSIDE the wrapper and only ever sees upstream
            // terminations (KarooStreamEnded); it is transparent to anything thrown
            // downstream of it. Without this catch such an exception would kill
            // locationJob permanently. There is no double retry: SDK terminations are
            // absorbed inside the wrapper and never reach here.
            while (true) {
                delay(LOCATION_SAMPLE_MS)
                try {
                    // Up to the first live event (see [store]), then unsubscribe. Throttling an open
                    // stream does not save this cost: every event still arrives as a Binder call plus
                    // a JSON decode, ~1/s around the clock, before any operator can drop it.
                    // No timeout on purpose: giving up would miss fixes the SOS falls back on, and a
                    // silent subscription costs no events.
                    validLocations().first { (i, event) -> store(i, event) != null }
                    if (BuildConfig.DEBUG) Timber.d("Location sampled")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Location sample threw — trying again at the next sample")
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        locationJob?.cancel()
        locationJob = null
    }

    /** H8 — skips non-finite and Null-Island (0,0) coordinates: NaN would pass the geo-fence check. */
    private fun validLocations() = karooSystem.streamLocation()
        .filter { (_, e) -> e.lat.isFinite() && e.lng.isFinite() && !(e.lat == 0.0 && e.lng == 0.0) }

    /**
     * The cached live fix if it is under [REUSE_CACHED_FRESH_MS] old, otherwise a live read from GPS.
     * Null when none arrives within [timeoutMs], or within [LIVE_WAIT_MS] of the first event (an SOS
     * must not wait long), or the SDK throws. That first event is kept as [replayedFix].
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun freshFix(timeoutMs: Long): GpsFix? {
        val now = System.currentTimeMillis()
        // The lower bound matters: GPS can step the clock back, and a "future" fix is not fresh.
        lastFix?.takeIf { now - it.sampleTimeMs in 0 until REUSE_CACHED_FRESH_MS }?.let { return it }
        var live: GpsFix? = null
        try {
            withTimeoutOrNull(timeoutMs) {
                validLocations()
                    .onEach { (i, event) -> live = store(i, event) }
                    .transformLatest { (i, _) ->
                        if (i == 0) delay(LIVE_WAIT_MS)
                        emit(Unit)
                    }
                    .first()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // H5 — RemoteException / IllegalStateException during a Companion rebind, or any other
            // provider glitch: the callers fall back to the cache, an alert must always go out.
            Timber.w(e, "Fresh location threw")
        }
        if (live == null) Timber.w("No live location")
        return live
    }

    /** Returns the cached Google Maps link, or null if no fix has been stored yet. */
    fun getLocationLink(): String? {
        val fix = currentFix() ?: return null
        if (fix.lat == 0.0 && fix.lng == 0.0) return null
        return "https://maps.google.com/?q=${fix.lat},${fix.lng}"
    }

    /**
     * Tries to obtain a fresh GPS fix within [timeoutMs] milliseconds, mirroring the
     * cache-then-fresh-then-fallback logic of [getFreshLocationLink] but returning
     * the raw [GpsFix] for callers that need the coordinates (not a Maps link) —
     * specifically the webhook geo-fence distance check.
     *
     * **Why webhooks need this.** The background sampler started by [start] takes a fix
     * every [LOCATION_SAMPLE_MS], so [currentFix] can be that stale (2 min in the
     * builds this was written for). A rider who has just arrived at the webhook target spot would tap the
     * field, the geo-fence would compute distance against the position two minutes
     * earlier (~200-400 m back along the route), and the request would be blocked
     * — even though the rider IS at the target. The blocked-then-eventually-works
     * pattern observed in v1.2 and earlier 2.0 builds matched exactly this: 2-3 taps
     * spaced out until the next background sample let a fresh fix through.
     *
     * **Cost.** Webhook taps are rider-initiated and infrequent (a handful per
     * ride). The 5 s [REUSE_CACHED_FRESH_MS] window absorbs rapid retries so a
     * double-tap doesn't pay for two IPC round-trips.
     */
    suspend fun getFreshFix(timeoutMs: Long = 3_000L): GpsFix? =
        freshFix(timeoutMs) ?: lastFix.freshEnoughForFallback()

    /**
     * Tries to obtain a fresh GPS fix within [timeoutMs] milliseconds.
     * If the fix arrives in time, the cache is updated and the fresh link is returned.
     * If the timeout expires, the cached link (possibly null) is returned instead.
     *
     * Call this when an alert is about to be sent so the location is as accurate as possible.
     *
     * **Reuses the cached fix without opening a new consumer if the last sample is less
     * than [REUSE_CACHED_FRESH_MS] old**: several alerts within seconds share one fix instead
     * of each paying a Karoo IPC round-trip that slows the emergency dispatch.
     */
    suspend fun getFreshLocationLink(timeoutMs: Long = 5_000L): String? {
        freshFix(timeoutMs)
        return getLocationLink()   // the live fix just stored, or the last known position at any age
    }

    companion object {
        /** Pause between background GPS samples. Bounds how far behind the point where GPS was
         *  lost the SOS fallback position can be, so do not stretch it to save battery. */
        private const val LOCATION_SAMPLE_MS = 30_000L

        /** How long a one-shot read waits for a second event after the first. The Karoo sends ~1/s. */
        private const val LIVE_WAIT_MS = 2_000L

        /** Reuse the cached fix without opening a new consumer if it's at most this old.
         *  Deliberately small (5 s, much less than [LOCATION_SAMPLE_MS]) so that
         *  [getFreshLocationLink] / [getFreshFix] almost always open a one-shot
         *  consumer — the message / geo-fence check contains a near-real-time fix,
         *  not a sample up to [LOCATION_SAMPLE_MS] stale. The cache is just a
         *  thundering-herd protection: rapid back-to-back emergencies firing
         *  within a few seconds, or a rider deliberately double-tapping a webhook
         *  field after a transient "no GPS" error — both fit inside 5 s. */
        private const val REUSE_CACHED_FRESH_MS = 5_000L

        /** Upper bound on the age of a CACHED fix returned by the [getFreshFix] fallback
         *  paths (timeout / non-finite / throw). The geo-fence must not be evaluated against
         *  an ancient position: a fix minutes old can place the rider hundreds of metres off,
         *  wrongly firing (or blocking) a geo-fenced webhook. Beyond this age the fallback
         *  returns null, which the caller treats as "no GPS fix yet" (blocks + tells the
         *  rider) — the correct end-state when location can't be verified. Tight enough to reject a real outage, loose enough to serve a
         *  transient binder hiccup with the most recent background sample. */
        private const val MAX_FALLBACK_FIX_AGE_MS = 150_000L
    }

    /** The cached fix, but only if recent enough to trust for the geo-fence (see
     *  [MAX_FALLBACK_FIX_AGE_MS]); otherwise null so the caller surfaces "no GPS". */
    private fun GpsFix?.freshEnoughForFallback(): GpsFix? =
        this?.takeIf { System.currentTimeMillis() - it.sampleTimeMs in 0..MAX_FALLBACK_FIX_AGE_MS }
}
