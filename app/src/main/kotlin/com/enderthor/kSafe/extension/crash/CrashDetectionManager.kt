package com.enderthor.kSafe.extension.crash

import android.content.Context
import android.hardware.SensorManager
import com.enderthor.kSafe.BuildConfig
import com.enderthor.kSafe.data.CrashSensitivity
import com.enderthor.kSafe.data.KSafeConfig
import com.enderthor.kSafe.extension.managers.CalibrationLogger
import com.enderthor.kSafe.extension.util.Clock
import com.enderthor.kSafe.extension.util.SystemClock
import com.enderthor.kSafe.extension.util.formatUs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import kotlin.math.abs

/**
 * Facade over [SensorReader] (Task 2.4), [CrashStateMachine] (Task 2.3) and
 * [SpeedDropMonitor] (Task 1.x). Owns the lifecycle, the crash cooldown, the
 * config → [Thresholds] mapping (including the dynamic peak boost), and the rich
 * calibration-log surface that the tuning workflow relies on.
 *
 * The algorithm itself lives in [CrashStateMachine]. This class:
 *  - Maps [KSafeConfig] sensitivity preset → numeric thresholds (verbatim tables
 *    from the previous monolithic implementation).
 *  - Computes the dynamic peak boost (POST_TMO + grade-aware) and rebuilds the
 *    [Thresholds] passed to the state machine when the effective threshold changes.
 *  - Observes [CrashStateMachine.Decision] transitions to emit the contextual
 *    IMPACT_ENTER / IMPACT_TIMEOUT / SILENCE_ENTER / SILENCE_TIMEOUT / CRASH_CONFIRMED
 *    rows with the surrounding ride context (speed, grade, cadence, gyro, buffer
 *    snapshot, noise) — these used to live inline in `processAccelerometer` and
 *    drive offline calibration.
 *  - Maintains the `lastCrashTime` cooldown gate; both the accelerometer pipeline
 *    and the speed-drop monitor route their confirmations through [confirmCrash].
 *
 * The public surface is unchanged from the pre-refactor implementation so
 * [com.enderthor.kSafe.extension.KSafeExtension] does not need to change.
 */
class CrashDetectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val onCrashDetected: () -> Unit,
    private val calibLogger: CalibrationLogger? = null,
    private val clock: Clock = SystemClock,
) {
    // ─── Sensitivity preset → numeric thresholds (verbatim from monolith) ─────

    /** Impact magnitude thresholds for preset levels: total acceleration vector (gravity ~9.8 included) */
    private val impactThresholds = mapOf(
        CrashSensitivity.LOW    to 55.0,  // ~5.5g — hard impacts; MTB/gravel friendly
        CrashSensitivity.MEDIUM to 45.0,  // ~4.5g — balanced road + MTB
        CrashSensitivity.HIGH   to 35.0,  // ~3.5g — road bike, more sensitive
        // CUSTOM → reads config.customCrashThreshold at runtime
    )

    /**
     * Single-sample peak thresholds — a parallel detector that fires on a single raw sample
     * exceeding this bar, without requiring the 3-sample sliding average.
     * All presets use pthr = smooth_thr + 5.
     *
     * **History note:** a v2.1 candidate widened these by +5..+8 m/s² in response to FP
     * reports. The reports were re-attributed to a v1.2.0-era bug (gyro entry path, fixed
     * in commit ab69a40 before v2.0.0) so the widening was reverted — v2.0.0 already
     * shipped without the gyro entry path that produced those FPs. Future tuning should
     * wait for a v2.0+ FP log with the (now-working) calibration logger so the change
     * is targeted at the actual trigger path (peak vs smooth vs gyro-stale-fix corner case)
     * rather than guesswork.
     */
    private val peakImpactThresholds = mapOf(
        CrashSensitivity.LOW    to 60.0,
        CrashSensitivity.MEDIUM to 50.0,
        CrashSensitivity.HIGH   to 40.0,
        // CUSTOM → 1.3× customCrashThreshold, capped at 80 m/s²
    )

    /** Impact window per sensitivity level: max time from impact to confirm crash. */
    private val impactWindowMs = mapOf(
        CrashSensitivity.LOW    to 25_000L,  // MTB: bike may keep rolling after a hard crash
        CrashSensitivity.MEDIUM to 20_000L,  // gravel/mixed
        CrashSensitivity.HIGH   to 15_000L,  // road bike: crashes settle quickly
        CrashSensitivity.CUSTOM to 20_000L   // reasonable default for custom
    )

    companion object {
        /**
         * Vigilance speed-freshness gate. True only when speed is BOTH not GPS-stale AND its value
         * changed within [freshMs] — a GPS frozen at a non-zero value reads "not stale" for up to
         * GPS_STALE_MS but its value stops changing; this catches that before the vigilance window clears.
         *
         * The age must also be NON-NEGATIVE. [speedLastChangeMs] is stamped on the wall clock, so a
         * backward GNSS/NTP step puts it in the future and a bare `age < freshMs` reads that as
         * *maximal* freshness. The vigilance window measures its own duration on the monotonic
         * clock, so it closes on schedule and takes its verdict from here — meaning a stepped clock
         * would let it CLEAR a downed rider whose GPS is frozen above the speed floor. Treat a
         * stepped clock as not fresh, matching [MovingVigilance.onTick]'s negative-elapsed policy:
         * the fail-safe direction is ESCALATE.
         */
        @JvmStatic
        internal fun isSpeedFreshForVigilance(
            nowMs: Long, gpsStale: Boolean, speedLastChangeMs: Long, freshMs: Long,
        ): Boolean = !gpsStale && (nowMs - speedLastChangeMs) in 0 until freshMs

        /** Slack past the window end so a driver-delivered close wins the normal race. */
        private const val DEADLINE_GRACE_MS = 150L

        const val GRAVITY = 9.81
        // "No crash yet / cooldown inactive" sentinel for [lastCrashTime]. The cooldown
        // gate is monotonic — `(clock.monotonicMs() - lastCrashTime) > crashCooldownMs`
        // — and `monotonicMs()` is `elapsedRealtime()`, which is SMALL right after boot.
        // A `0L` sentinel therefore reads as "cooldown active" for the first
        // `crashCooldownMs` of device uptime (`now - 0 <= cooldown`), suppressing a real
        // impact in that window. A large-negative sentinel makes `now - sentinel` always
        // exceed any cooldown, so the gate is correctly OPEN until a real confirmation
        // stamps `lastCrashTime`. Half of MIN_VALUE keeps `now - sentinel` clear of
        // Long overflow for any plausible `elapsedRealtime()`.
        const val COOLDOWN_INACTIVE = Long.MIN_VALUE / 2
        // Single source of truth: alias the public constant on [SensorReader] (used as its
        // default constructor argument and exposed for tests). Both the manager-side
        // boundary checks and the SensorReader's per-sample variance-buffer reference now
        // dereference the same const, so they can never drift apart.
        val SILENCE_DEVIATION_MAX = SensorReader.SILENCE_DEVIATION_MAX
        const val SILENCE_DURATION_MS = 4_500L
        const val GYRO_MOVING_MAX = 2.0
        const val GPS_STALE_DEVIATION_MAX = 1.5
        const val GPS_STALE_SILENCE_DURATION_MS = 8_000L
        const val GPS_STALE_MS = 10_000L
        const val COLD_START_GUARD_MS = 8_000L
        const val MIN_TIME_SINCE_IMPACT_MS = 500L
        const val CADENCE_QUIET_RPM = 20.0
        const val CADENCE_STALE_MS = 10_000L
        const val LOG_INTERVAL_MS = 2_000L
        const val PERIODIC_LOG_INTERVAL_MS = 120_000L  // 2 min — finer timeline resolution
        /** How long `VIGIL_TRACE` keeps recording after the vigilance window (≈ a countdown). */
        const val VIGIL_TRACE_AFTER_MS = 30_000L

        // ─── Post-IMPACT_TMO dynamic peak-threshold boost ────────────────────
        const val POST_TMO_BOOST = 8.0
        const val POST_TMO_COOLDOWN_MS = 30_000L
        const val POST_CLUSTER_COOLDOWN_MS = 60_000L
        const val CLUSTER_WINDOW_MS = 120_000L
        // Was 3 in v2.0 — lowered to 2 in v2.1 so the cluster boost engages earlier on
        // genuinely rough terrain (bikepark, MTB descents). Two confirmed-then-timed-out
        // impacts within 2 min is already a strong "the terrain is launching the
        // accelerometer over the threshold without a real crash" signal. The boost is
        // additive (+8 m/s² to peak threshold for the cooldown window) and the smoothed
        // path is unchanged, so a real crash on rough terrain still triggers through the
        // sustained-impact path.
        const val CLUSTER_MIN_TMO = 2

        // ── Orientation / silence-duration tuning ────────────────────────────
        /** Minimum impact→stillness gap (ms) that triggers the delayed-stop regime
         *  (20 s upright window). Matches the default in [Thresholds.delayedStopGapMs]. */
        const val DELAYED_STOP_GAP_MS = 8_000L

        /** Silence-window duration (ms) when the bike is assessed as upright after
         *  the impact (orientation regime). Matches [Thresholds.silenceDurationUprightMs]. */
        const val SILENCE_DURATION_UPRIGHT_MS = 20_000L

        /** Minimum speed (km/h) for an impact's pre-reference to count as riding attitude
         *  in the shadow-only [RidingAttitudeBaseline]. */
        const val RIDING_ATTITUDE_MIN_SPEED_KMH = 12.0

        /** Angle threshold (degrees) above which the current gravity vector is
         *  classified as on-side (short window); below it the bike is deemed upright
         *  (long window). Matches [Thresholds.uprightAngleThresholdDegrees]. */
        const val UPRIGHT_ANGLE_THRESHOLD_DEGREES = 45.0

        /** Angle (deg) below which the GAP-regime confirm is vetoed (R6-F). Widened
         *  15° → 25° (session 2ab57f) → 37° (2026-09-19 corpus replay: 13 benign field
         *  GAP confirms at 25–40°, real downed bikes read ≥ 61°). A veto suppresses an
         *  SOS; see [Thresholds.gapVetoUprightAngleDeg] for the FN reasoning. Matches it. */
        const val GAP_VETO_UPRIGHT_ANGLE_DEG = 37.0

        /** Angle (deg) below which the PROMPT-stop regime confirm is vetoed (R6-G).
         *  Widened 15° → 20° (2026-10-06 corpus replay: 9 benign field PROMPT confirms
         *  at 15–20°, one dispatched — `cde013_b26795`; real downed bikes read ≥ 61°).
         *  Still stricter than the GAP cone — the prompt stop is more crash-like.
         *  Matches [Thresholds.promptVetoUprightAngleDeg]. */
        const val PROMPT_VETO_UPRIGHT_ANGLE_DEG = 20.0

        /** Peak gyro (rad/s) below which the non-gap (prompt-stop) upright veto (R6-G)
         *  may engage — distinguishes a benign stand from an endo that ends upright.
         *  Matches [Thresholds.nonGapUprightVetoMaxGyroRadS]. */
        const val NON_GAP_UPRIGHT_VETO_MAX_GYRO_RAD_S = 3.0

        /** Angle (deg) above which the SILENCE_CHECK speed-rise relaxation engages. */
        const val ON_SIDE_RELAXATION_ANGLE_DEG = 60.0

        /** Speed (km/h) ceiling above which the IMPACT-phase on-side relaxation does
         *  NOT fire — see [Thresholds.onSideRelaxationMaxSpeedKmh] for the full
         *  motivation. Briefly: the relaxation is meant for "bike rolled after the
         *  rider went down", which is incompatible with sustained 25+ km/h. The FP
         *  at elapsed 14141.2 s on the 2026-05-25 ride sat at 34.7 km/h sustained
         *  through 7+ s of "silence" — clear separation from the four real falls in
         *  the same ride, all under 15 km/h. GPS-stale bypasses the ceiling. */
        const val ON_SIDE_RELAXATION_MAX_SPEED_KMH = 25.0

        // ── CrashStateMachine "sample timestamp" base ────────────────────────
        // The state machine treats `sample.timestampMs` as the authoritative time
        // for IMPACT/SILENCE windows. We pass wall-clock so production semantics
        // (e.g. timeSinceImpact) match the monolith verbatim.
    }

    // ─── State ────────────────────────────────────────────────────────────────

    @Volatile private var config = KSafeConfig()
    // `internal` (was `private`) so unit tests can pin the cooldown contract — see
    // `clearCrashCooldown` and CrashDetectionManagerWiringTest. The field still has
    // no public API surface (module-internal at runtime). No production caller reads
    // or writes it from outside this class.
    @Volatile internal var lastCrashTime = COOLDOWN_INACTIVE
    @Volatile private var currentSpeedKmh = 0.0
    /** Timestamp of the most recent [updateSpeed] emission — any emission, even one that
     *  carries the same value as the previous one. Used for dv/dt math in [updateSpeed]. */
    @Volatile private var speedLastEmissionMs = 0L
    /** Timestamp of the most recent emission where the speed value actually CHANGED,
     *  plus a whitelist for explicit-zero emissions (rider stopped at lights with GPS
     *  still alive). [isGpsStale] keys off this — the SDK returns the LAST known speed
     *  bit-exact when GPS lock is lost, so a stretch of identical non-zero emissions
     *  is the tell-tale sign of stale GPS. Replaces the old `speedLastUpdatedTime` which
     *  was stamped on every emission and therefore could never trip the staleness check. */
    @Volatile private var speedLastChangeMs = 0L
    @Volatile private var speedDataReceived = false
    @Volatile private var startTime = 0L
    @Volatile private var lastDecelerationKmhPerS = 0.0

    @Volatile private var currentCadence = 0.0
    @Volatile private var cadenceDataReceived = false
    @Volatile private var currentGrade = 0.0
    @Volatile private var currentRoutingPreference = "ROAD"

    // ─── Boost & calibration tracking ────────────────────────────────────────
    @Volatile private var postImpactBoostUntil = 0L
    // Cluster-detection rolling queue. CO1 fix — accessed from the sensor thread
    // (addLast/first/removeFirst/size inside the IMPACT_TIMEOUT branch) AND from Main
    // (clear() in start/stop/resume lifecycle methods). All mutations and reads MUST be
    // wrapped in `synchronized(recentTmoTimestamps) { ... }` to avoid a torn-state read
    // that would silently corrupt the cluster bookkeeping (cluster detection misfiring or
    // missing). The sensor-thread try/catch in SensorReader would mask the symptom.
    private val recentTmoTimestamps = ArrayDeque<Long>(8)

    // Window-progress accumulators (re-emitted in IMPACT_TIMEOUT calibration row)
    @Volatile private var maxSmoothedInWindow   = 0.0
    @Volatile private var minSpeedInWindow      = Double.MAX_VALUE
    @Volatile private var minDeviationInWindow  = Double.MAX_VALUE
    @Volatile private var gyroBlockedCnt        = 0
    @Volatile private var speedReachedInWindow  = false

    // Rate-limit timestamps
    @Volatile private var lastHighMagLogMs = 0L
    @Volatile private var lastSilenceBrokenMs = 0L
    @Volatile private var lastGyroBlockedLogMs = 0L
    @Volatile private var lastCadGateSuppressedLogMs = 0L
    @Volatile private var lastPeriodicLogMs = 0L
    @Volatile private var lastLogTime = 0L
    @Volatile private var lastGpsStaleState = false
    @Volatile private var lastLoggedSensitivity = config.crashSensitivity

    // Cached effective thresholds applied to the SM (recomputed when boost / grade change)
    @Volatile private var cachedSmoothedThr = 45.0
    @Volatile private var cachedPeakThr     = 50.0
    @Volatile private var cachedWindowMs    = 20_000L
    @Volatile private var cachedEffectivePeakThr = 50.0

    private val crashCooldownMs get() = (config.countdownSeconds * 1_000L) + 30_000L

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    // ─── Composition ──────────────────────────────────────────────────────────

    private val sensorReader = SensorReader(
        sensorManager = sensorManager,
        clock = clock,
        accelStillDeviationMax = SILENCE_DEVIATION_MAX,
        onSample = { sample -> onSensorSample(sample) },
    )

    // `internal` (was `private`) so unit tests can drive the state machine into IMPACT /
    // SILENCE_CHECK and assert the facade's onPause(auto) preservation logic — see
    // CrashDetectionManagerWiringTest. Read-only from outside this class.
    internal val stateMachine = CrashStateMachine(
        thresholds = buildThresholds(config, effectivePeakThr = cachedEffectivePeakThr),
        clock = clock,
    )

    private val movingVigilance = MovingVigilance(stateMachine.thresholds)

    /** Shadow-only per-ride riding attitude; logged as `ride_*` on CRASH_OK / GAP_VETO, decides nothing. */
    private val ridingAttitude = RidingAttitudeBaseline()

    /** The current impact's qualifying pre-reference, admitted at the NEXT impact so this
     *  event's own CRASH_OK / GAP_VETO row is measured against a baseline that excludes it. */
    private var pendingRidingRef: Vec3? = null

    /**
     * Deadline for the diagnostic VIGIL_SHADOW row (`0L` = none pending). Stamped at
     * VIGIL_ARM and evaluated in [onSensorSample] independently of [movingVigilance],
     * so it still fires after an early ESCALATE has already reset the vigilance —
     * that is the whole point: it records what the window WOULD have decided.
     * Diagnostic only; nothing reads it back.
     *
     * `@Volatile` for the same reason as [speedLastChangeMs]: written from the sensor
     * thread (arm) and from the main thread ([stop] / [onPause]).
     *
     * A second on-side confirm arming inside an open probe overwrites the deadline and
     * the earlier probe is lost. Deliberate: re-arming means a fresh window, and a
     * diagnostic row is not worth a queue.
     */
    /**
     * Owned deadline for an armed vigilance window (2026-09-12 adversarial review).
     *
     * [driveMovingVigilance] is called from exactly two places — [updateSpeed] and
     * [onSensorSample]. The SPEED stream was added as the sensor-independent second driver
     * precisely so a stalled accelerometer could not strand a confirmed crash, but if BOTH
     * feeds go quiet while the service is still alive (no `stop()`, no pause, so none of the
     * escalate-on-abandon paths fire) an armed window stays armed indefinitely and no
     * countdown ever starts. Deferring the staleness verdict is what made that reachable:
     * the old rule escalated on the arming tick when it was already stale.
     *
     * This is NOT the accepted process-death gap — the process is alive here, and the
     * exposure is unbounded rather than one window. So the window owns a real timer: a
     * missed deadline resolves the same way a driver-delivered one would, and the resolution
     * is fail-safe because a window that reaches its end with no fresh speed can only
     * ESCALATE.
     */
    @Volatile private var vigilanceDeadlineJob: Job? = null
    @Volatile private var vigilanceShadowDeadlineMs: Long = 0L

    /** Diagnostic-only `VIGIL_TRACE` recorder — see [CalibrationLogger.Event.VIGILANCE_TRACE]. */
    private val vigilanceTrace = SpeedTrace(
        periodMs = 1_000L,
        durationMs = stateMachine.thresholds.movingVigilanceWindowMs + VIGIL_TRACE_AFTER_MS,
    )

    /**
     * Whether speed fell below `movingVigilanceSpeedKmh` at ANY sample of the open shadow window.
     * Sticky, because the rule the probe now models (the PRE-2.2.3 rule) escalated on the first
     * such sample — a mid-window dip that recovered still means "it would have escalated".
     */
    @Volatile private var vigilanceShadowFloorBreach: Boolean = false

    /**
     * Whether speed was NOT genuinely fresh at any sample of the open shadow window. Sticky, for
     * the same reason as [vigilanceShadowFloorBreach]: the old rule escalated on the first stale
     * sample, so a freeze that recovered before window end still counts.
     *
     * This latch is what makes the probe measure something again. Until 2.2.2 the probe modelled
     * the DEFERRED rule — which is now the rule that ships, so it could only ever agree with
     * itself and confirm nothing. It now models the rule that was REPLACED, so a
     * `real=CLEAR, would_be=ESCALATE` row marks exactly one flip: an alert the old rule would have
     * raised and this one does not. That count is the false-negative budget being spent, and it is
     * the only number worth watching. The converse (`real=ESCALATE, would_be=CLEAR`) is impossible
     * by construction — any breach or staleness the new rule escalates on is also latched here —
     * so its appearance in a sweep means the probe and the rule have drifted apart.
     */
    @Volatile private var vigilanceShadowStaleSeen: Boolean = false

    private val speedDropMonitor = SpeedDropMonitor(
        scope = scope,
        clock = clock,
        accelStillSinceProvider = { sensorReader.accelStillSinceMs },
        cooldownGate = { (clock.monotonicMs() - lastCrashTime) > crashCooldownMs },
        onConfirm = { confirmCrash(CrashSource.SPEED_DROP) },
        calibLogger = calibLogger,
    )

    // ─── Public API (unchanged from pre-refactor) ────────────────────────────

    fun start(config: KSafeConfig) {
        this.config = config
        if (!config.crashDetectionEnabled) {
            Timber.d("CrashDetection disabled in config, skipping start")
            return
        }
        // An armed vigilance window must never be carried across a session boundary. The ride-stop
        // contract (R8-C) treats an armed confirm as abandonment and escalates, and [stop] does
        // that — but the Idle path does NOT always route through [stop]: with either outside-ride
        // option enabled, `KSafeExtension.applyIdleMonitoring` calls start() directly to re-arm
        // post-ride monitoring. Without this, a crash confirmed in the last seconds of a ride kept
        // its window open across the boundary and could later CLEAR on fresh riding speed, or
        // strand if both drivers went quiet. Escalating here (rather than only in that one caller)
        // means every entry point inherits the guarantee.
        if (movingVigilance.isArmed) {
            calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ESCALATE) {
                "reason=session_restart,speed=%.1f".formatUs(currentSpeedKmh)
            }
            movingVigilance.reset()
            cancelVigilanceDeadline()
            confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
        }
        flushVigilanceTrace(cut = "session_restart")
        vigilanceShadowDeadlineMs = 0L
        vigilanceShadowFloorBreach = false
        vigilanceShadowStaleSeen = false
        startTime = clock.nowMs()
        speedDataReceived = false
        lastPeriodicLogMs = 0L
        lastGpsStaleState = false
        lastLoggedSensitivity = config.crashSensitivity
        postImpactBoostUntil = 0L
        synchronized(recentTmoTimestamps) { recentTmoTimestamps.clear() }
        resetWindowAccumulators()
        ridingAttitude.clear()   // new ride; deliberately kept across pause/resume
        pendingRidingRef = null

        rebuildThresholds(boostActive = false)
        stateMachine.reset()
        sensorReader.start(handler = null)

        Timber.d("CrashDetectionManager STARTED (sensitivity=${config.crashSensitivity}, threshold=${cachedSmoothedThr}m/s²)")
        if (config.speedDropDetectionEnabled) speedDropMonitor.start(config.speedDropMinutes)
    }

    /**
     * Resume crash detection after a ride pause. Equivalent to [start] for the
     * current implementation; kept as a distinct entry point so the facade can
     * express "ride resume" intent (vs a fresh ride) and route the state
     * machine through [CrashStateMachine.resumeForRide].
     */
    fun resume(config: KSafeConfig) {
        this.config = config
        if (!config.crashDetectionEnabled) {
            Timber.d("CrashDetection disabled in config, skipping resume")
            return
        }
        startTime = clock.nowMs()
        speedDataReceived = false
        lastPeriodicLogMs = 0L
        lastLoggedSensitivity = config.crashSensitivity
        postImpactBoostUntil = 0L
        synchronized(recentTmoTimestamps) { recentTmoTimestamps.clear() }
        resetWindowAccumulators()
        rebuildThresholds(boostActive = false)
        // movingVigilance is intentionally NOT reset here. An armed verification window must
        // survive a brief autopause: a mid-motion confirm diverted to vigilance means the rider
        // may be down — losing the window on autopause could cause an FN. The per-sample tick
        // in onSensorSample continues to drive escalation if the rider actually stopped.
        // If the state machine is mid-IMPACT or mid-SILENCE_CHECK at resume time
        // (auto-resume during an in-flight crash detection — the symmetric case
        // to I3's autopause preservation), do NOT reset it. The accelerometer
        // pipeline has been running through the pause; the in-flight detection
        // must be allowed to complete and confirm. After a manual pause the
        // state machine was wiped by onPause(auto=false) and is already in
        // MONITORING, so this conditional is a no-op for that case.
        if (stateMachine.state != CrashStateMachine.State.MONITORING) {
            // I-NEW-1: the SM carries its prior [lastSpeedGpsStale] across the pause.
            // If the facade reset its own [lastGpsStaleState] to a fixed value here,
            // the transition gate in [onSensorSample] (`gpsCurrentlyStale != lastGpsStaleState`)
            // could evaluate false on the first post-resume sample and the SM would
            // never get a fresh push — leaving it in stale-mode (8 s silence window)
            // when GPS is actually fresh (4.5 s window). Re-read the current staleness
            // and push it into the SM so both views are coherent from sample 1.
            val staleNow = isGpsStale(clock.nowMs())
            lastGpsStaleState = staleNow
            stateMachine.setSpeedGpsStale(staleNow)
            Timber.d("CrashDetectionManager RESUMED — preserving in-flight ${stateMachine.state} (auto-resume mid-crash), re-synced gps_stale=$staleNow")
        } else {
            // Fresh-monitoring branch: the SM is about to be reset, so it correctly
            // starts with `lastSpeedGpsStale = false`. The facade flag follows suit.
            lastGpsStaleState = false
            stateMachine.resumeForRide()
            Timber.d("CrashDetectionManager RESUMED — state machine reset (manual-pause resume or no in-flight detection)")
        }
        sensorReader.start(handler = null)
        if (config.speedDropDetectionEnabled) speedDropMonitor.start(config.speedDropMinutes)
    }

    fun stop() {
        sensorReader.stop()
        speedDropMonitor.stop()
        stateMachine.reset()
        if (movingVigilance.isArmed) {
            // Escalate-on-abandon: a suspect on-side confirm was mid-verification when the ride
            // stopped. We can't assume the rider is conscious — never silently drop it (no FN).
            calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ESCALATE) {
                "speed=%.1f,reason=ride_stop".formatUs(currentSpeedKmh)
            }
            confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
        }
        movingVigilance.reset()
        cancelVigilanceDeadline()
        flushVigilanceTrace(cut = "ride_stop")
        vigilanceShadowDeadlineMs = 0L   // never let a pending probe leak into the next ride
        vigilanceShadowFloorBreach = false
        vigilanceShadowStaleSeen = false
        resetWindowAccumulators()
        // Clear the rolling TMO-cluster deque (cleared in start()/resume() too) so a
        // stop leaves no stale cluster state behind.
        synchronized(recentTmoTimestamps) { recentTmoTimestamps.clear() }
        // Clear the post-confirmation cooldown gate. Otherwise a rider who disables crash
        // detection mid-cooldown then re-enables it within ~30 s would have a legitimate
        // impact suppressed by stale cooldown state from the previous session.
        lastCrashTime = COOLDOWN_INACTIVE
        Timber.d("CrashDetectionManager STOPPED")
    }

    fun updateConfig(newConfig: KSafeConfig) {
        val wasEnabled = this.config.crashDetectionEnabled
        val oldSensitivity = this.config.crashSensitivity
        val oldCustomThr = this.config.customCrashThreshold
        this.config = newConfig

        // Log mid-ride config changes so the CSV captures the moment thresholds shifted.
        if (calibLogger != null && calibLogger.isEnabled &&
            (newConfig.crashSensitivity != oldSensitivity || newConfig.customCrashThreshold != oldCustomThr)) {
            val newThr = smoothedThresholdFor(newConfig)
            calibLogger.log(CalibrationLogger.Event.PERIODIC) {
                "config_change=true,old_preset=$oldSensitivity,new_preset=${newConfig.crashSensitivity},new_thr=$newThr,min_spd=${newConfig.minSpeedForCrashKmh}"
            }
            lastLoggedSensitivity = newConfig.crashSensitivity
        }

        rebuildThresholds(boostActive = clock.nowMs() < postImpactBoostUntil)

        // If crash detection was toggled, restart listener
        if (wasEnabled && !newConfig.crashDetectionEnabled) stop()
        else if (!wasEnabled && newConfig.crashDetectionEnabled) start(newConfig)
    }

    fun updateSpeed(speedKmh: Double) {
        // D6/G2 fix — drop NaN AND Infinity samples. NaN equality is non-reflexive
        // (`NaN != currentSpeedKmh` is always true) so a single NaN would stamp
        // speedLastChangeMs forever and disable GPS-stale detection. Infinity passes
        // the NaN guard but latches `lastSpeedKmh = Infinity` in the state machine,
        // making `lastSpeedKmh < crashConfirmSpeedKmh` always false → IMPACT can't
        // transition to SILENCE_CHECK via the speed-drop branch until the GPS-stale
        // fallback engages 10 s later.
        if (!speedKmh.isFinite()) return
        val now = clock.nowMs()
        val elapsed = if (speedLastEmissionMs > 0) (now - speedLastEmissionMs) / 1000.0 else 0.0
        if (elapsed >= 0.2 && speedDataReceived) {
            lastDecelerationKmhPerS = (speedKmh - currentSpeedKmh) / elapsed
        }
        if (!speedDataReceived) {
            speedDataReceived = true
            Timber.d("Cold-start guard lifted: first speed data received (%.1f km/h)", speedKmh)
        }
        val changed = speedKmh != currentSpeedKmh
        currentSpeedKmh = speedKmh
        speedLastEmissionMs = now
        // Stamp speedLastChangeMs on real value changes, on explicit-zero emissions
        // (rider stopped — GPS still alive even if value is bit-exact 0.0 across
        // emissions), and on the very first emission (bootstrap). A stuck non-zero
        // value across emissions is exactly the SDK's GPS-lost behaviour, so leaving
        // speedLastChangeMs untouched is what trips [isGpsStale] after GPS_STALE_MS.
        if (changed || speedKmh == 0.0 || speedLastChangeMs == 0L) speedLastChangeMs = now

        // Push to the state machine — this is the ONLY path that marks "real speed update
        // received", which the cold-start guard keys off. The staleness view is pushed
        // separately to the SM via `stateMachine.setSpeedGpsStale` on transition (see
        // [onSensorSample]). [SensorSample] no longer carries a per-tick `gpsStale` field
        // as of P1 — the SM holds its own `lastSpeedGpsStale` flag updated by that setter.
        stateMachine.onSpeedUpdate(speedKmh)
        speedDropMonitor.onSpeedUpdate(speedKmh, isGpsStale(now))

        // Second, sensor-independent driver for an armed vigilance window (see
        // [driveMovingVigilance]): a stalled accelerometer must not be able to strand a
        // confirmed crash short of its countdown.
        driveMovingVigilance(now)
    }

    fun updateCadence(cadenceRpm: Double) {
        if (!cadenceDataReceived) {
            cadenceDataReceived = true
            Timber.d("Cadence sensor online: first reading %.0f RPM", cadenceRpm)
        }
        currentCadence = cadenceRpm
        stateMachine.onCadenceUpdate(cadenceRpm)
    }

    fun updateGrade(gradePercent: Double) {
        val previous = currentGrade
        currentGrade = gradePercent
        // Grade-aware peak boost changes when grade crosses one of the discrete bands.
        if (gradeBoost(previous) != gradeBoost(gradePercent)) {
            rebuildThresholds(boostActive = clock.nowMs() < postImpactBoostUntil)
        }
    }

    fun updateRideProfile(routingPreference: String) {
        currentRoutingPreference = routingPreference
        Timber.d("Ride profile routing preference updated: $routingPreference")
    }

    fun resetSpeedDropOnPause() {
        speedDropMonitor.onPause()
        Timber.d("Speed-drop timer reset on ride pause")
    }

    /**
     * Clear the crash cooldown so the next genuine crash is not suppressed.
     *
     * `lastCrashTime` is stamped by [confirmCrash] at confirmation and gates a
     * ~60 s cooldown that de-duplicates the accelerometer pipeline against the
     * speed-drop watchdog. When the rider CANCELS a crash-triggered countdown no
     * alert is sent — there is nothing to de-duplicate — so the cooldown must be
     * dropped, otherwise a real crash within the window is silently suppressed.
     * A false positive and a real crash can be correlated (same rough descent),
     * so this is a reachable false-negative path.
     */
    fun clearCrashCooldown() {
        lastCrashTime = COOLDOWN_INACTIVE
    }

    /**
     * Handle a ride pause. [auto] is `RideState.Paused.auto` — the Karoo SDK's flag
     * for an automatic pause (speed reached 0) vs a manual pause (rider tapped pause).
     *
     * The pre-impact vector ring is always invalidated (a floor timestamp so samples
     * captured before the pause are ignored) — harmless to an in-flight event, whose
     * pre-impact reference was already captured at IMPACT entry, and correct for a
     * café-stop autopause so a later impact does not average pre-pause samples.
     *
     * On a **manual** pause the rider deliberately stopped — conscious and fine — so
     * the in-flight IMPACT/SILENCE_CHECK state is wiped (`stateMachine.onPause()`).
     *
     * On an **automatic** pause the bike stopped on its own, which is exactly what a
     * real crash does. The in-flight state is NOT wiped: the state machine keeps
     * running on the always-on accelerometer stream so a crash-in-progress confirms
     * during the pause. Without this, an autopause (~3-6 s after speed hits 0) would
     * erase the detection of the very crash that caused the stop.
     */
    fun onPause(auto: Boolean) {
        sensorReader.invalidateVectorRing()
        if (auto) {
            Timber.d("CrashDetectionManager: autopause — in-flight detection preserved")
        } else {
            stateMachine.onPause()
            if (movingVigilance.isArmed) {
                // Escalate-on-abandon: a suspect on-side confirm was mid-verification when a pause
                // arrived. Manual vs auto pause is not reliably distinguishable and a downed rider
                // cannot be assumed conscious — never silently drop an armed confirm (no FN).
                calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ESCALATE) {
                    "speed=%.1f,reason=manual_pause".formatUs(currentSpeedKmh)
                }
                confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
            }
            movingVigilance.reset()
            cancelVigilanceDeadline()
            flushVigilanceTrace(cut = "manual_pause")
            vigilanceShadowDeadlineMs = 0L
            vigilanceShadowFloorBreach = false
            vigilanceShadowStaleSeen = false
            Timber.d("CrashDetectionManager: manual pause — state machine reset")
        }
    }

    // ─── Internal: per-sample callback from SensorReader ─────────────────────

    private fun onSensorSample(rawSample: SensorSample) {
        val now = rawSample.timestampMs

        // Speed staleness check, computed once per sample.
        val gpsCurrentlyStale = isGpsStale(now)
        if (gpsCurrentlyStale != lastGpsStaleState) {
            lastGpsStaleState = gpsCurrentlyStale
            // P1 — push the new staleness view to the SM only on transition; otherwise
            // the per-sample volatile write is wasted bandwidth. The SM reads the field
            // lazily inside IMPACT / SILENCE_CHECK only.
            stateMachine.setSpeedGpsStale(gpsCurrentlyStale)
            if (gpsCurrentlyStale) {
                calibLogger?.log(CalibrationLogger.Event.GPS_STALE) {
                    "stale=true,since_ms=${now - speedLastChangeMs},last_speed=%.1f,state=${stateMachine.state}".formatUs(currentSpeedKmh)
                }
            }
        }
        // P1 — no per-tick sample.copy. Use rawSample directly; the SM picks up
        // staleness from the volatile field set on transition above.
        val sample = rawSample

        // Periodic debug log (debug builds only).
        if (BuildConfig.DEBUG && now - lastLogTime > LOG_INTERVAL_MS) {
            lastLogTime = now
            Timber.v("Accel raw=%.2f smooth=%.2fm/s² state=%s thr=%.1f peak_thr=%.1f gyro=%.2f",
                sample.rawMagnitude, sample.smoothedMagnitude, stateMachine.state,
                cachedSmoothedThr, cachedEffectivePeakThr, sample.gyroMag)
        }

        // Recompute boost (timed cool-down) — when boost expires, drop the SM threshold.
        val boostActive = now < postImpactBoostUntil
        val effPeakNow = computeEffectivePeak(boostActive)
        if (abs(effPeakNow - cachedEffectivePeakThr) > 0.0001) {
            cachedEffectivePeakThr = effPeakNow
            stateMachine.setThresholds(buildThresholds(config, effectivePeakThr = effPeakNow))
        }

        // Cooldown gate: in MONITORING, if we're still inside the post-confirm cooldown
        // window the SM must not enter IMPACT. Pre-filter by suppressing the sample's
        // peak/smoothed/gyro magnitudes — this avoids the SM seeing a "spike" during
        // cooldown that would otherwise lead to a re-trigger immediately after the
        // user cancels.
        //
        // D2 fix — uses [Clock.monotonicMs] (elapsedRealtime on Android) instead of
        // sample.timestampMs / clock.nowMs (wall-clock). Without this, an NTP step
        // mid-ride or a manual date change can make (now - lastCrashTime) suddenly
        // exceed crashCooldownMs and lift the cooldown early (duplicate emergency)
        // or go negative and extend it (briefly suppressed). The cooldown is purely
        // in-memory so monotonic time is the right domain.
        val cooldownOk = (clock.monotonicMs() - lastCrashTime) > crashCooldownMs

        // Track the state before submitting the sample so we can detect transitions
        // and emit rich calibration events for them.
        //
        // priorImpactDetected reads the *raw* sample (not the cooldown-quieted version
        // built below). This is deliberate: the calibration log wants to know that a
        // would-be impact arrived during cooldown so the rider/dev can audit whether
        // the cooldown formula is too aggressive. If we ran sampleWouldImpact on the
        // quieted version, every cooldown sample would falsely look "non-impact".
        val priorState = stateMachine.state
        val priorImpactDetected = sampleWouldImpact(sample)

        val sampleForSm = if (priorState == CrashStateMachine.State.MONITORING && !cooldownOk) {
            // Replace with a "quiet" sample so the SM stays in MONITORING.
            sample.copy(
                rawMagnitude = 9.81,
                smoothedMagnitude = 9.81,
                peakMagnitude = 0.0,
                gyroMag = 0.0,
            )
        } else {
            sample
        }

        val decision = stateMachine.onSample(sampleForSm)

        // ─── Diagnostic: CAD_GATE suppression (FN fix, 2026-05-25) ──────────
        // The state machine raises `lastCadenceGateSuppressed` on EVERY sample it
        // stays on-side, so at the ~50 Hz sensor rate one ~1–2 s on-side silence
        // window emitted 170–260 rows (≈ half a periodic-upload chunk). Rate-limit
        // to once per second (CAD_GATE_SUPPRESSED_INTERVAL_MS): the first sample of
        // an episode still logs (the throttle clock starts stale) so the suppression
        // context is preserved, but a sustained on-side window no longer floods the
        // log and evicts real signal. Detection behaviour is unchanged.
        if (stateMachine.lastCadenceGateSuppressed &&
            (now - lastCadGateSuppressedLogMs) > CalibrationLogger.CAD_GATE_SUPPRESSED_INTERVAL_MS) {
            lastCadGateSuppressedLogMs = now
            calibLogger?.log(CalibrationLogger.Event.CADENCE_GATE_SUPPRESSED) {
                // Use the LIVE angle the state machine captured at suppression
                // time (set just before `lastCadenceGateSuppressed = true`).
                // `lastOrientationAngleDeg` is the latched silence-window value,
                // which is still -1.0 on the very first suppression sample
                // because `computeEffectiveSilenceMs` (which writes the latch)
                // runs AFTER the cadence-gate branch in `handleSilenceCheck`.
                val angle = stateMachine.lastCadenceGateSuppressedAngleDeg
                val dev = abs(sample.rawMagnitude - GRAVITY)
                "cadence=%.0f,speed=%.1f,deviation=%.2f,grade=%.1f,angle=%.1f,upright_thr=${stateMachine.thresholds.uprightAngleThresholdDegrees}".formatUs(
                    currentCadence, currentSpeedKmh, dev, currentGrade, angle)
            }
        }

        // ─── Diagnostic: GAP-regime upright veto (R6-F, FP #2 fix) ──────────
        // A delayed stop reached the 20 s confirm gate but orientation showed the
        // bike decisively upright → the gap regime's confirm was vetoed (benign
        // stop, not a crash). Logged once per occurrence so calibration data can
        // count vetoes vs CRASH_OK and catch any real-crash FN (paired MANUAL_SOS).
        if (stateMachine.lastGapUprightVeto) {
            calibLogger?.log(CalibrationLogger.Event.GAP_UPRIGHT_VETO) {
                val dev = abs(sample.rawMagnitude - GRAVITY)
                // regime=GAP (R6-F delayed stop) vs PROMPT (R6-G prompt stop). gyro_peak is
                // the impact→silence rotation that passed the PROMPT gyro gate (gyro_thr);
                // on a GAP veto it is informational only (the gap regime ignores rotation).
                val regime = if (stateMachine.lastUprightVetoGapRegime) "GAP" else "PROMPT"
                // veto_thr must reflect the cone actually applied for THIS regime: GAP uses the
                // lenient gapVetoUprightAngleDeg (37°), PROMPT (prompt-stop, R6-G) the stricter
                // promptVetoUprightAngleDeg (20°). Logging the gap cone unconditionally made every
                // PROMPT-regime row read the GAP cone when the PROMPT cone was in force.
                val vetoThr = if (stateMachine.lastUprightVetoGapRegime)
                    stateMachine.thresholds.gapVetoUprightAngleDeg
                else
                    stateMachine.thresholds.promptVetoUprightAngleDeg
                val ref = stateMachine.preImpactReference
                // pre_x/y/z (pre-impact ref) + sil_x/y/z (averaged silence orientation) make
                // the veto `angle` independently verifiable from the raw geometry.
                "angle=%.1f,veto_thr=$vetoThr,regime=$regime,gyro_peak=%.2f,gyro_thr=${stateMachine.thresholds.nonGapUprightVetoMaxGyroRadS},speed=%.1f,deviation=%.2f,cadence=%.0f,grade=%.1f,preset=${config.crashSensitivity},pre_x=%.2f,pre_y=%.2f,pre_z=%.2f,sil_x=%.2f,sil_y=%.2f,sil_z=%.2f".formatUs(
                    stateMachine.lastGapUprightVetoAngleDeg, stateMachine.peakGyroSinceImpactRadS, currentSpeedKmh, dev, currentCadence, currentGrade,
                    ref.x, ref.y, ref.z,
                    stateMachine.lastSilenceOrientX, stateMachine.lastSilenceOrientY, stateMachine.lastSilenceOrientZ) +
                    ridingAttitudeFields()
            }
        }

        if (stateMachine.lastOnSideDemote) {
            calibLogger?.log(CalibrationLogger.Event.ONSIDE_DEMOTE) {
                "latched=%.1f,live=%.1f,speed=%.1f,gyro_peak=%.2f,gap_ms=${stateMachine.firstSilenceGapMs}".formatUs(
                    stateMachine.lastOnSideDemoteLatchedDeg, stateMachine.lastOnSideDemoteLiveDeg,
                    currentSpeedKmh, stateMachine.peakGyroSinceImpactRadS)
            }
        }

        // ─── Window-progress accumulators ───────────────────────────────────
        if (stateMachine.state == CrashStateMachine.State.IMPACT) {
            val deviation = abs(sample.rawMagnitude - GRAVITY)
            if (sample.smoothedMagnitude > maxSmoothedInWindow) maxSmoothedInWindow = sample.smoothedMagnitude
            if (currentSpeedKmh < minSpeedInWindow)  minSpeedInWindow  = currentSpeedKmh
            if (deviation < minDeviationInWindow)    minDeviationInWindow = deviation
            if (isSpeedDropConfirmed(now)) speedReachedInWindow = true
        }

        // ─── React to state transitions / decisions ──────────────────────────
        when (decision) {
            is CrashStateMachine.Decision.EnterImpact -> {
                // Capture the ~2 s pre-impact orientation reference and hand it to
                // the state machine before the SILENCE_CHECK phase consumes it.
                val ref = sensorReader.preImpactReference(sample.timestampMs)
                stateMachine.setPreImpactReference(ref)
                pendingRidingRef?.let { ridingAttitude.add(it.x, it.y, it.z) }
                pendingRidingRef = if (ref.valid && !lastGpsStaleState && currentSpeedKmh >= RIDING_ATTITUDE_MIN_SPEED_KMH)
                    Vec3(ref.x, ref.y, ref.z) else null
                logImpactEnter(sample, decision.reason, boostActive)
            }
            is CrashStateMachine.Decision.Confirm -> {
                if (confirmReadInMotion()) {
                    if (!movingVigilance.isArmed) {
                        // First mid-motion confirm of this event → log the suspect CRASH_OK and verify.
                        logCrashConfirmed(sample)
                        // ARM-TIME STALENESS GUARD (2026-09-12 adversarial review). Deferring the
                        // verdict is only defensible while the speed reading that diverted this
                        // confirm was itself trustworthy. A confirm taken on a value that is
                        // ALREADY past fresh_thr_ms is indistinguishable from a crash that killed
                        // the speed feed, and the deferred rule would clear it on a single late
                        // sample arriving inside the window. Field: three corpus rows armed on
                        // values 5.0 / 5.6 / 7.9 s old (`67c8ff_248d4c`, `b49412_bbfcb9`,
                        // `67c8ff_9e08f3`), all cleared by the deferred rule. Cost of the guard is
                        // nil on the measured FP class — every escalate in the 2026-09-12 sweep
                        // armed fresh (356 / 857 / 2424 / 2739 ms), including `bd5fc1_5d1905`,
                        // the only one that actually dispatched an alert.
                        val freshAtArm = isSpeedFreshForVigilance(
                            now, isGpsStale(now), speedLastChangeMs,
                            stateMachine.thresholds.movingVigilanceSpeedFreshMs,
                        )
                        // Vigilance and its shadow probe measure duration on the MONOTONIC clock,
                        // not the wall clock the samples are stamped with: a wall-clock step (NTP,
                        // GPS time fix) would otherwise either close the window early — clearing a
                        // real crash without ever observing 4 s — or strand it. `elapsedRealtime()`
                        // cannot step. The two must be armed and read in the SAME domain.
                        if (freshAtArm) {
                            val armMono = clock.monotonicMs()
                            movingVigilance.arm(armMono)
                            vigilanceShadowDeadlineMs = armMono + stateMachine.thresholds.movingVigilanceWindowMs
                            // Re-arming over an open probe must not inherit its breach flag.
                            vigilanceShadowFloorBreach = false
                            vigilanceShadowStaleSeen = false
                            armVigilanceDeadline(armMono)
                        }
                        val sx = stateMachine.lastSilenceOrientX
                        val sy = stateMachine.lastSilenceOrientY
                        val sz = stateMachine.lastSilenceOrientZ
                        val mag = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz)
                        calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ARM) {
                            "sil_mag=%.2f,trust_min=${stateMachine.thresholds.onSideTrustMinAccel},speed=%.1f,window_ms=${stateMachine.thresholds.movingVigilanceWindowMs},spd_age_ms=${now - speedLastChangeMs},floor_kmh=${stateMachine.thresholds.movingVigilanceSpeedKmh},fresh_thr_ms=${stateMachine.thresholds.movingVigilanceSpeedFreshMs},armed=$freshAtArm".formatUs(mag, currentSpeedKmh)
                        }
                        flushVigilanceTrace(cut = "rearm")
                        vigilanceTrace.start(clock.monotonicMs())
                        if (!freshAtArm) {
                            // Not armed: the ARM row above is still emitted because its
                            // `spd_age_ms` is the number this guard is measured by, and
                            // `armed=false` plus the ESCALATE below disambiguates it for the
                            // sweep scripts. Escalate now, exactly as the pre-2.2.3 rule did.
                            calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ESCALATE) {
                                "reason=stale_at_arm,speed=%.1f,gps_stale=${isGpsStale(now)},spd_age_ms=${now - speedLastChangeMs}".formatUs(currentSpeedKmh)
                            }
                            confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
                        }
                    }
                    // else: a 2nd mid-motion confirm during the open window — already being verified.
                    // Deliberately log NOTHING (a bare CRASH_OK here would orphan in calibration analysis)
                    // and do not re-arm (keeps the original 4 s clock).
                } else {
                    // Trustworthy at-rest confirm fires now. If a vigilance window was open, close it with a
                    // named row so the VIGIL_ARM isn't left dangling, then fire.
                    if (movingVigilance.isArmed) {
                        calibLogger?.log(CalibrationLogger.Event.VIGILANCE_CLEAR) {
                            "reason=preempted_by_at_rest_confirm,speed=%.1f".formatUs(currentSpeedKmh)
                        }
                        movingVigilance.reset()
                        cancelVigilanceDeadline()
                        // Close the probe too. This arm was resolved by a real confirm, so there
                        // is nothing left to shadow — and leaving it open manufactures a FALSE
                        // `real=CLEAR / would_be=ESCALATE` row: the rider is now stopped, so the
                        // floor latch trips on every following step and the probe fires ESCALATE
                        // against a CLEAR outcome. That is the exact cell the inverted probe
                        // exists to count as spent FN budget, so an orphan here corrupts the one
                        // number the next sweep reads. Every other reset path already does this.
                        vigilanceShadowDeadlineMs = 0L
                        vigilanceShadowFloorBreach = false
                        vigilanceShadowStaleSeen = false
                    }
                    // alreadyLogged=true: logCrashConfirmed already emitted the canonical
                    // CRASH_CONFIRMED row with full context. confirmCrash must NOT emit a
                    // duplicate (gate-level) CRASH_CONFIRMED for the IMPACT_CONFIRMED path
                    // or downstream consumers that count crashes will double-count.
                    logCrashConfirmed(sample)
                    confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
                }
            }
            is CrashStateMachine.Decision.ReturnToMonitoring -> {
                handleReturnToMonitoring(priorState, sample, now)
            }
            CrashStateMachine.Decision.None -> {
                // Inside MONITORING: log HIGH_MAG_NORISING and IMPACT_SPEED_REJECTED.
                if (priorState == CrashStateMachine.State.MONITORING) {
                    handleMonitoringMisses(sample, priorImpactDetected, cooldownOk, now)
                }
                // Inside IMPACT: log GYRO_BLOCKED if accel quiet + speed dropped + gyro too high.
                else if (priorState == CrashStateMachine.State.IMPACT &&
                         stateMachine.state == CrashStateMachine.State.IMPACT) {
                    handleImpactGyroBlock(sample, now)
                }
                // Inside SILENCE_CHECK: log SILENCE_BROKEN / SILENCE_ENTER transition.
                if (priorState == CrashStateMachine.State.IMPACT &&
                    stateMachine.state == CrashStateMachine.State.SILENCE_CHECK) {
                    logSilenceEnter(sample)
                }
                if (priorState == CrashStateMachine.State.SILENCE_CHECK &&
                    stateMachine.state == CrashStateMachine.State.SILENCE_CHECK) {
                    handleSilenceBroken(sample, now)
                }
            }
        }

        driveMovingVigilance(now)

        // ─── Periodic ride-context snapshot ──────────────────────────────────
        if (calibLogger != null && calibLogger.isEnabled &&
            (now - lastPeriodicLogMs) > PERIODIC_LOG_INTERVAL_MS) {
            lastPeriodicLogMs = now
            val boostLeft = ((postImpactBoostUntil - now).coerceAtLeast(0L)) / 1000L
            val gBoost = gradeBoost(currentGrade)
            calibLogger.log(CalibrationLogger.Event.PERIODIC) {
                "state=${stateMachine.state},speed=%.1f,accel_dev=%.2f,gyro=%.2f,grade=%.1f,cadence=%.0f,noise=%.2f,profile=$currentRoutingPreference,preset=${config.crashSensitivity},thr=%.1f,pthr=%.1f,eff_pthr=%.1f,grade_boost=%.0f,min_spd=${config.minSpeedForCrashKmh},gps_stale=$gpsCurrentlyStale,boost_s_left=$boostLeft".formatUs(
                    currentSpeedKmh, abs(sample.rawMagnitude - GRAVITY), sample.gyroMag,
                    currentGrade, currentCadence, sensorReader.accelStdDev(),
                    cachedSmoothedThr, cachedPeakThr, cachedEffectivePeakThr, gBoost
                )
            }
        }
    }

    // Strict `>` matches the SM entry comparator (see CrashStateMachine.handleMonitoring
    // and commit 08d8e91). With `>=` the IMPACT_SPEED_REJECTED audit log would fire at
    // exact-equality boundaries where the SM did not actually treat the sample as an impact.
    private fun sampleWouldImpact(sample: SensorSample): Boolean =
        sample.peakMagnitude > cachedEffectivePeakThr ||
        sample.smoothedMagnitude > cachedSmoothedThr

    // ─── Calibration log emission ────────────────────────────────────────────

    private fun logImpactEnter(sample: SensorSample, reason: String, boostActive: Boolean) {
        resetWindowAccumulators(seedSmoothed = sample.smoothedMagnitude,
                                seedSpeed = currentSpeedKmh,
                                seedDeviation = abs(sample.rawMagnitude - GRAVITY))
        Timber.d(">>> IMPACT detected! raw=%.1f smooth=%.1fm/s² (thr=%.1f eff_peak_thr=%.1f boost=%b) speed=%.1fkm/h",
            sample.rawMagnitude, sample.smoothedMagnitude, cachedSmoothedThr,
            cachedEffectivePeakThr, boostActive, currentSpeedKmh)
        calibLogger?.log(CalibrationLogger.Event.IMPACT_ENTER) {
            val bufStr = sensorReader.magnitudeBufferSnapshot().joinToString("|") { "%.1f".formatUs(it) }
            val gBoost = gradeBoost(currentGrade)
            val ref = stateMachine.preImpactReference
            "source=$reason,raw=%.1f,smooth=%.1f,thr=%.1f,pthr=%.1f,eff_pthr=%.1f,speed=%.1f,decel=%.1f,grade=%.1f,grade_boost=%.0f,cadence=%.0f,gyro=%.2f,buf=$bufStr,noise=%.2f,profile=$currentRoutingPreference,preset=${config.crashSensitivity},boost_active=$boostActive,ax=%.2f,ay=%.2f,az=%.2f,pre_valid=${ref.valid},pre_x=%.2f,pre_y=%.2f,pre_z=%.2f".formatUs(
                sample.rawMagnitude, sample.smoothedMagnitude, cachedSmoothedThr,
                cachedPeakThr, cachedEffectivePeakThr, currentSpeedKmh, lastDecelerationKmhPerS,
                currentGrade, gBoost, currentCadence, sample.gyroMag, sensorReader.accelStdDev(),
                sample.accelX, sample.accelY, sample.accelZ, ref.x, ref.y, ref.z
            )
        }
    }

    private fun logSilenceEnter(sample: SensorSample) {
        val deviation = abs(sample.rawMagnitude - GRAVITY)
        Timber.d(">>> SILENCE_CHECK started (deviation=%.2f gyro=%.2f speed=%.1fkm/h)",
            deviation, sample.gyroMag, currentSpeedKmh)
        calibLogger?.log(CalibrationLogger.Event.SILENCE_ENTER) {
            val ref = stateMachine.preImpactReference
            // via/entry_angle/entry_n (2.2.4): which gate let SILENCE_CHECK in. `onside_relax` is the
            // IMPACT on-side relaxation that ignores speed; its angle is the latch a later CRASH_OK
            // reports as pre_impact_angle, so a bogus latch at riding speed shows up here first.
            val via = if (stateMachine.lastSilenceEntryOnSideRelax) "onside_relax" else "speed_drop"
            "deviation=%.2f,gyro=%.2f,speed=%.1f,gps_stale=${lastGpsStaleState},gap_ms=${stateMachine.firstSilenceGapMs},pre_valid=${ref.valid},pre_x=%.2f,pre_y=%.2f,pre_z=%.2f,via=$via,entry_angle=%.1f,entry_n=${stateMachine.orientationSamples}".formatUs(
                deviation, sample.gyroMag, currentSpeedKmh, ref.x, ref.y, ref.z, stateMachine.lastOrientationAngleDeg)
        }
    }

    private fun logCrashConfirmed(sample: SensorSample) {
        val deviation = abs(sample.rawMagnitude - GRAVITY)
        val gpsStale = lastGpsStaleState
        val effectiveDevMax = if (gpsStale) GPS_STALE_DEVIATION_MAX else SILENCE_DEVIATION_MAX
        // Read the ACTUAL silence window that fired from the state machine
        // (not derived from constants). This correctly reflects the upright
        // 20s path vs the legacy 4.5s / GPS-stale 8s paths.
        val effectiveSilenceMs = stateMachine.lastConfirmedSilenceMs
        val silencePath = when (effectiveSilenceMs) {
            stateMachine.thresholds.silenceDurationUprightMs -> "UPRIGHT"
            stateMachine.thresholds.gpsStaleSilenceDurationMs -> "GPS_STALE"
            stateMachine.thresholds.silenceDurationMs -> "LEGACY"
            else -> "UNKNOWN"
        }
        Timber.d(">>> CRASH CONFIRMED (accel dev=%.2f speed=%.1fkm/h gyro=%.2f gpsStale=%b silence_ms=%d path=%s)",
            deviation, currentSpeedKmh, sample.gyroMag, gpsStale, effectiveSilenceMs, silencePath)
        val gapMs = stateMachine.lastConfirmedGapMs
        val angle = stateMachine.lastConfirmedAngleDeg
        val ref = stateMachine.preImpactReference
        val decidedBy = when {
            gapMs > stateMachine.thresholds.delayedStopGapMs -> "GAP"
            !ref.valid -> "UNKNOWN"
            angle < 0.0 -> "UNKNOWN"
            angle >= stateMachine.thresholds.uprightAngleThresholdDegrees -> "ORIENT_ONSIDE"
            else -> "ORIENT_UPRIGHT"
        }
        calibLogger?.log(CalibrationLogger.Event.CRASH_CONFIRMED) {
            // pre_x/y/z = pre-impact reference, sil_x/y/z = averaged silence orientation.
            // Logging both makes pre_impact_angle independently verifiable from the raw
            // geometry — the gap regime used to log only pre_impact_angle=-1.0 (see R6-F).
            "deviation=%.2f,speed=%.1f,confirm_spd_thr=${config.crashConfirmSpeedKmh},grade=%.1f,cadence=%.0f,gps_stale=$gpsStale,preset=${config.crashSensitivity},effective_dev_max=$effectiveDevMax,effective_silence_ms=$effectiveSilenceMs,silence_path=$silencePath,countdown_s=${config.countdownSeconds},gap_ms=$gapMs,pre_impact_angle=%.1f,pre_x=%.2f,pre_y=%.2f,pre_z=%.2f,sil_x=%.2f,sil_y=%.2f,sil_z=%.2f,gyro_peak=%.2f,decided_by=$decidedBy".formatUs(
                deviation, currentSpeedKmh, currentGrade, currentCadence, angle,
                ref.x, ref.y, ref.z,
                stateMachine.lastSilenceOrientX, stateMachine.lastSilenceOrientY, stateMachine.lastSilenceOrientZ,
                stateMachine.lastConfirmedPeakGyroRadS) +
                ridingAttitudeFields()
        }
    }

    /**
     * Shadow fields for the "tilted pre-reference" FP class: ride_dev = angle between the
     * silence orientation and the learned riding attitude (-1.0 = no baseline yet / no
     * silence vector), ride_n = references in the baseline, ride_x/y/z = the baseline.
     */
    private fun ridingAttitudeFields(): String {
        val b = ridingAttitude.baseline()
        val dev = ridingAttitude.deviationDeg(
            stateMachine.lastSilenceOrientX, stateMachine.lastSilenceOrientY, stateMachine.lastSilenceOrientZ, b)
        return ",ride_dev=%.1f,ride_n=${ridingAttitude.size},ride_x=%.2f,ride_y=%.2f,ride_z=%.2f".formatUs(
            dev, b?.x ?: Double.NaN, b?.y ?: Double.NaN, b?.z ?: Double.NaN)
    }

    private fun handleReturnToMonitoring(
        priorState: CrashStateMachine.State,
        sample: SensorSample,
        now: Long,
    ) {
        val deviation = abs(sample.rawMagnitude - GRAVITY)
        val windowMs = cachedWindowMs

        if (priorState == CrashStateMachine.State.IMPACT) {
            // IMPACT_TIMEOUT — never settled before window expired.
            val whyNoSilence = when {
                !speedReachedInWindow -> "SPEED"
                minDeviationInWindow > SILENCE_DEVIATION_MAX -> "ACCEL"
                gyroBlockedCnt > 0 -> "GYRO"
                else -> "UNKNOWN"
            }
            // Cluster detection on rolling TMO queue. CO1 — read-modify-write under the
            // deque monitor so a concurrent lifecycle-clear from Main can't tear the state.
            val tmoCount = synchronized(recentTmoTimestamps) {
                recentTmoTimestamps.addLast(now)
                while (recentTmoTimestamps.isNotEmpty() &&
                       now - recentTmoTimestamps.first() > CLUSTER_WINDOW_MS) {
                    recentTmoTimestamps.removeFirst()
                }
                recentTmoTimestamps.size
            }
            val isCluster = tmoCount >= CLUSTER_MIN_TMO
            val boostMs = if (isCluster) POST_CLUSTER_COOLDOWN_MS else POST_TMO_COOLDOWN_MS
            postImpactBoostUntil = now + boostMs
            // Force a threshold rebuild so the boost takes effect on the next sample.
            rebuildThresholds(boostActive = true)

            Timber.d("Impact window timeout (%dms) → false alarm, resetting", windowMs)
            // Coerce the "not yet set" sentinels: minSpeedInWindow / minDeviationInWindow
            // are seeded to Double.MAX_VALUE, and if the in-IMPACT accumulator never
            // lowered them that 300-digit value would land in the CSV. Log -1.0 as a
            // clean "not recorded" marker instead. Accumulator logic is unchanged.
            val minSpdLog = if (minSpeedInWindow == Double.MAX_VALUE) -1.0 else minSpeedInWindow
            val minDevLog = if (minDeviationInWindow == Double.MAX_VALUE) -1.0 else minDeviationInWindow
            calibLogger?.log(CalibrationLogger.Event.IMPACT_TIMEOUT) {
                "window_ms=$windowMs,speed=%.1f,gyro=%.2f,deviation=%.2f,grade=%.1f,cadence=%.0f,preset=${config.crashSensitivity},why_no_silence=$whyNoSilence,max_smooth=%.1f,min_spd=%.1f,min_dev=%.2f,boost_s=%.0f,cluster=$isCluster,pre_valid=${stateMachine.preImpactReference.valid}".formatUs(
                    currentSpeedKmh, sample.gyroMag, deviation,
                    currentGrade, currentCadence,
                    maxSmoothedInWindow, minSpdLog, minDevLog,
                    boostMs / 1000f, isCluster
                )
            }
            if (isCluster) {
                calibLogger?.log(CalibrationLogger.Event.TERRAIN_CLUSTER) {
                    // Use the snapshot taken under the lock above (tmoCount) rather than
                    // a fresh .size read that could be torn by a concurrent lifecycle clear.
                    "count=$tmoCount,window_s=${CLUSTER_WINDOW_MS / 1000},boost_s=${boostMs / 1000}"
                }
            }
            resetWindowAccumulators()
            schedulePostResetSnapshot("IMPACT_TMO")
        } else if (priorState == CrashStateMachine.State.SILENCE_CHECK) {
            // Two sub-paths:
            //   1. Cadence gate fired (rider pedalling > 20 RPM) — instant exit.
            //   2. Silence never achieved within doubled window — SILENCE_TIMEOUT.
            val isPedalling = cadenceDataReceived && currentCadence > CADENCE_QUIET_RPM
            if (isPedalling) {
                Timber.d("CADENCE gate: rider pedalling %.0f RPM during SILENCE_CHECK → not a crash, resetting",
                    currentCadence)
                calibLogger?.log(CalibrationLogger.Event.CADENCE_GATE) {
                    "cadence=%.0f,speed=%.1f,deviation=%.2f,grade=%.1f".formatUs(
                        currentCadence, currentSpeedKmh, deviation, currentGrade)
                }
            } else if (stateMachine.lastGapUprightVeto) {
                // R6-F: the 20 s silence WAS achieved — the confirm was vetoed on
                // upright orientation (benign delayed stop), NOT a timeout. The
                // GAP_UPRIGHT_VETO row was already emitted this tick; suppress the
                // misleading SILENCE_TIMEOUT but still snapshot 2 s later so the
                // calibration trail shows whether the bike stayed upright/still.
                Timber.d("GAP-regime upright veto → benign delayed stop, resetting")
                schedulePostResetSnapshot("GAP_VETO")
            } else {
                Timber.d("Silence never achieved → false alarm, resetting")
                calibLogger?.log(CalibrationLogger.Event.SILENCE_TIMEOUT) {
                    val effDev = if (lastGpsStaleState) GPS_STALE_DEVIATION_MAX else SILENCE_DEVIATION_MAX
                    "window_ms=$windowMs,deviation=%.2f,eff_max=$effDev,speed=%.1f,gps_stale=${lastGpsStaleState},preset=${config.crashSensitivity}".formatUs(
                        deviation, currentSpeedKmh)
                }
                schedulePostResetSnapshot("SIL_TMO")
            }
            resetWindowAccumulators()
        }
    }

    private fun handleMonitoringMisses(
        sample: SensorSample, impactDetected: Boolean, cooldownOk: Boolean, now: Long
    ) {
        if (!cooldownOk) return  // suppressed during cooldown, don't spam logs

        val minSpeed = config.minSpeedForCrashKmh
        val speedOk = minSpeed == 0 || currentSpeedKmh >= minSpeed
        when {
            // Crossed threshold but speed gate rejected.
            // NOT rate-limited, deliberately — see the note below.
            //
            // A 1/s throttle was tried and reverted. This branch is mutually exclusive with
            // HIGH_MAG_NORISING below (`impactDetected` vs `!impactDetected`), so a
            // supra-threshold magnitude recorded under the speed gate appears ONLY here, and
            // that peak is the row's entire evidentiary value — it is what justifies keeping
            // the speed gate at all (see the "picked up my parked bike" true-negative in
            // docs/calibration-annotations.md, peak 126.9 m/s²). A time-based throttle cannot
            // preserve it: an episode shorter than the interval emits its FIRST sample and
            // nothing else, and the peak is almost always in the tail. Every lossless variant
            // needs a deferred flush of the pending aggregate, which can only fire when the
            // NEXT episode starts — possibly in another ride, or never. Not worth the
            // machinery in the 50 Hz path for a burst that is bounded (~70 rows for the
            // longest episode on record) and only costs anything when the rider has opted
            // into calibration logging.
            impactDetected && !speedOk -> {
                calibLogger?.log(CalibrationLogger.Event.IMPACT_SPEED_REJECTED) {
                    "raw=%.1f,smooth=%.1f,thr=%.1f,speed=%.1f,min_speed=$minSpeed,preset=${config.crashSensitivity}".formatUs(
                        sample.rawMagnitude, sample.smoothedMagnitude, cachedSmoothedThr, currentSpeedKmh)
                }
            }
            // High magnitude under both thresholds — terrain noise distribution. Rate-limited 1/s.
            !impactDetected && sample.rawMagnitude > CalibrationLogger.HIGH_MAG_MIN -> {
                if ((now - lastHighMagLogMs) > CalibrationLogger.HIGH_MAG_INTERVAL_MS) {
                    lastHighMagLogMs = now
                    val gBoost = gradeBoost(currentGrade)
                    val boostActive = now < postImpactBoostUntil
                    calibLogger?.log(CalibrationLogger.Event.HIGH_MAG_NORISING) {
                        "raw=%.1f,smooth=%.1f,thr=%.1f,pthr=%.1f,eff_pthr=%.1f,speed=%.1f,gyro=%.2f,grade=%.1f,grade_boost=%.0f,preset=${config.crashSensitivity},boost=$boostActive".formatUs(
                            sample.rawMagnitude, sample.smoothedMagnitude, cachedSmoothedThr,
                            cachedPeakThr, cachedEffectivePeakThr, currentSpeedKmh, sample.gyroMag,
                            currentGrade, gBoost)
                    }
                }
            }
        }
    }

    private fun handleImpactGyroBlock(sample: SensorSample, now: Long) {
        val deviation = abs(sample.rawMagnitude - GRAVITY)
        if (deviation < SILENCE_DEVIATION_MAX &&
            sample.gyroMag >= GYRO_MOVING_MAX &&
            isSpeedDropConfirmed(now)) {
            gyroBlockedCnt++
            if ((now - lastGyroBlockedLogMs) > CalibrationLogger.GYRO_BLOCKED_INTERVAL_MS) {
                lastGyroBlockedLogMs = now
                calibLogger?.log(CalibrationLogger.Event.GYRO_BLOCKED) {
                    "gyro=%.2f,gyro_max=$GYRO_MOVING_MAX,deviation=%.2f,speed=%.1f".formatUs(
                        sample.gyroMag, deviation, currentSpeedKmh)
                }
            }
        }
    }

    private fun handleSilenceBroken(sample: SensorSample, now: Long) {
        val deviation = abs(sample.rawMagnitude - GRAVITY)
        val effDev = if (lastGpsStaleState) GPS_STALE_DEVIATION_MAX else SILENCE_DEVIATION_MAX
        if (deviation > effDev) {
            if (now - lastSilenceBrokenMs > CalibrationLogger.SILENCE_BROKEN_INTERVAL_MS) {
                lastSilenceBrokenMs = now
                calibLogger?.log(CalibrationLogger.Event.SILENCE_BROKEN) {
                    "deviation=%.2f,eff_max=$effDev,speed=%.1f,gps_stale=${lastGpsStaleState}".formatUs(
                        deviation, currentSpeedKmh)
                }
            }
        }
    }

    // ─── Threshold management ────────────────────────────────────────────────

    private fun smoothedThresholdFor(cfg: KSafeConfig): Double =
        if (cfg.crashSensitivity == CrashSensitivity.CUSTOM)
            cfg.customCrashThreshold.toDouble().coerceIn(20.0, 70.0)
        else
            impactThresholds[cfg.crashSensitivity] ?: 45.0

    private fun peakThresholdFor(cfg: KSafeConfig): Double =
        if (cfg.crashSensitivity == CrashSensitivity.CUSTOM)
            (cfg.customCrashThreshold.toDouble() * 1.3).coerceIn(25.0, 80.0)
        else
            peakImpactThresholds[cfg.crashSensitivity] ?: 60.0

    private fun gradeBoost(grade: Double): Double = when {
        grade < -10.0 -> 8.0
        grade < -7.0 -> 5.0
        grade < -4.0 -> 2.0
        else -> 0.0
    }

    private fun computeEffectivePeak(boostActive: Boolean): Double {
        val base = cachedPeakThr
        val withTmo = if (boostActive) base + POST_TMO_BOOST else base
        return withTmo + gradeBoost(currentGrade)
    }

    private fun rebuildThresholds(boostActive: Boolean) {
        cachedSmoothedThr = smoothedThresholdFor(config)
        cachedPeakThr     = peakThresholdFor(config)
        cachedWindowMs    = impactWindowMs[config.crashSensitivity] ?: 20_000L
        cachedEffectivePeakThr = computeEffectivePeak(boostActive)
        stateMachine.setThresholds(buildThresholds(config, effectivePeakThr = cachedEffectivePeakThr))
    }

    private fun buildThresholds(cfg: KSafeConfig, effectivePeakThr: Double): Thresholds {
        // Apply the crashMonitorOutsideRideAnySpeed override: when enabled the caller can
        // pass `cfg.copy(minSpeedForCrashKmh = 0)` directly, which is what KSafeExtension
        // already does in applyIdleMonitoring. We honour whatever cfg has at this point.
        return Thresholds(
            smoothedImpactThreshold = smoothedThresholdFor(cfg),
            peakImpactThreshold = effectivePeakThr,
            silenceDeviationMax = SILENCE_DEVIATION_MAX,
            silenceDurationMs = SILENCE_DURATION_MS,
            gyroMovingMax = GYRO_MOVING_MAX,
            gpsStaleSilenceDeviationMax = GPS_STALE_DEVIATION_MAX,
            gpsStaleSilenceDurationMs = GPS_STALE_SILENCE_DURATION_MS,
            impactWindowMs = impactWindowMs[cfg.crashSensitivity] ?: 20_000L,
            minTimeSinceImpactMs = MIN_TIME_SINCE_IMPACT_MS,
            minSpeedForCrashKmh = cfg.minSpeedForCrashKmh,
            crashConfirmSpeedKmh = cfg.crashConfirmSpeedKmh,
            coldStartGuardMs = COLD_START_GUARD_MS,
            gpsStaleThresholdMs = GPS_STALE_MS,
            cadenceQuietThresholdRpm = CADENCE_QUIET_RPM,
            cadenceStaleThresholdMs = CADENCE_STALE_MS,
            delayedStopGapMs = DELAYED_STOP_GAP_MS,
            silenceDurationUprightMs = SILENCE_DURATION_UPRIGHT_MS,
            uprightAngleThresholdDegrees = UPRIGHT_ANGLE_THRESHOLD_DEGREES,
            gapVetoUprightAngleDeg = GAP_VETO_UPRIGHT_ANGLE_DEG,
            promptVetoUprightAngleDeg = PROMPT_VETO_UPRIGHT_ANGLE_DEG,
            nonGapUprightVetoMaxGyroRadS = NON_GAP_UPRIGHT_VETO_MAX_GYRO_RAD_S,
            onSideRelaxationAngleDeg = ON_SIDE_RELAXATION_ANGLE_DEG,
            onSideRelaxationMaxSpeedKmh = ON_SIDE_RELAXATION_MAX_SPEED_KMH,
        )
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    private fun isGpsStale(now: Long): Boolean =
        speedLastChangeMs > 0 && (now - speedLastChangeMs) > GPS_STALE_MS

    // AUDIT 2026-06: intentional duplicate of CrashStateMachine.isSpeedDropConfirmed. This
    // facade copy feeds ONLY the calibration CSV accumulators (speedReachedInWindow / gyro-block
    // labels), never the live detection decision — the state machine owns that. The two may
    // differ by a tick on their independent speed snapshots, which is acceptable for an
    // approximate audit label. Not a bug; do not re-flag. (Only unify if calibration mislabels
    // start blocking threshold tuning.)
    private fun isSpeedDropConfirmed(now: Long): Boolean {
        if (!speedDataReceived && (now - startTime) < COLD_START_GUARD_MS) return false
        if (isGpsStale(now)) return true
        return config.crashConfirmSpeedKmh == 0 || currentSpeedKmh < config.crashConfirmSpeedKmh.toDouble()
    }

    private fun resetWindowAccumulators(
        seedSmoothed: Double = 0.0,
        seedSpeed: Double = Double.MAX_VALUE,
        seedDeviation: Double = Double.MAX_VALUE,
    ) {
        maxSmoothedInWindow  = seedSmoothed
        minSpeedInWindow     = seedSpeed
        minDeviationInWindow = seedDeviation
        gyroBlockedCnt       = 0
        speedReachedInWindow = false
    }

    private fun flushVigilanceTrace(cut: String) {
        vigilanceTrace.close()?.let { logVigilanceTrace(it, cut) }
    }

    private fun logVigilanceTrace(spd: String, cut: String?) {
        // open_ms: a trace flushed by a later stop/pause can be logged long after its ARM.
        val openMs = clock.monotonicMs() - vigilanceTrace.startedAtMs
        calibLogger?.log(CalibrationLogger.Event.VIGILANCE_TRACE) {
            "period_ms=1000,open_ms=$openMs,${if (cut != null) "cut=$cut," else ""}spd=$spd"
        }
    }

    /**
     * Advance the moving-vigilance window and its shadow probe by one step.
     *
     * Called from BOTH [onSensorSample] and [updateSpeed], because an armed window must not
     * depend on the accelerometer alone. [MovingVigilance.onTick] deliberately never consults
     * the accelerometer — it needs only speed and freshness — yet while the sensor path was its
     * only driver, a sensor/HAL stall with no ride-state transition (no `stop()`, no pause, so
     * none of the escalate-on-abandon paths fire) left the window armed forever: a confirmed
     * crash that never reached its countdown. Deferring the staleness verdict is what made that
     * reachable, since the old rule escalated on the arming tick itself when it was already stale.
     *
     * The SPEED stream is the independent second clock, and it is delivered on EVERY emission
     * (identical values are not filtered upstream), so it keeps driving the window even when the
     * GPS value is frozen — which is exactly when the verdict matters.
     *
     * Both callers run on the main looper (sensor callbacks are registered without a Handler, and
     * the extension scope is `Dispatchers.Main`), so this needs no synchronisation; a duplicated
     * step is harmless because every non-PENDING outcome disarms before returning.
     *
     * @param nowWall wall-clock now, for the freshness comparison and log payloads only. The
     *   window's own duration is measured on the monotonic clock inside this method.
     */
    private fun driveMovingVigilance(nowWall: Long) {
        val gpsCurrentlyStale = isGpsStale(nowWall)
        // ONE monotonic read per step, for the same reason the shadow deadline is read once into a
        // local below: two reads can straddle the deadline, so the window could stay PENDING while
        // the probe already fired, emitting a `would_be` computed from a different instant than the
        // real verdict — a spurious `real=ESCALATE / would_be=CLEAR`, which the doc says to read as
        // a bug signal. Sensor batching delivers samples back-to-back, so consecutive drives can be
        // microseconds apart and the straddle is not merely theoretical.
        val nowMono = clock.monotonicMs()
        vigilanceTrace.offer(nowMono, currentSpeedKmh)?.let { logVigilanceTrace(it, cut = null) }
        // ─── Moving vigilance window (post-confirm, mid-motion) ───────────────
        if (movingVigilance.isArmed) {
            // Require GENUINE speed freshness: the speed value must have changed recently,
            // not merely been emitted recently. The vigilance window is 4 s; GPS_STALE_MS is
            // 10 s — a GPS frozen at a non-zero value after a crash reads "not stale" for the
            // full 10 s but its value stops changing. Using speedLastChangeMs (change-gated,
            // NOT stamped on every emission) with a recency shorter than the vigilance window
            // catches a frozen-value GPS at the 4 s window end, where the staleness verdict is
            // now taken (FN bug Fix C; deferred to window end by the 2026-09-06 shadow verdict).
            val speedGenuinelyFresh = isSpeedFreshForVigilance(
                nowWall, gpsCurrentlyStale, speedLastChangeMs, stateMachine.thresholds.movingVigilanceSpeedFreshMs)
            when (movingVigilance.onTick(nowMono, currentSpeedKmh, speedGenuinelyFresh)) {
                MovingVigilance.Outcome.CLEAR -> calibLogger?.log(CalibrationLogger.Event.VIGILANCE_CLEAR) {
                    "speed=%.1f,window_ms=${stateMachine.thresholds.movingVigilanceWindowMs},spd_age_ms=${nowWall - speedLastChangeMs}".formatUs(currentSpeedKmh)
                }
                MovingVigilance.Outcome.ESCALATE -> {
                    calibLogger?.log(CalibrationLogger.Event.VIGILANCE_ESCALATE) {
                        // spd_age_ms separates the two escalate causes that `speed` alone
                        // cannot: below the floor (real collapse) vs a speed VALUE frozen
                        // past fresh_thr_ms while still riding (the 2026-07-25 FP class).
                        "speed=%.1f,gps_stale=$gpsCurrentlyStale,spd_age_ms=${nowWall - speedLastChangeMs}".formatUs(currentSpeedKmh)
                    }
                    confirmCrash(CrashSource.IMPACT_CONFIRMED, alreadyLogged = true)
                }
                MovingVigilance.Outcome.PENDING -> { /* keep watching */ }
            }
        }

        // ─── Vigilance shadow probe (diagnostic only — changes NO behaviour) ──
        // Fires once per ARM at arm+window, whether or not vigilance already resolved.
        //
        // `would_be` is the verdict of the PRE-2.2.3 rule — "escalate on the FIRST sample that is
        // below the floor OR not genuinely fresh" — modelled with two sticky latches because that
        // rule fired immediately and a mid-window dip or freeze that recovered still means it
        // would have escalated. Until 2.2.2 the probe modelled the deferred rule instead; that
        // rule now SHIPS, so the probe was comparing the rule against itself and could only ever
        // report agreement. Shadowing the replaced rule makes the interesting row possible again:
        // `real=CLEAR, would_be=ESCALATE` is one flip — an alert the old rule raised and this one
        // does not — i.e. the false-negative budget being spent. `real=ESCALATE, would_be=CLEAR`
        // is impossible by construction; if a sweep ever shows one, the probe and the rule have
        // drifted apart and one of them is wrong.
        //
        // Read the deadline ONCE into a local: `stop()` / manual pause clear it from the main
        // thread, and a clear landing between a `!= 0L` check and a `now >= field` comparison
        // would make the second read `0L` — and `now >= 0L` is always true, firing a premature
        // probe row for a window that never elapsed. That is the same phantom row the
        // stop()/pause clearing exists to prevent, just via a race instead of a leak.
        val shadowDeadlineMs = vigilanceShadowDeadlineMs
        if (shadowDeadlineMs != 0L) {
            if (currentSpeedKmh < stateMachine.thresholds.movingVigilanceSpeedKmh) {
                vigilanceShadowFloorBreach = true
            }
            // Recomputed here rather than reused from the vigilance block above: the probe
            // outlives an early ESCALATE that already disarmed the vigilance, so that block may
            // not have run for this sample.
            if (!isSpeedFreshForVigilance(
                    nowWall, gpsCurrentlyStale, speedLastChangeMs,
                    stateMachine.thresholds.movingVigilanceSpeedFreshMs)) {
                vigilanceShadowStaleSeen = true
            }
            if (nowMono >= shadowDeadlineMs) {
                val floorBreached = vigilanceShadowFloorBreach
                val staleSeen = vigilanceShadowStaleSeen
                vigilanceShadowDeadlineMs = 0L
                vigilanceShadowFloorBreach = false
                vigilanceShadowStaleSeen = false
                calibLogger?.log(CalibrationLogger.Event.VIGILANCE_SHADOW) {
                    val wouldBe = if (floorBreached || staleSeen) "ESCALATE" else "CLEAR"
                    "would_be=$wouldBe,rule=legacy_immediate,floor_breach=$floorBreached,stale_seen=$staleSeen,speed=%.1f,spd_age_ms=${nowWall - speedLastChangeMs},gps_stale=$gpsCurrentlyStale".formatUs(currentSpeedKmh)
                }
            }
        }
    }

    /**
     * Arm the owned window deadline. See [vigilanceDeadlineJob].
     *
     * Fires one drive shortly AFTER the window would elapse, so a driver-delivered close still
     * wins the race in the normal case and this only ever resolves a window both feeds
     * abandoned. Re-entrancy is safe: the drive runs on the same main-looper scope as the two
     * callback drivers, and `onTick` self-disarms, so a late timer over an already-resolved
     * window sees `!isArmed` and does nothing.
     */
    private fun armVigilanceDeadline(armMono: Long) {
        vigilanceDeadlineJob?.cancel()
        val windowMs = stateMachine.thresholds.movingVigilanceWindowMs
        vigilanceDeadlineJob = scope.launch {
            // Sleep the remaining window measured on the same monotonic clock the window uses,
            // so a wall-clock step cannot shorten or strand it. `delay` is itself monotonic;
            // the recompute only covers time already spent between arm and launch.
            val remaining = windowMs - (clock.monotonicMs() - armMono)
            if (remaining > 0) delay(remaining)
            delay(DEADLINE_GRACE_MS)
            if (movingVigilance.isArmed || vigilanceShadowDeadlineMs != 0L) {
                driveMovingVigilance(clock.nowMs())
            }
        }
    }

    private fun cancelVigilanceDeadline() {
        vigilanceDeadlineJob?.cancel()
        vigilanceDeadlineJob = null
    }

    private fun schedulePostResetSnapshot(cancelledBy: String) {
        if (calibLogger == null || !calibLogger.isEnabled) return
        scope.launch {
            delay(2_000L)
            calibLogger.log(CalibrationLogger.Event.POST_RESET_SNAP) {
                "cancelled_by=$cancelledBy,speed=%.1f,gyro=%.2f,state=${stateMachine.state},gps_stale=${isGpsStale(clock.nowMs())}".formatUs(
                    currentSpeedKmh, sensorReader.lastGyroMag)
            }
        }
    }

    /**
     * True when an IMPACT confirm's settled silence orientation was sampled IN MOTION
     * (‖sil‖ well below gravity) → the on-side angle is untrustworthy → divert to vigilance.
     * NaN (too few orientation samples) → cannot assess → NOT diverted (confirm as today).
     */
    private fun confirmReadInMotion(): Boolean {
        val x = stateMachine.lastSilenceOrientX
        val y = stateMachine.lastSilenceOrientY
        val z = stateMachine.lastSilenceOrientZ
        if (x.isNaN() || y.isNaN() || z.isNaN()) return false
        val mag = kotlin.math.sqrt(x * x + y * y + z * z)
        return mag < stateMachine.thresholds.onSideTrustMinAccel
    }

    /**
     * Single exit for every confirmation path. Applies cooldown and updates [lastCrashTime].
     *
     * [alreadyLogged] indicates whether the caller already emitted a rich CRASH_CONFIRMED
     * row via [logCrashConfirmed]. The IMPACT_CONFIRMED path does, so we MUST NOT emit a
     * second CRASH_CONFIRMED here (downstream consumers count rows). The SPEED_DROP path
     * does not — it routes straight here, so we emit the canonical row from this gate.
     *
     * Cooldown-suppressed events are emitted under CRASH_GATE_SUPPRESSED so the
     * calibration log captures the "would-confirm-but-cooldown" event distinctly
     * without inflating confirmed-crash counts.
     */
    private fun confirmCrash(source: CrashSource, alreadyLogged: Boolean = false) {
        // D2 — cooldown stamps + reads use monotonic time so NTP / date changes
        // can't shift the gate (see [Thresholds]-side comment in onSensorSample).
        val now = clock.monotonicMs()
        if ((now - lastCrashTime) <= crashCooldownMs) {
            Timber.d("Confirm $source suppressed — within cooldown window")
            calibLogger?.log(CalibrationLogger.Event.CRASH_GATE_SUPPRESSED) {
                "source=$source,suppressed_by=cooldown,since_last_ms=${now - lastCrashTime}"
            }
            return
        }
        lastCrashTime = now
        if (!alreadyLogged) {
            calibLogger?.log(CalibrationLogger.Event.CRASH_CONFIRMED) { "source=$source" }
        }
        scope.launch { onCrashDetected() }
    }
}
