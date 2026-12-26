package com.enderthor.kSafe.extension.pacing

import com.enderthor.kSafe.extension.managers.CalibrationLogger
import com.enderthor.kSafe.extension.managers.CalibrationLogger.Event
import com.enderthor.kSafe.extension.managers.CarbStatus
import com.enderthor.kSafe.extension.util.CarbBurnEstimator
import com.enderthor.kSafe.data.RiderSex
import io.hammerhead.karooext.models.OnNavigationState
import io.hammerhead.karooext.models.OnNavigationState.NavigationState.Climb
import io.hammerhead.karooext.models.UserProfile
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class PacingView(val state: PacingState, val recoverW: Boolean, val wPct: Double?, val trusted: Boolean, val nextBlockKm: Double?, val hasPower: Boolean = true,
                      /** No power, state read from the heart-rate work estimate. */ val hrSource: Boolean = false)

data class PacingAlert(
    val source: AlertSource, val state: PacingState?, val key: String, val blockKm: Double?, val blockLenKm: Double?,
    val blockGradePct: Double?, val ceilingW: Int?, val wPct: Double?, val grams: Int?, val withLogs: Boolean,
    /** WALL only: average grade ([blockGradePct] carries its steepest 50 m). Both negative on a descent. */
    val avgGradePct: Double? = null,
)

/**
 * Composes the pure pacing units (spec §3.9) and logs PACE_* (§4). Runs entirely on the caller's thread
 * (Main in production): every on*() and tick() must come from that one thread. Phase 1a is shadow:
 * the arbiter decides would_alert but nothing fires and nothing is recorded as fired. Phase 1b
 * ([setLiveAlerts] true, only with pacingEnabled) hands each fired alert to [alertSink]; it is recorded
 * as fired only when the sink returns true (actually shown).
 */
class PacingManager(
    private val scope: CoroutineScope,
    private val storeDir: File,
    private val calibLogger: CalibrationLogger?,
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    /** Returns true when the alert was actually shown; false = dropped, not recorded as fired. */
    private val alertSink: ((PacingAlert) -> Boolean)? = null,
    private val kneeKjKgOverride: Double? = null,
    /** Model file load and every save run here; all manager state stays on the caller's thread. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Extra emergency-active signal read at each arbitration (the SOS retry that outlives ALERTING). */
    private val emergencyProbe: () -> Boolean = { false },
) {
    /** Every candidate key sent to the arbiter, in order. Tests only. */
    internal val evaluatedCandidateKeys = ArrayList<String>()

    private val _view = MutableStateFlow<PacingView?>(null)
    val view: StateFlow<PacingView?> = _view.asStateFlow()

    private var loop: Job? = null
    private var started = false
    internal var gradePace = GradePaceModel()  // internal: tests swap the learned pace
    private val store = GradePaceStore(storeDir)
    /** Learning is skipped until the file model is applied (simpler than merging a pre-load model into it),
     *  and nothing is saved before it, so an unloaded model never overwrites the learned file. */
    private var gradePaceLoaded = false
    private var loadJob: Job? = null; private var saveJob: Job? = null
    private var lastSaveMovingS = 0.0
    private var kind = BikeKind.ROAD

    // Route
    private var route: OnNavigationState.NavigationState.NavigatingRoute? = null       // loaded; null when not navigating
    private var projRoute: OnNavigationState.NavigationState.NavigatingRoute? = null   // owner of proj_finish_*; survives a nav flap
    private var path: PolylinePath? = null
    /** The GPS fix is only ever projected onto [path]: without one, a position subscription is waste. */
    val needsLocation: Boolean get() = path != null
    private var profile: ElevationProfile? = null
    private var climbs: List<ClimbSeg> = emptyList()
    /** Karoo climbs of the current route geometry, passed ones kept (see [mergeKarooClimbs]). */
    private var karooClimbs: List<Climb> = emptyList()
    private var projector: RouteProjector? = null
    private var rejoinActive = false
    internal var blocks: List<ClimbBlock> = emptyList(); private set
    internal var walls: List<Wall> = emptyList(); private set
    private val wallsWarned = HashSet<String>()
    /** Route identity in wall keys: a wall at the same distance on another route is another wall. */
    private var wallRouteId = ""
    private var lastWallShownMs: Long? = null
    private var blocksAtMs: Long? = null   // null = recompute on the next tick (never a MIN_VALUE sentinel: now - MIN overflows)

    // Sensors
    private var fix: LatLng? = null; private var fixAccM: Double? = null; private var fixAtMs = 0L
    internal var odometerM = 0.0; private set
    private var movingS = 0.0; private var lastSpeedAtMs: Long? = null; private var moving = false; private var lastSpeedKmh = 0.0
    private var lastHr: Int? = null; private var lastHrAtMs: Long? = null; private var lastPowerAtMs: Long? = null
    private var ftp = 0; private var weightKg = 0.0; private var wOverrideJ: Double? = null
    private var userProfile: UserProfile? = null; private var riderAge = 0; private var riderSex = RiderSex.NOT_SET
    internal var hrSignals = HrSignals(); private set
    private var lastSrc = "none"
    internal var liveAlerts = false; private set
    internal var wPrime: WPrimeBalance? = null; private set       // internal: tests read ride state
    internal var fatigue: FatigueSignals? = null; private set
    private var carbStatus: CarbStatus? = null; private var lastCarbAlertMs: Long? = null
    /** Last fuel hint the arbiter let through (live or shadow): a carb reminder inside 15 min after it is logged as an overlap. */
    private var lastFuelHintMs: Long? = null
    /** Whether the last [arbitrate] call reached the rider (live sink accepted it). */
    private var lastDispatched = false
    private var fuelLoggedReason: String? = null
    internal var lastMedicalMs: Long? = null; private set   // internal: tests
    private var emergencyActive = false
    private var sosRetrying = false   // the probe at the previous tick

    // Per-ride evaluation state
    internal var arbiter = AlertArbiter(); private set   // internal: tests read the recorded gaps
    private var prevState = PacingState.KEEP; private var prevRecoverW = false
    private var conserveSinceMs: Long? = null; private var condCandidateDone = false
    private var conserveByProjection = false   // how the current CONSERVE was entered (power ceiling gate)
    private var pacingCandBlock: Int? = null; private var keepCandBlock: Int? = null; private var intensityCandBlock: Int? = null
    private var wCandBlock: Int? = null; private var fuelLoggedBlock: Int? = null; private var fuelFiredBlock: Int? = null
    private var tickN = 0; private var lastTickOdoM = 0.0; private var lastTickMovingS = 0.0
    private var firstProjFinish: Double? = null; private var lastProjFinish: Double? = null
    // PACE_CLIMB: prediction tracking for the next block, stats for the block being ridden
    private var predBlock: Int? = null; private var predFirstAtMs = 0L; private var predFirstS = 0.0
    private var predLastAtMs = 0L; private var predLastS = 0.0
    private var inBlock: ClimbBlock? = null; private var blockWMin: Double? = null
    private var blockKj0 = 0.0; private var blockMov0 = 0.0; private var blockAtMs = 0L
    // In-climb ease-off cue (shadow only): block already evaluated, and the work at that moment
    private var easeBlock: Int? = null; private var easeKj0: Double? = null; private var easeMov0 = 0.0
    // Work needed on the route so far, one per work source
    private var powerWork = RouteWork(); private var hrWork = RouteWork()
    private var lastTickPosM: Double? = null
    private var lastTickKj = 0.0; private var lastTickPowerS = 0.0; private var lastTickHrKj = 0.0; private var lastTickHrS = 0.0

    /** A ride session exists that has not ended: [start] with resume keeps it, [stop] at the ride end closes it. */
    private var sessionLive = false

    /**
     * [resume] = same ride (mid-ride master / logging OFF→ON): keeps odometer, moving time, fatigue, W′, arbiter,
     * candidate latches and the finish record, and only restarts the loop. Falls back to a fresh start when no
     * live session exists (none this process, or the last one ended). [restart] only labels a fresh start that
     * follows a process restart mid-ride (the in-memory ride is gone either way).
     */
    fun start(resume: Boolean = false, restart: Boolean = false) {
        if (started) return            // a second start must not reload and discard this ride's learning
        started = true
        val keep = resume && sessionLive
        if (!keep) { resetRide(); sessionLive = true }
        if (!gradePaceLoaded && loadJob?.isActive != true) loadGradePace()
        // Restarts the speed integration so the stopped window is not counted as one stale sample.
        lastSpeedAtMs = null; moving = false
        _view.value = null
        calibLogger?.log(Event.PACE_START) {
            "reason=${if (keep) "resume" else if (restart) "restart" else "fresh"},moving_s=${f(movingS, 0)},odo_m=${f(odometerM, 0)}"
        }
        // A pacing bug must never escape into the service scope (crash / medical / SOS share it).
        // Every 5 s: the cheap wall check (a 30 s lead cannot wait for the 30 s tick); every 6th pass the full tick.
        loop = scope.launch {
            var n = 0
            while (isActive) {
                delay(WALL_CHECK_MS)
                runCatching { if (++n % 6 == 0) tick() else wallCheck() }.onFailure { Timber.e(it, "PACE tick failed") }
            }
        }
    }

    private fun resetRide() {
        arbiter = AlertArbiter()
        prevState = PacingState.KEEP; prevRecoverW = false
        conserveSinceMs = null; condCandidateDone = false; conserveByProjection = false
        pacingCandBlock = null; keepCandBlock = null; intensityCandBlock = null; wCandBlock = null; fuelLoggedBlock = null; fuelLoggedReason = null; fuelFiredBlock = null
        odometerM = 0.0; movingS = 0.0; lastSpeedAtMs = null; moving = false; lastPowerAtMs = null
        tickN = 0; lastTickOdoM = 0.0; lastTickMovingS = 0.0; firstProjFinish = null; lastProjFinish = null
        predBlock = null; inBlock = null; blockWMin = null; wallsWarned.clear(); lastWallShownMs = null
        easeBlock = null; easeKj0 = null
        powerWork = RouteWork(); hrWork = RouteWork(); lastTickPosM = null
        lastTickKj = 0.0; lastTickPowerS = 0.0; lastTickHrKj = 0.0; lastTickHrS = 0.0
        lastCarbAlertMs = null; lastFuelHintMs = null; lastMedicalMs = null
        hrSignals = HrSignals(); lastSrc = "none"
        path?.let { projector = RouteProjector(it) }
        if (wPrime != null) rebuildProfileUnits()
        gradePace = GradePaceModel(); gradePaceLoaded = false; lastSaveMovingS = 0.0
    }

    /** Reads the file on [ioDispatcher] after any pending save (the last ride's), applies it on the caller's thread. */
    private fun loadGradePace() {
        val pendingSave = saveJob
        loadJob = scope.launch {
            pendingSave?.join()
            val m = try { withContext(ioDispatcher) { store.load() } }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { Timber.e(e, "PACE load failed"); return@launch }   // stays unloaded: no saves
            gradePace = m ?: GradePaceModel(); gradePaceLoaded = true
            runCatching { if (profile != null) recomputeBlocks() }.onFailure { Timber.e(it, "PACE blocks failed") }
        }
    }

    /** Snapshot here, write on [ioDispatcher]. Saves are chained in order and NonCancellable, so the stop-time
     *  save survives the service scope being cancelled right after it in onDestroy. */
    private fun saveGradePace() {
        if (!gradePaceLoaded) return
        lastSaveMovingS = movingS
        val dto = gradePace.toDto(); val prev = saveJob
        saveJob = scope.launch(NonCancellable) { prev?.join(); withContext(ioDispatcher) { store.save(dto) } }
    }

    /**
     * [endOfRide] = the real ride end (Idle): writes the one PACE_END of the ride (also after an earlier mid-ride
     * stop) and closes the session. Otherwise a started manager logs PACE_STOP [reason] and keeps the ride state
     * for a [start] with resume.
     */
    fun stop(endOfRide: Boolean = false, reason: String = "stop") {
        val wasStarted = started
        started = false
        loop?.cancel(); loop = null
        _view.value = null   // the Reserve field must not keep showing a stopped advisor's last state
        // Runs inside the service teardown paths — must never throw into them.
        runCatching {
            if (endOfRide && sessionLive) { logEnd(); sessionLive = false }
            else if (wasStarted) calibLogger?.log(Event.PACE_STOP) { "reason=$reason,moving_s=${f(movingS, 0)},odo_m=${f(odometerM, 0)}" }
            // Never save an unloaded (empty) model over the learned file.
            if (wasStarted) saveGradePace()
        }.onFailure { Timber.e(it, "PACE stop failed") }
    }

    private fun logEnd() {
        val fs = fatigue
        calibLogger?.log(Event.PACE_END) {
            "proj_finish_first=${f(firstProjFinish)},proj_finish_last=${f(lastProjFinish)},actual_kjkg=${f(fs?.kjPerKg?.takeIf { weightKg > 0 })}," +
                "kjkg_at_drift5=${f(fs?.kjPerKgAtFirstDrift5)},moving_s=${f(movingS, 0)},odo_m=${f(odometerM, 0)}," +
                "power_cov=${f(powerCoverage(), 2)},src=$lastSrc,hr_cov=${f(hrCoverage(), 2)}"
        }
    }

    fun onNavigation(state: OnNavigationState.NavigationState) {
        runCatching { applyNavigation(state) }.onFailure { Timber.e(it, "PACE navigation failed") }
    }

    private fun applyNavigation(state: OnNavigationState.NavigationState) {
        if (state !is OnNavigationState.NavigationState.NavigatingRoute) {
            route = null; path = null; profile = null; climbs = emptyList(); projector = null; blocks = emptyList()
            karooClimbs = emptyList(); walls = emptyList()
            rejoinActive = false
            return
        }
        rejoinActive = state.rejoinPolyline != null || state.rejoinDistance != null
        if (sameRoute(route, state)) return
        val p: PolylinePath
        if (sameGeometry(route, state)) {
            // Only the climb list changed: keep path, projector (its windowed anchor) and profile.
            p = path ?: return
            karooClimbs = mergeKarooClimbs(karooClimbs, state.climbs)
        } else {
            if (!sameGeometry(projRoute, state)) { projRoute = state; firstProjFinish = null; lastProjFinish = null }
            val pts = Polyline.decode(state.routePolyline).let { if (state.reversed) it.reversed() else it }
            if (pts.size < 2) { route = state; path = null; projector = null; profile = null; climbs = emptyList(); blocks = emptyList(); karooClimbs = emptyList(); walls = emptyList(); return }
            p = PolylinePath(pts)
            path = p; projector = RouteProjector(p); lastTickPosM = null
            profile = ElevationProfile.fromKaroo(state.routeElevationPolyline)?.let { if (state.reversed) it.reversed() else it }
            karooClimbs = state.climbs
            walls = profile?.let { RouteWalls.detect(it) } ?: emptyList()
            wallRouteId = "${state.routePolyline.hashCode()}${if (state.reversed) "r" else ""}"
            calibLogger?.log(Event.PACE_WALL) {
                "phase=route,n=${walls.size},walls=" + walls.take(24).joinToString(";") { w ->
                    "${w.key}:${f(w.lengthM, 0)}:${f(w.avgGradePct)}:${f(w.maxGradePct)}" }
            }
            // The raw Karoo profile (polyline precision 1: lat = distance m, lng = elevation m, NOT reversed), once per
            // route geometry, to compare wall detection against the ridden FIT offline. Polyline chars hold no , or ".
            calibLogger?.log(Event.PACE_WALL) {
                "phase=profile,pts=${profile?.breakpoints?.size ?: 0},reversed=${state.reversed},enc=${state.routeElevationPolyline ?: ""}"
            }
        }
        val res = RouteClimbs.resolve(karooClimbs, profile, state.reversed)
        climbs = res.climbs
        route = state  // last: a failure above must not leave the old route's data under the new key
        val sigN = recomputeBlocks()
        val ownN = profile?.let { RouteClimbs.detectOwn(it).size } ?: 0
        calibLogger?.log(Event.PACE_ROUTE) {
            "len_m=${f(p.totalM, 0)},reversed=${state.reversed},profile_pts=${profile != null},src=${res.source}," +
                "karoo_n=${res.karooCount},karoo_live=${state.climbs.size},karoo_ok=${res.karooConfirmed},own_n=$ownN,sig_n=$sigN,blocks_n=${blocks.size}"
        }
    }

    /**
     * The Karoo list holds only climbs AHEAD: a climb drops out as the rider reaches it (field 2026-11-15), and a
     * re-emit can be momentarily empty. Keep a dropped climb the rider has reached; a climb dropped while still
     * ahead is a Karoo revision and goes; an empty list means "not computed", not "no climbs".
     */
    private fun mergeKarooClimbs(prev: List<Climb>, live: List<Climb>): List<Climb> {
        if (live.isEmpty()) return prev
        // The projector moves only every 5–30 s: add what the odometer has ridden since its last good position.
        val reachedM = projector?.let { pr -> pr.lastGoodM?.let { it + (odometerM - pr.lastGoodOdoM).coerceAtLeast(0.0) } }
        val kept = prev.filter { c ->
            // A live climb over the same stretch replaces it (a shifted re-emit is not a second climb). Position
            // unknown: keep it; a revision the Karoo really meant overlaps its replacement and goes above.
            live.none { overlaps(it, c) } && (reachedM == null || c.startDistance <= reachedM + CLIMB_REACHED_SLACK_M)
        }
        return (kept + live).sortedBy { it.startDistance }
    }

    private fun overlaps(a: Climb, b: Climb) =
        a.startDistance < b.startDistance + b.length && b.startDistance < a.startDistance + a.length

    /** Field compare, no polyline concatenation; String == short-circuits on identity and length. */
    private fun sameGeometry(a: OnNavigationState.NavigationState.NavigatingRoute?, b: OnNavigationState.NavigationState.NavigatingRoute) =
        a != null && a.reversed == b.reversed && a.routePolyline == b.routePolyline &&
            a.routeElevationPolyline == b.routeElevationPolyline

    private fun sameRoute(a: OnNavigationState.NavigationState.NavigatingRoute?, b: OnNavigationState.NavigationState.NavigatingRoute) =
        sameGeometry(a, b) && a?.climbs == b.climbs

    fun onLocation(lat: Double, lng: Double, accuracyM: Double?) { fix = LatLng(lat, lng); fixAccM = accuracyM; fixAtMs = clock() }

    fun onSpeed(kmh: Double) {
        val now = clock()
        lastSpeedAtMs?.let { val dt = (now - it).coerceIn(0, 5_000) / 1000.0
            if (kmh.isFinite() && kmh > 0) odometerM += kmh / 3.6 * dt
            if (moving) movingS += dt }
        lastSpeedAtMs = now
        moving = kmh >= 3.0
        lastSpeedKmh = if (kmh.isFinite()) kmh else 0.0
    }

    fun onPower(w: Int) {
        val now = clock()
        wPrime?.onPower(w, now)
        // A strap that stopped sending is unknown HR, not the last bpm held forever.
        val hr = lastHr.takeIf { lastHrAtMs?.let { now - it <= HR_STALE_MS } == true }
        fatigue?.onSample(w, hr, now, movingAt(now))
        lastPowerAtMs = now
    }

    /** A speed sensor that stopped sending is not moving: moving time and fatigue work stop together. */
    private fun movingAt(now: Long) = moving && lastSpeedAtMs?.let { now - it <= SPEED_STALE_MS } == true

    fun onHr(bpm: Int) {
        val now = clock()
        lastHr = bpm.takeIf { it > 0 }; lastHrAtMs = now
        lastHr?.let { hrSignals.onSample(it, hrKcalPerHour(it), now, movingAt(now), movingS) }
    }

    /** Keytel inputs present: profile weight, age and sex. Without them there is no HR work estimate. */
    private fun keytelReady() = userProfile?.weight?.let { it.isFinite() && it > 0f } == true && riderAge > 0 && riderSex != RiderSex.NOT_SET

    /** Keytel kcal/h through [CarbBurnEstimator] (power withheld so it never takes the power tier); null without
     *  its inputs. A Keytel result ≤ 0 (very low HR) falls to another tier there: counted as 0 here, not unknown. */
    private fun hrKcalPerHour(bpm: Int): Double? {
        if (!keytelReady()) return null
        val e = CarbBurnEstimator.estimate(bpm, null, userProfile, riderAge, riderSex)
        return if (e.confidence == CarbBurnEstimator.Confidence.KEYTEL) e.kcalPerHour else 0.0
    }

    /** A mid-ride profile edit must not wipe the ride: weight rescales kJ/kg, FTP resets only the drift
     *  band/baseline and W′ (its CP changed); work and moving time are kept. */
    fun onUserProfile(ftp: Int, weightKg: Double) {
        val fs = fatigue
        if (fs == null || wPrime == null) { this.ftp = ftp; this.weightKg = weightKg; rebuildProfileUnits(); return }
        if (weightKg != this.weightKg) { this.weightKg = weightKg; fs.weightKg = weightKg; logReset("weight", wReset = false) }
        if (ftp != this.ftp) {
            this.ftp = ftp; fs.onFtpChanged(ftp)
            wPrime = WPrimeBalance(ftp, wOverrideJ ?: WPrimeBalance.defaultWPrimeJ(kind))
            logReset("ftp", wReset = true)
        }
    }

    /** The full profile: also feeds the HR work estimate (Keytel needs its weight). */
    fun onUserProfile(p: UserProfile) { userProfile = p; onUserProfile(p.ftp, p.weight.toDouble()) }

    /** Age / sex from KSafe settings: with the profile weight, the Keytel tier of [CarbBurnEstimator]. */
    fun setRider(age: Int, sex: RiderSex) { riderAge = age; riderSex = sex }

    fun onRoutingPreference(pref: String) {
        val k = BikeKind.of(pref)
        if (k == kind) return
        kind = k; blocksAtMs = null
        val wp = wPrime ?: return
        // Only an untouched balance takes the new kind's default; a riding one keeps its state and stale flag.
        val wReset = wOverrideJ == null && !wp.hasSamples
        if (wReset) wPrime = WPrimeBalance(ftp, WPrimeBalance.defaultWPrimeJ(kind))
        logReset("kind", wReset)
    }

    private fun logReset(reason: String, wReset: Boolean) = calibLogger?.log(Event.PACE_RESET) {
        // Never the weight, nor kj: divided by the logged kjkg it gives the weight away.
        "reason=$reason,ftp=$ftp,kind=$kind,w_reset=$wReset,moving_s=${f(fatigue?.movingSeconds, 0)}"
    }

    fun onCarbStatus(s: CarbStatus?) { carbStatus = s }

    fun onExternalAlert(source: AlertSource) {
        val now = clock()
        arbiter.recordExternal(source, now)
        when (source) {
            AlertSource.MEDICAL, AlertSource.WELLNESS -> lastMedicalMs = now
            AlertSource.FUEL_DEFICIT, AlertSource.FUEL_TIME -> {
                lastCarbAlertMs = now
                // Residual double "eat" (the tracker's lookahead missed): visible in the log, not silent.
                lastFuelHintMs?.takeIf { now - it < FUEL_OVERLAP_MS }?.let { at ->
                    calibLogger?.log(Event.PACE_FUEL) {
                        "block=na,overlap=carb_after_hint,source=${source.name},since_hint_s=${(now - at) / 1000},live=$liveAlerts"
                    }
                }
            }
            else -> Unit
        }
    }

    fun setEmergencyActive(active: Boolean) { emergencyActive = active }

    /** A new W′ override applies from the next fresh start (or W′ rebuild): never a silent mid-ride reset. */
    fun setLiveAlerts(enabled: Boolean, wPrimeOverrideJ: Double?) {
        liveAlerts = enabled
        wOverrideJ = wPrimeOverrideJ
    }

    private fun rebuildProfileUnits() {
        wPrime = WPrimeBalance(ftp, wOverrideJ ?: WPrimeBalance.defaultWPrimeJ(kind))
        fatigue = FatigueSignals(ftp, weightKg)
    }

    /** Returns the significant-climb count. Block gaps use the learned grade pace. */
    internal fun recomputeBlocks(): Int {
        val prof = profile; val total = path?.totalM
        blocksAtMs = clock()
        if (prof == null || total == null) { blocks = emptyList(); return 0 }
        val sig = climbs.filter { RouteClimbs.isSignificant(it, kind) && it.startM.isFinite() && it.endM.isFinite() }
        blocks = RouteClimbs.blocks(sig, { from, to -> gradePace.secondsBetween(kind, prof, from, to) })
            .filter { it.startM < total }
            .map { it.copy(startM = it.startM.coerceIn(0.0, total), endM = it.endM.coerceIn(0.0, total)) }
        return sig.size
    }

    private fun secondsBetween(from: Double, to: Double): Double {
        val prof = profile
        return if (prof != null) gradePace.secondsBetween(kind, prof, from, to)
        else (to - from).coerceAtLeast(0.0) / (gradePace.speedKmh(kind, 0.0) / 3.6)
    }

    internal var tickHook: (() -> Unit)? = null  // test seam: force a tick failure

    private fun wallKey(w: Wall) = "WALL#$wallRouteId#${w.key}"

    /** The 5 s pass between ticks: position only, then the steep-wall lookahead. */
    internal fun wallCheck() {
        if (walls.isEmpty()) return
        val p = path ?: return; val proj = projector ?: return; val fx = fix ?: return
        val now = clock()
        val pos = proj.update(fx, fixAccM, now - fixAtMs, odometerM, rejoinActive).distanceM?.takeIf { it.isFinite() } ?: return
        evaluateWall(pos.coerceIn(0.0, p.totalM), now)
    }

    /** Warns once per wall when it is ≤ [WALL_LEAD_S] ahead at the current speed (or ≤ [WALL_LEAD_MIN_M] when slow),
     *  never once the rider is on it. Shadow (not live) logs would_alert only, like every pacing candidate. */
    private fun evaluateWall(pos: Double, now: Long) {
        val w = walls.firstOrNull { wallKey(it) !in wallsWarned && it.startM - pos >= WALL_TOO_LATE_M } ?: return
        val distM = w.startM - pos
        val secs = if (lastSpeedKmh > 1.0) distM / (lastSpeedKmh / 3.6) else Double.POSITIVE_INFINITY
        if (!movingAt(now) || distM > WALL_LEAD_MAX_M || (secs > WALL_LEAD_S && distM > WALL_LEAD_MIN_M)) return
        // Ramp and descent back to back: the second waits for the first to leave the screen, while there is still time.
        if (secs > WALL_HOLD_MIN_S && lastWallShownMs?.let { now - it < WALL_SHOWN_MS } == true) return
        val key = wallKey(w)
        wallsWarned += key
        val c = AlertCandidate(AlertSource.WALL, key, abs(w.maxGradePct) / 100.0)
        evaluatedCandidateKeys += c.key
        val v = arbiter.evaluate(c, now, emergencyActive || emergencyProbe())
        val shown = liveAlerts && v.fire && alertSink?.invoke(PacingAlert(AlertSource.WALL, null, c.key, distM / 1000.0,
            w.lengthM / 1000.0, w.maxGradePct, null, null, null, false, avgGradePct = w.avgGradePct)) == true
        if (shown) { arbiter.recordFired(c.source, c.key, c.severity, now); lastWallShownMs = now }
        calibLogger?.log(Event.PACE_WALL) {
            "phase=warn,wall=${w.key},dist_m=${f(distM, 0)},speed=${f(lastSpeedKmh)},len_m=${f(w.lengthM, 0)},avg=${f(w.avgGradePct)}," +
                "max=${f(w.maxGradePct)},would_alert=${v.fire},suppressed_by=${v.suppressedBy ?: "none"},shown=$shown,live=$liveAlerts"
        }
    }

    internal fun tick() {
        tickHook?.invoke()
        val now = clock()
        // The SOS retry ended since the last tick: the 3-min quiet gap follows its end, as after any emergency.
        val retrying = emergencyProbe()
        if (sosRetrying && !retrying) arbiter.recordExternal(AlertSource.EMERGENCY, now)
        sosRetrying = retrying
        val movingNow = movingAt(now)
        tickN++
        val p = path; val proj = projector; val fx = fix
        val rp = if (p != null && proj != null && fx != null) proj.update(fx, fixAccM, now - fixAtMs, odometerM, rejoinActive)
                 else RoutePos(null, PosReason.NO_ROUTE)
        val pos = rp.distanceM?.takeIf { it.isFinite() }?.coerceIn(0.0, p?.totalM ?: 0.0)
        val trusted = pos != null && p != null
        if (trusted) evaluateWall(pos!!, now)

        // Learn grade pace from the stretch ridden since the previous tick.
        val dOdo = odometerM - lastTickOdoM; val dMov = movingS - lastTickMovingS
        lastTickOdoM = odometerM; lastTickMovingS = movingS
        val prof = profile
        learnRouteWork(prof, pos, dOdo, dMov)
        if (started && gradePaceLoaded && trusted && prof != null && movingNow && dOdo > 0 && dMov > 0) gradePace.learn(kind, prof.gradeAt(pos!!), dOdo, dMov)
        if (started && movingS - lastSaveMovingS >= SAVE_EVERY_MOVING_S) saveGradePace()
        if (prof != null && blocksAtMs.let { it == null || now - it >= BLOCKS_REFRESH_MS }) recomputeBlocks()

        val fs = fatigue; val wp = wPrime; val hs = hrSignals
        val wTrusted = wp?.trusted == true
        val hasPower = lastPowerAtMs?.let { now - it <= POWER_STALE_MS } == true
        // Power wins. Without it, the HR work estimate only with fresh HR over ≥ 90 % of the moving time, and never on
        // a ride that has had power: the two scales differ (1.8× on real rides), so a dropout would jump to CONSERVE.
        val hrFresh = lastHr != null && lastHrAtMs?.let { now - it <= HR_STALE_MS } == true
        val hrCov = hrCoverage()
        val powerRide = (fs?.movingSeconds ?: 0.0) >= POWER_RIDE_S
        val hrSrc = !hasPower && !powerRide && hrFresh && hrCov != null && hrCov >= PacingAdvisor.MIN_HR_COVERAGE
        val src = if (hasPower) "power" else if (hrSrc) "hr" else "none"
        lastSrc = src
        val kj = if (hrSrc) (if (weightKg > 0) hs.kj / weightKg else 0.0) else fs?.kjPerKg ?: 0.0
        val meanW = if (hrSrc) hs.meanW else fs?.meanMovingPowerW ?: 0.0
        // A balance that never saw power, or one frozen by a dropout, is not a reading: no W′ %.
        val wPct = if (wTrusted && wp!!.hasSamples && hasPower) wp.pct else null
        val drift = fs?.driftPct(now)
        val stableSince = fs?.driftStableSinceMs
        val driftStableMs = if (drift != null && drift < 5.0 && stableSince != null) now - stableSince else null
        // A few seconds of power is not a ride average: no projection until MIN_PROJ_MOVING_S of it.
        val sampled = (if (hrSrc) hs.seconds else fs?.movingSeconds ?: 0.0) >= MIN_PROJ_MOVING_S

        var ahead: List<ClimbBlock> = emptyList(); var next: ClimbBlock? = null
        var remainingS: Double? = null; var toNextS: Double? = null; var toNextM: Double? = null
        var projFinish: Double? = null; var projTop: Double? = null; var projWAtBlock: Double? = null
        if (trusted) {
            ahead = blocks.filter { it.endM > pos!! }
            next = ahead.firstOrNull { it.startM > pos!! }
            remainingS = secondsBetween(pos!!, p!!.totalM)
            next?.let { toNextM = it.startM - pos; toNextS = secondsBetween(pos, it.startM) }
            if (weightKg > 0 && sampled) {
                val work = if (hrSrc) hrWork else powerWork
                // No profile = no terrain to scale by: mean power over the remaining time.
                fun projTo(endM: Double): Double = kj + (if (prof != null) work.kjFor(prof.gainBetween(pos, endM), prof.pedalledBetween(pos, endM), weightKg)
                    else meanW * secondsBetween(pos, endM) / 1000.0) / weightKg
                projFinish = projTo(p.totalM)
                projTop = next?.let { projTo(it.endM) }
            }
            if (wTrusted && sampled && !hrSrc) projWAtBlock = toNextS?.let { wp!!.projectPct(it, meanW) }
            if (firstProjFinish == null) firstProjFinish = projFinish
            if (projFinish != null) lastProjFinish = projFinish
        }

        val knee = kneeKjKgOverride ?: DEFAULT_KNEE_KJKG
        val input = PacingInput(
            nowMs = now, moving = movingNow, hasPower = hasPower, positionTrusted = trusted, climbsKnown = prof != null,
            remainingMovingS = remainingS, elapsedMovingS = movingS, blocksAhead = ahead.size,
            secondsToNextBlock = toNextS, metresToNextBlock = toNextM, nextBlockId = next?.key,
            kjPerKg = kj, projectedKjKgFinish = projFinish, projectedKjKgNextTop = projTop, kneeKjKg = knee,
            driftPct = drift, driftStableMs = driftStableMs, wTrusted = wTrusted, wPct = wPct,
            projectedWAtNextBlockPct = projWAtBlock, msSinceWellnessOrMedical = lastMedicalMs?.let { now - it },
            powerCoverage = powerCoverage(), hrWork = hrSrc,
        )
        val d = PacingAdvisor.decide(input, prevState, prevRecoverW)
        val changed = d.state != prevState || d.recoverW != prevRecoverW
        val hr5 = hs.meanHrLastWindow(movingS)
        // Karoo HR zones: Z4 is the fourth; fewer zones or no lower bound = unknown, no cue.
        val z4 = userProfile?.heartRateZones?.getOrNull(3)?.min?.takeIf { it > 0 }
        val adv = { advFields(input, d, hrCov, hr5, z4) }

        // Candidates
        val cands = ArrayList<Pair<AlertCandidate, PacingAlert>>()
        fun alert(src: AlertSource, st: PacingState?, key: String, b: ClimbBlock?, ceiling: Int? = null, grams: Int? = null, withLogs: Boolean = false) =
            // Every block candidate is for `next`, so its distance ahead is toNextM (the rider reads "in X km").
            PacingAlert(src, st, key, b?.let { toNextM?.div(1000.0) }, b?.lengthM?.div(1000.0), b?.gradePct, ceiling, wPct, grams, withLogs)
        val worst = listOfNotNull(projFinish, projTop).maxOrNull()
        val conserveSev = maxOf((worst ?: 0.0) / knee, (drift ?: 0.0) / 10.0).takeIf { it > 0 } ?: 1.0
        if (d.state == PacingState.CONSERVE && prevState != PacingState.CONSERVE) conserveByProjection = d.reason == "proj_over_knee"
        val rawCeilingW = if (remainingS != null && remainingS > 0 && weightKg > 0)
            ((knee - kj) * weightKg * 1000.0 / remainingS).takeIf { it > 0 }?.toInt() else null
        // A watts ceiling only from measured power: HR work has none.
        val ceilingW = if (hrSrc) null else plausibleCeiling(rawCeilingW, conserveByProjection, meanW, ftp)

        // The 90 s sustain clock runs only while the rider is moving, on-route and metered (power, or the HR
        // work estimate): a stop, a lost position or no work source restarts it, so #cond never reaches a
        // stopped / off-route / unmetered rider.
        if (d.state != PacingState.CONSERVE) { conserveSinceMs = null; condCandidateDone = false }
        else if (input.moving && input.positionTrusted && (input.hasPower || input.hrWork)) conserveSinceMs = conserveSinceMs ?: now
        else conserveSinceMs = null
        // One pacing candidate per block: the first window tick in CONSERVE/HIGH_MARGIN, whether or not the state just changed.
        if (d.alertWindowPacing && next != null) {
            if ((d.state == PacingState.CONSERVE || d.state == PacingState.HIGH_MARGIN) && pacingCandBlock != next.key) {
                pacingCandBlock = next.key
                val sev = if (d.state == PacingState.CONSERVE) conserveSev else 0.5
                val key = "${d.state}#${next.key}"
                cands += AlertCandidate(AlertSource.PACING, key, sev) to alert(AlertSource.PACING, d.state, key, next,
                    if (d.state == PacingState.CONSERVE) ceilingW else ftp.takeIf { it > 0 })   // HIGH_MARGIN: margin up to FTP
                if (d.state == PacingState.CONSERVE) condCandidateDone = true
            } else if (prevState == PacingState.CONSERVE && d.state == PacingState.KEEP && keepCandBlock != next.key) {
                keepCandBlock = next.key
                val key = "KEEP#${next.key}"
                cands += AlertCandidate(AlertSource.PACING, key, 0.0) to alert(AlertSource.PACING, d.state, key, next)
            }
        }
        // Intensity cue, once per block; never for a block that already has a pacing (CONSERVE / HIGH_MARGIN) candidate.
        if (next != null && intensityCandBlock != next.key && pacingCandBlock != next.key &&
            PacingAdvisor.intensityCue(movingNow, trusted, toNextS, toNextM, remainingS, movingS, hrFresh, hr5, z4)) {
            intensityCandBlock = next.key
            val key = "${PacingAdvisor.INTENSITY_KEY_PREFIX}${next.key}"
            cands += AlertCandidate(AlertSource.PACING, key, INTENSITY_SEV) to alert(AlertSource.PACING, null, key, next)
        }
        val since = conserveSinceMs
        if (d.state == PacingState.CONSERVE && !d.alertWindowPacing && !condCandidateDone && since != null && now - since >= COND_SUSTAIN_MS) {
            condCandidateDone = true
            cands += AlertCandidate(AlertSource.PACING, "CONSERVE#cond", conserveSev) to alert(AlertSource.PACING, d.state, "CONSERVE#cond", null, ceilingW)
        }
        if (d.alertWindowW && next != null && wCandBlock != next.key) {
            wCandBlock = next.key
            val key = "W#${next.key}"
            cands += AlertCandidate(AlertSource.W_PRIME, key, 1.0 - (projWAtBlock ?: 0.0)) to alert(AlertSource.W_PRIME, null, key, next, ftp.takeIf { it > 0 })
        }
        val cs = carbStatus
        var fuel: Pair<FuelHintResult, ClimbBlock>? = null
        if (d.alertWindowFuel && cs != null && next != null && fuelFiredBlock != next.key) {
            val r = FuelHint.decide(cs.carbsEnabled && cs.masterEnabled, cs.cumLoggedG, cs.cumBurnedG, cs.deficitG,
                cs.deficitThresholdG, movingS / 60.0, true, lastCarbAlertMs?.let { now - it }, cs.reminderDueSoon)
            fuel = r to next
            if (r.fire) {
                fuelFiredBlock = next.key
                val key = "FUEL#${next.key}"
                cands += AlertCandidate(AlertSource.FUEL_HINT, key, 0.5) to alert(AlertSource.FUEL_HINT, null, key, next, grams = r.grams, withLogs = r.withLogs)
            }
        }
        // One list per tick, most important first (W′ → pacing → fuel hint): once one fires, the rest are gapped.
        var fuelVerdict: ArbiterVerdict? = null
        for ((c, a) in cands.sortedBy { it.first.source.priority }) {
            val v = arbitrate(c, a, now, adv)
            // A hint the rider saw (live) or would have seen (shadow); a live sink refusal is not one.
            if (c.source == AlertSource.FUEL_HINT) { fuelVerdict = v; if (v.fire && (!liveAlerts || lastDispatched)) lastFuelHintMs = now }
        }
        fuel?.let { (r, b) ->
            // Every fire, and each reason change within a block (e.g. carb_reminder_due → deficit).
            if (r.fire || fuelLoggedBlock != b.key || fuelLoggedReason != r.reason) {
                fuelLoggedBlock = b.key; fuelLoggedReason = r.reason
                calibLogger?.log(Event.PACE_FUEL) {
                    "block=${b.key},fire=${r.fire},reason=${r.reason},grams=${r.grams},with_logs=${r.withLogs}," +
                        "would_alert=${fuelVerdict?.fire ?: false},suppressed_by=${fuelVerdict?.suppressedBy ?: "na"},live=$liveAlerts"
                }
            }
        }
        if (changed && cands.isEmpty()) calibLogger?.log(Event.PACE_ADV) { "${adv()},key=na,would_alert=na,suppressed_by=na,live=$liveAlerts" }

        if (tickN % 2 == 0) calibLogger?.log(Event.PACE_POS) {
            "pos_m=${f(pos, 0)},trusted=$trusted,reason=${rp.reason},odo_m=${f(odometerM, 0)}," +
                "pwr_age_s=${f(lastPowerAtMs?.let { (now - it) / 1000.0 }, 0)}"
        }
        if (trusted) trackClimbs(pos!!, next, toNextS, now, wPct, drift, movingNow)

        prevState = d.state; prevRecoverW = d.recoverW
        _view.value = PacingView(d.state, d.recoverW, wPct, trusted, toNextM?.div(1000.0), hasPower, hrSrc)
    }

    /** Power-sampled moving seconds over moving seconds; null under a minute moving or before a profile. */
    internal fun powerCoverage(): Double? = fatigue?.takeIf { movingS >= 60.0 }?.let { (it.movingSeconds / movingS).coerceAtMost(1.0) }

    /** HR-estimated moving seconds over moving seconds; null under a minute moving or without Keytel inputs. */
    private fun hrCoverage(): Double? = if (movingS >= 60.0 && keytelReady()) (hrSignals.seconds / movingS).coerceAtMost(1.0) else null

    private fun arbitrate(c: AlertCandidate, a: PacingAlert, now: Long, adv: () -> String): ArbiterVerdict {
        evaluatedCandidateKeys += c.key
        val v = arbiter.evaluate(c, now, emergencyActive || emergencyProbe())
        lastDispatched = liveAlerts && v.fire && alertSink?.invoke(a) == true
        if (lastDispatched) arbiter.recordFired(c.source, c.key, c.severity, now)
        calibLogger?.log(Event.PACE_ADV) {
            "${adv()},key=${c.key},sev=${f(c.severity, 2)},would_alert=${v.fire},suppressed_by=${v.suppressedBy ?: "none"}," +
                "bypass=${v.bypass ?: "none"},live=$liveAlerts"
        }
        return v
    }

    /** Adds the stretch since the previous tick, only when both ends are on the route, the route distance matches the
     *  odometer (no detour, no position jump) and the source measured ≥ 90 % of its moving time. */
    private fun learnRouteWork(prof: ElevationProfile?, pos: Double?, dOdo: Double, dMov: Double) {
        val from = lastTickPosM; lastTickPosM = pos
        val kj = fatigue?.kj ?: 0.0; val pS = fatigue?.movingSeconds ?: 0.0
        val hKj = hrSignals.kj; val hS = hrSignals.seconds
        val dKj = kj - lastTickKj; val dPs = pS - lastTickPowerS; val dHkj = hKj - lastTickHrKj; val dHs = hS - lastTickHrS
        lastTickKj = kj; lastTickPowerS = pS; lastTickHrKj = hKj; lastTickHrS = hS
        if (prof == null || from == null || pos == null || pos <= from || dMov <= 0) return
        if (abs((pos - from) - dOdo) > maxOf(ROUTE_WORK_SLACK_M, 0.3 * dOdo)) return
        val gain = prof.gainBetween(from, pos); val flat = prof.pedalledBetween(from, pos)
        // Work done on descents must not raise the flat rate (HR work keeps adding up while coasting).
        val share = (flat / (pos - from)).coerceAtMost(1.0)
        if (dPs >= 0.9 * dMov) powerWork.add(gain, flat, dKj * share)
        if (dHs >= 0.9 * dMov) hrWork.add(gain, flat, dHkj * share)
    }

    /**
     * Ease-off cue INSIDE a climb, shadow only: logged, never shown, until field logs justify it. Once per block, after
     * [EASE_AFTER_MS] in it, when W′ is already below [EASE_W_PCT] and the last 3 min of power would empty it by the top.
     */
    private fun evaluateEase(b: ClimbBlock, pos: Double, now: Long, wPct: Double?, movingNow: Boolean) {
        if (easeBlock == b.key || !movingNow || now - blockAtMs < EASE_AFTER_MS) return
        if (wPct == null || wPct >= EASE_W_PCT || pos - b.startM >= EASE_MAX_FRAC * b.lengthM) return
        val wp = wPrime ?: return
        val toTopS = secondsBetween(pos, b.endM); if (toTopS < EASE_MIN_TO_TOP_S) return
        val p3 = wp.recentMeanW(EASE_POWER_SAMPLES) ?: return
        val atTop = wp.projectPct(toTopS, p3); if (atTop > EASE_TOP_PCT) return
        easeBlock = b.key; easeKj0 = fatigue?.kj; easeMov0 = fatigue?.movingSeconds ?: 0.0
        val v = arbiter.evaluate(AlertCandidate(AlertSource.PACING, "EASE#${b.key}", INTENSITY_SEV), now, emergencyActive || emergencyProbe())
        calibLogger?.log(Event.PACE_CLIMB) {
            "phase=ease,block=${b.key},pos_m=${f(pos, 0)},to_top_s=${f(toTopS, 0)},w_pct=${f(wPct, 2)},p3_w=${f(p3, 0)}," +
                "w_top=${f(atTop, 2)},cap_w=${f(wp.emptyingPowerW(toTopS), 0)},ftp=$ftp," +
                "would_alert=${v.fire},suppressed_by=${v.suppressedBy ?: "none"},shown=false"
        }
    }

    private fun trackClimbs(pos: Double, next: ClimbBlock?, toNextS: Double?, now: Long, wPct: Double?, drift: Double?, movingNow: Boolean) {
        if (next != null && toNextS != null) {
            if (predBlock != next.key) { predBlock = next.key; predFirstAtMs = now; predFirstS = toNextS }
            predLastAtMs = now; predLastS = toNextS
        }
        val fs = fatigue
        val cur = inBlock
        if (cur != null) {
            if (wPct != null) blockWMin = minOf(blockWMin ?: wPct, wPct)
            if (pos < cur.startM || pos > cur.endM) {
                val dMov = (fs?.movingSeconds ?: 0.0) - blockMov0
                val meanW = if (dMov > 0) ((fs?.kj ?: 0.0) - blockKj0) * 1000.0 / dMov else null
                val easeW = easeKj0?.takeIf { easeBlock == cur.key }?.let { kj0 ->
                    val s = (fs?.movingSeconds ?: 0.0) - easeMov0
                    if (s > 0) ((fs?.kj ?: 0.0) - kj0) * 1000.0 / s else null
                }
                calibLogger?.log(Event.PACE_CLIMB) {
                    "phase=end,block=${cur.key},w_min=${f(blockWMin, 2)},mean_w=${f(meanW, 0)},drift=${f(drift)},after_ease_w=${f(easeW, 0)}"
                }
                inBlock = null
            } else evaluateEase(cur, pos, now, wPct, movingNow)
        }
        if (inBlock == null) {
            val b = blocks.firstOrNull { pos >= it.startM && pos <= it.endM } ?: return
            inBlock = b; blockAtMs = now; blockWMin = wPct; blockKj0 = fs?.kj ?: 0.0; blockMov0 = fs?.movingSeconds ?: 0.0
            val tracked = predBlock == b.key
            calibLogger?.log(Event.PACE_CLIMB) {
                "phase=start,block=${b.key},len_m=${f(b.lengthM, 0)},gain_m=${f(b.gainM, 0)}," +
                    "pred_s_first=${if (tracked) f(predFirstS, 0) else "na"}," +
                    "pred_s_at_last_eval=${if (tracked) f(predLastS, 0) else "na"}," +
                    "actual_s=${if (tracked) f((now - predFirstAtMs) / 1000.0, 0) else "na"}," +
                    "actual_s_since_last_eval=${if (tracked) f((now - predLastAtMs) / 1000.0, 0) else "na"}"
            }
        }
    }

    private fun advFields(i: PacingInput, d: PacingDecision, hrCov: Double?, hr5: Double?, z4: Int?) =
        "state=${d.state},recover_w=${d.recoverW},reason=${d.reason},moving=${i.moving},has_power=${i.hasPower}," +
            "pos_trusted=${i.positionTrusted},climbs_known=${i.climbsKnown},remaining_s=${f(i.remainingMovingS, 0)}," +
            "elapsed_s=${f(i.elapsedMovingS, 0)},blocks_ahead=${i.blocksAhead},next_block=${i.nextBlockId ?: "na"}," +
            "to_next_s=${f(i.secondsToNextBlock, 0)},to_next_m=${f(i.metresToNextBlock, 0)},kjkg=${f(i.kjPerKg.takeIf { weightKg > 0 }, 2)}," +
            "proj_finish=${f(i.projectedKjKgFinish, 2)},proj_top=${f(i.projectedKjKgNextTop, 2)},knee=${f(i.kneeKjKg)}," +
            "knee_src=${if (kneeKjKgOverride != null) "override" else "default"},drift=${f(i.driftPct)}," +
            "drift_stable_s=${f(i.driftStableMs?.div(1000.0), 0)},w_trusted=${i.wTrusted},w_pct=${f(i.wPct, 2)}," +
            "proj_w_block=${f(i.projectedWAtNextBlockPct, 2)},power_cov=${f(i.powerCoverage, 2)},ms_since_med=${i.msSinceWellnessOrMedical ?: "na"}," +
            "ftp=$ftp,kind=$kind,gp_conf=${gradePace.isConfident(kind, 0.0)}," +
            "src=${if (i.hasPower) "power" else if (i.hrWork) "hr" else "none"},hr_cov=${f(hrCov, 2)},hr5=${f(hr5, 0)},z4=${z4 ?: "na"}"

    private fun f(v: Double?, decimals: Int = 1): String =
        if (v == null || !v.isFinite()) "na" else String.format(Locale.US, "%.${decimals}f", v)

    companion object {
        /** "≤N W" only when it reads as a real ease-off: CONSERVE entered by the projection (a drift entry has no
         *  power budget), N within [0.5, 0.95] × the mean moving power and ≥ 0.4 × FTP. Else no number. */
        internal fun plausibleCeiling(rawW: Int?, byProjection: Boolean, meanW: Double, ftp: Int): Int? =
            rawW?.takeIf { byProjection && it >= 0.5 * meanW && it <= 0.95 * meanW && it >= 0.4 * ftp }
        const val DEFAULT_KNEE_KJKG = 30.0
        /** The Karoo drops a climb at or just before its start (field: between 1945 and 2190 m for a 2070 m start). */
        const val CLIMB_REACHED_SLACK_M = 200.0
        const val WALL_CHECK_MS = 5_000L
        const val WALL_LEAD_S = 30.0
        /** A slow rider (30 s ≈ 70 m at 8 km/h) is still warned this far out. */
        const val WALL_LEAD_MIN_M = 100.0
        /** How long the alert stays on screen (autoDismissMs in dispatchPacingAlert). */
        const val WALL_SHOWN_MS = 12_000L
        /** Less time than this to the wall: warn now, even over the previous one. */
        const val WALL_HOLD_MIN_S = 15.0
        /** Closer than this the rider is already on it: no warning. */
        const val WALL_TOO_LATE_M = 20.0
        /** A speed glitch must not warn a wall kilometres away. */
        const val WALL_LEAD_MAX_M = 600.0
        /** Below a CONSERVE (≥ 1 past the knee): a harder later CONSERVE can still bypass the pacing rate. */
        const val INTENSITY_SEV = 0.5
        /** This much metered moving time makes it a power ride: no HR work estimate for the rest of it. */
        const val POWER_RIDE_S = 60.0
        const val ROUTE_WORK_SLACK_M = 50.0
        const val EASE_AFTER_MS = 180_000L
        const val EASE_POWER_SAMPLES = 180
        const val EASE_W_PCT = 0.60
        const val EASE_TOP_PCT = 0.05
        const val EASE_MAX_FRAC = 0.8
        const val EASE_MIN_TO_TOP_S = 300.0
        const val FUEL_OVERLAP_MS = 15 * 60_000L
        const val COND_SUSTAIN_MS = 90_000L
        const val BLOCKS_REFRESH_MS = 5 * 60_000L
        const val POWER_STALE_MS = 10_000L
        const val HR_STALE_MS = 5_000L
        const val SPEED_STALE_MS = 5_000L
        const val MIN_PROJ_MOVING_S = 600.0
        const val SAVE_EVERY_MOVING_S = 600.0
        /** Stable across block recomputes (ids renumber when gaps merge): route metres of the block start. */
        private val ClimbBlock.key: Int get() = startM.roundToInt()
    }
}
