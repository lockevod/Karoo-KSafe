package com.enderthor.kSafe.extension.managers

import android.content.Context
import com.enderthor.kSafe.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

/**
 * Lightweight calibration logger for KSafe crash detection.
 *
 * Design goals:
 *  - **Zero overhead when disabled**: all log calls use an inline lambda idiom so no strings
 *    are ever allocated when [isEnabled] is false.
 *  - **No UI-thread or sensor-thread blocking**: the buffer is an in-memory ArrayDeque
 *    protected by a lightweight `synchronized`. Disk I/O is entirely async (flush coroutine).
 *  - **Append+clear buffer**: every 60 s the buffer is appended to disk and cleared so memory
 *    stays bounded while the file grows with the full session history.
 *  - **CSV output**: easy to open in Excel / Google Sheets for analysis.
 *
 * ## Enabling / disabling
 * Call [enable] when `calibrationLoggingEnabled` turns on in config; call [disable] when it turns off.
 * On [enable] the previous CSV file is deleted and a fresh header is written.
 * On [disable] the remaining buffer is flushed to disk.
 *
 * ## Getting data to the developer
 * The file is sent automatically via a hardcoded Telegram bot when logging is disabled
 * or when a ride ends. The full path is also available via ADB:
 *   adb pull /sdcard/Android/data/<pkg>/files/ksafe_calibration.csv
 */
class CalibrationLogger(
    private val context: Context,
    private val scope: CoroutineScope,
    private val configurationManager: ConfigurationManager
) {

    // ─── Event catalogue ─────────────────────────────────────────────────────

    enum class Event(val tag: String) {
        /** High magnitude in MONITORING that did NOT trigger (terrain noise distribution data). */
        HIGH_MAG_NORISING("HIGH_MAG"),
        /** Impact detected (dual gate) but speed was below minSpeedForCrash — gate rejected it. */
        IMPACT_SPEED_REJECTED("SPD_REJECT"),
        /** Entered IMPACT state — smooth or peak detector fired. */
        IMPACT_ENTER("IMPACT_IN"),
        /** IMPACT window expired without settling → false alarm. */
        IMPACT_TIMEOUT("IMPACT_TMO"),
        /**
         * Inside IMPACT state: accel was quiet AND speed dropped, but gyro was too high
         * (lastGyroMag ≥ GYRO_MOVING_MAX) so the SILENCE_CHECK transition was blocked.
         * Key for calibrating GYRO_MOVING_MAX: if this fires on real crashes the threshold is too strict.
         * Rate-limited to 1/s to avoid flooding the buffer on continuous active movement.
         */
        GYRO_BLOCKED("GYRO_BLK"),
        /** Entered SILENCE_CHECK. */
        SILENCE_ENTER("SIL_IN"),
        /** Stillness condition broken inside SILENCE_CHECK — timer reset. */
        SILENCE_BROKEN("SIL_BRK"),
        /** Fired once at the moment an emergency countdown is triggered, for ANY
         *  reason (crash detection, manual SOS tap, check-in expiry, medical or
         *  wellness escalation). Use this to distinguish in the CSV whether an
         *  alarm came from crash detection vs another source — without it, the
         *  calibration log only records CRASH_CANCELLED / MEDICAL_CANCELLED and
         *  the developer cannot tell what triggered the alarm in the first
         *  place when a user reports "my alarm fired N times". */
        EMERGENCY_TRIGGERED("EMERG_TRIG"),
        /** Crash confirmed — full pipeline completed. */
        CRASH_CONFIRMED("CRASH_OK"),
        /**
         * Confirmation arrived at the cooldown gate but was suppressed because the
         * previous CRASH_CONFIRMED is still inside the cooldown window. Distinct from
         * CRASH_CONFIRMED so consumers counting confirmed-crash rows are not inflated.
         */
        CRASH_GATE_SUPPRESSED("CRASH_SUPPRESSED"),
        /**
         * User cancelled the crash countdown — this is a CONFIRMED FALSE POSITIVE.
         * Pairing with the preceding CRASH_OK row identifies exactly which detections were wrong.
         * how_long_ms: time between CRASH_OK and user tap — near-zero means obvious false alarm.
         */
        CRASH_CANCELLED("CRASH_NO"),
        /**
         * Upright-orientation veto of a confirm (R6-F gap regime / R6-G prompt regime).
         * Fires INSTEAD of CRASH_OK when a stop reached the confirm gate but the
         * silence-window orientation showed the bike within the upright cone
         * (`0 ≤ angle < veto cone` — NOT the 45° uprightAngleThresholdDegrees) → benign
         * stop, not a crash. The cone depends on the regime: `gapVetoUprightAngleDeg`
         * (37°) for GAP (delayed stop, `gap_ms > delayedStopGapMs` — rider rode on, so
         * lenient) vs the stricter `promptVetoUprightAngleDeg` (15°) for PROMPT (prompt
         * stop, more crash-like). The `veto_thr` payload field records the cone actually
         * in force for that row's regime. Counting these
         * vs CRASH_OK measures how often the veto
         * avoids an FP; a `MANUAL_SOS` shortly after a GAP_VETO would flag the rare FN
         * (real crash that left the bike upright). The gap value is recoverable from the
         * preceding SIL_IN / IMPACT_IN rows.
         */
        GAP_UPRIGHT_VETO("GAP_VETO"),
        /**
         * An on-side latch reached the confirm gate (speed dropped) but the mean per-sample silence
         * angle was below the 45° on-side threshold → demoted to the upright 20 s window (no confirm yet).
         * `latched` = angle that would have confirmed, `live` = mean per-sample angle now. A real fall
         * that stays on its side never logs this; a `MANUAL_SOS` shortly after one would flag an FN.
         */
        ONSIDE_DEMOTE("ONSIDE_DEMOTE"),
        /** On-side confirm diverted into moving vigilance (angle read mid-motion). */
        VIGILANCE_ARM("VIGIL_ARM"),
        /** Moving vigilance silent-cleared a suspect confirm (sustained riding speed). */
        VIGILANCE_CLEAR("VIGIL_CLEAR"),
        /** Moving vigilance escalated to the emergency countdown (speed collapse / stale GPS). */
        VIGILANCE_ESCALATE("VIGIL_ESCALATE"),
        /**
         * Diagnostic-only shadow evaluation of the vigilance window, emitted once per
         * VIGIL_ARM at `arm + movingVigilanceWindowMs` **whatever the real outcome was**.
         * It changes no behaviour; it exists to answer the one question the ARM/CLEAR/
         * ESCALATE rows cannot: when vigilance escalated EARLY on a stale speed value
         * (2026-07-25 sweep: escalates at 0.0 / 0.2 s), would a fresh speed sample have
         * arrived before the 4 s window elapsed? `would_be=CLEAR` means yes — deferring
         * the staleness verdict to window end would have suppressed that FP; `ESCALATE`
         * means the speed value really was frozen and the early exit cost nothing.
         */
        VIGILANCE_SHADOW("VIGIL_SHADOW"),
        /**
         * Diagnostic-only (2.2.4): speed at 1 Hz from VIGIL_ARM for the 4 s window plus 30 s
         * after, `spd=20.6|14.2|-|5.7` (`-` = no sample that second). Emitted once per ARM,
         * whatever the outcome; `cut=` names the reason when it ends early (re-arm, ride
         * stop, pause, session restart) and `open_ms=` is the time since its ARM. Exists to tell a rider who braked and rode on
         * (MTB descents, 2026-10-02 sweep) from a bike that stopped and stayed stopped.
         */
        VIGILANCE_TRACE("VIGIL_TRACE"),
        /**
         * SILENCE_CHECK timed out — device entered the silence phase but never achieved
         * uninterrupted stillness within the double-window period → false alarm at stage 3.
         * Distinct from IMPACT_TMO (which fires before entering SILENCE_CHECK at all).
         */
        SILENCE_TIMEOUT("SIL_TMO"),
        /**
         * Snapshot of sensor state taken 2 seconds after any internal pipeline reset
         * (IMPACT_TMO or SIL_TMO). Captures whether the device went still shortly after the
         * cancel — if speed=0 and deviation is low here, the cancelled event was likely a real crash.
         * This is the key datapoint for identifying false negatives caused by auto-cancellation.
         */
        POST_RESET_SNAP("RST_SNAP"),
        /** Speed-drop monitor evaluated (every 30 s, only when timer is active). */
        SPEEDDROP_EVAL("SPDRP_EVAL"),
        /** Speed-drop watchdog opened a zero-speed window. Payload includes the trigger
         *  speed and whether GPS was stale — used to tune SPEED_DROP_WINDOW_KMH from
         *  real-world telemetry once we have a body of logs. */
        SPEEDDROP_WIN_START("SPDRP_WSTART"),
        /** Speed-drop watchdog closed its zero-speed window. `reason` distinguishes
         *  speed_recovered (FP avoided — rider sped back up) from confirmed (fire) and
         *  paused (manual / auto pause). `max_speed_kmh` is the peak seen inside the
         *  window — critical for telling "near-threshold GPS jitter" apart from
         *  "real hike-a-bike at 3+ km/h". */
        SPEEDDROP_WIN_CLOSE("SPDRP_WCLOSE"),
        /** GPS stale condition detected (informational marker). */
        GPS_STALE("GPS_STALE"),
        /**
         * Rough-terrain cluster detected: ≥ [CLUSTER_MIN_TMO] IMPACT_TMO events within
         * [CLUSTER_WINDOW_MS]. The longer peak-threshold boost is now active.
         * Key for calibration: confirms the rider is on consistently rough terrain
         * (cobblestones, gravel, badly paved descent) rather than isolated bumps.
         */
        TERRAIN_CLUSTER("TERRAIN_CLUST"),
        /**
         * Cadence gate fired during SILENCE_CHECK: rider was actively pedaling (cadence > 20 RPM)
         * while the crash confirmation phase was running → immediate false alarm exit.
         * This is a near-certain false positive identifier: a real crash victim doesn't pedal.
         * Key for calibration: if this fires it was definitely not a crash.
         */
        CADENCE_GATE("CAD_GATE"),
        /**
         * Cadence gate WOULD have fired (rider's cadence value passed every freshness
         * check including the freshness-by-change cross-check) BUT was suppressed
         * because the live SILENCE_CHECK orientation evidence shows the device is
         * decisively non-upright (angle ≥ uprightAngleThresholdDegrees). A bike on
         * its side cannot be pedalled at any RPM — the "fresh" cadence is therefore
         * phantom (SDK echoing pre-crash value, or impact-induced spurious rev).
         *
         * Diagnostic only; the state machine stays in SILENCE_CHECK and lets the
         * accel/orientation gates decide. Frequency in the wild: rare — fires only
         * after an IMPACT_IN that went via the onSideRelaxed path (≥25 IMPACT-phase
         * samples on-side at ≥60°) or after enough SILENCE_CHECK samples to latch
         * the angle. If this fires AND the same event later confirms via CRASH_OK,
         * the suppression saved a real crash from a stale-cadence FN. If it fires
         * AND the event later cancels (CRASH_NO), the suppression converted a
         * borderline CAD_GATE FP into an angle-classified FP — same outcome, more
         * cycles burned. Net expected value strongly positive.
         */
        CADENCE_GATE_SUPPRESSED("CAD_GATE_SUPPRESSED"),
        /** Periodic ride-context snapshot — speed, accel deviation, gyro, state (every 2 min). */
        PERIODIC("PERIODIC"),
        /** Marker written when logging is enabled — anchor for elapsed_s calculations. */
        LOGGER_START("LOG_START"),
        // ─── Medical / wellness detectors (added 2026-05) ────────────────────
        /** HR-flatline fired (bpm < HR_FLATLINE_MAX_BPM sustained for HR_FLATLINE_DURATION_SEC). */
        HR_FLATLINE("HR_FLAT"),
        /** HR-collapse fired (≥ HR_COLLAPSE_DROP_FRACTION drop within HR_COLLAPSE_WINDOW_SEC vs 5-min average). */
        HR_COLLAPSE("HR_COLLAPSE"),
        /** Periodic HR snapshot every 2 min, correlable by timestamp with PERIODIC. */
        HR_PERIODIC("HR_PERIODIC"),
        /** HR sensor went stale (no update for HR_STALE_MS) — once per fresh→stale transition. */
        HR_STALE("HR_STALE"),
        /** User cancelled a medical episode countdown (false-positive marker). */
        MEDICAL_CANCELLED("MED_NO"),
        /** User cancelled an incident countdown that isn't crash- or medical-class — covers
         *  manual SOS, wellness (critical-HR / decoupling / high-HR), check-in expiry, and
         *  speed-drop. The CSV `subkind` field identifies which one (`reason.name`). Lets
         *  post-incident analysis cross-check false-positive rates across all six emergency
         *  reasons, not just CRASH/MEDICAL — a rider report "wellness alert fires too often"
         *  can now be quantified from the calibration trail. */
        INCIDENT_CANCELLED("INC_NO"),
        /** Wellness monitor fired (sustained high HR over user-configured threshold). */
        WELLNESS_FIRED("WLNS_HR"),
        /** Generic WARNING-level incident dispatched by EmergencyManager.handleIncident. */
        INCIDENT_WARNING("WARN"),
        /** Generic SILENT-level incident dispatched by EmergencyManager.handleIncident. */
        INCIDENT_SILENT("SILENT"),
        /** Incident from medical/wellness/SOS arrived while another emergency was already
         *  in progress and was dropped. Captures the lost event in the calibration trail so
         *  post-incident audit can correlate co-occurring detectors. */
        INCIDENT_SUPPRESSED("INC_SUPP"),
        /** Outbound emergency alert delivery failed across every retry cycle (no coverage,
         *  blank/expired credentials, provider down). The rider-facing fallback InRideAlert
         *  fires alongside this row. Critical for post-incident audit when contacts report
         *  they never received an alert. Payload carries `cause=` ([com.enderthor.kSafe.extension.FailureCause]):
         *  NO_CREDENTIALS/NO_CONFIG = fail-fast misconfiguration (row ~1 s after countdown);
         *  TIMEOUT/EXHAUSTED = genuine retry exhaustion (~30 min later). */
        ALERT_DELIVERY_FAILED("ALERT_FAIL"),
        /** Outbound emergency alert reached at least one but NOT every eligible contact
         *  (e.g. 1 of 3 — a contact in a coverage gap or with an expired key). The amber
         *  rider-facing partial-delivery notice fires alongside this row. Logged for the same
         *  post-incident audit reason as [ALERT_DELIVERY_FAILED]: a contact reporting they
         *  never received an alert must be correlatable even when others did. */
        ALERT_DELIVERY_PARTIAL("ALERT_PARTIAL"),
        /** Outbound emergency alert reached every eligible contact. Payload: provider, reason,
         *  delivered/total and `send_ms` (ms, dispatch → success; ≥ 60 000 means at least one retry backoff).
         *  Without it "no ALERT_FAIL" was the only evidence of delivery, which could not tell a
         *  delivered alert from one cancelled or silently dropped (2026-11-06 sweep, dea8f7). */
        ALERT_DELIVERED("ALERT_OK"),
        /** A CHECKIN_EXPIRED countdown was dropped because the ride paused
         *  ([EmergencyManager.cancelCheckinEmergencyOnPause]) — no alert is sent and the rider
         *  did not press Cancel, so this is not an INC_NO. Payload: how_long_ms, subkind, auto. */
        CHECKIN_CANCELLED_BY_PAUSE("INC_PAUSE"),
        /** Ride started while the SELECTED messaging provider's credentials are incomplete
         *  (local check — missing phone/key/token/topic/chat id), so no alert could ever be
         *  sent. The rider-facing ride-start InRideAlert fires alongside. Payload: provider +
         *  the missing-field reason. Catches the silent-misconfig class (session 327846_40d50a,
         *  2026-06-07) where an emergency fired but the alert fast-failed on NO_CREDENTIALS. */
        PROVIDER_NOT_READY("PROVIDER_NOT_READY"),
        /** Ride started while the SELECTED provider is configured but has had NO successful send in
         *  > 30 days (credentials may have rotted). The rider-facing "please re-test" InRideAlert
         *  fires alongside. Payload: provider + days_since. */
        PROVIDER_STALE("PROVIDER_STALE"),
        /** Ride started with the Karoo muted and no working buzzer bypass: emergency beeps
         *  would be silent. The rider-facing InRideAlert fires alongside. Payload: buzzer_setting. */
        EMERGENCY_SILENT("EMERGENCY_SILENT"),
        // ─── Fueling tracker (added 2026-05) ─────────────────────────────────
        /**
         * Snapshot of the carb tracker config at session start. Lets a reader of the CSV
         * correlate observed behaviour with the exact config in effect for this ride
         * (base target, alert toggles + thresholds, selected beep pattern) without
         * having to cross-reference a separately exported config JSON.
         */
        FUELING_CARB_START("CARB_START"),
        /** User logged a carb intake via tap or BonusAction. */
        FUELING_CARB_LOGGED("CARB_LOG"),
        /** User reversed the previous carb log by tapping the same slot during its
         *  on-screen undo window. Payload's `grams` value is the (negative) reversal so
         *  a downstream sum still nets out; distinct tag from CARB_LOG so per-event
         *  counters don't double-count the rider's intake. */
        FUELING_CARB_UNDONE("CARB_UNDO"),
        /** Carb tracker fired an alert (deficit or time-interval). */
        FUELING_CARB_FIRED("CARB_FIRE"),
        /** Periodic 2-minute snapshot of carb tracker state, correlable with PERIODIC by timestamp. */
        FUELING_CARB_PERIODIC("CARB_PERIODIC"),
        /** Snapshot of hydration tracker config at session start — see [FUELING_CARB_START]. */
        FUELING_HYDRATION_START("HYD_START"),
        /** User logged a hydration intake via tap or BonusAction. */
        FUELING_HYDRATION_LOGGED("HYD_LOG"),
        /** User reversed the previous hydration log — same contract as [FUELING_CARB_UNDONE]. */
        FUELING_HYDRATION_UNDONE("HYD_UNDO"),
        /** Hydration tracker fired an alert (deficit or time-interval). */
        FUELING_HYDRATION_FIRED("HYD_FIRE"),
        /** Periodic 2-minute snapshot of hydration tracker state. */
        FUELING_HYDRATION_PERIODIC("HYD_PERIODIC"),
        /** SHADOW over-drink verdict: logged excess reached a new 500 ml level. Never alerts. */
        FUELING_HYDRATION_OVER_SHADOW("HYD_OVER_SHADOW"),
        /** Pacing (shadow/beta): route load or change — length, reversed, climb source, Karoo vs own climbs. */
        PACE_ROUTE("PACE_ROUTE"),
        /** Pacing: route position every 60 s — distance, trusted flag + reason. */
        PACE_POS("PACE_POS"),
        /** Pacing: advisor state entry/exit with all inputs, would_alert and suppressed_by. */
        PACE_ADV("PACE_ADV"),
        /** Pacing: climb block start/end — predicted vs actual arrival, W′ min, mean power, drift. */
        PACE_CLIMB("PACE_CLIMB"),
        /** Pacing: ride-end summary — projected vs actual kJ/kg, kJ/kg at first drift > 5 %. */
        PACE_END("PACE_END"),
        /** Pacing: fuel hint evaluation inside a fuel window. */
        PACE_FUEL("PACE_FUEL"),
        /** Pacing: partial ride-state reset on a mid-ride FTP / weight / bike-kind change. */
        PACE_RESET("PACE_RESET"),
        /** Pacing: shadow evaluation (re)started — reason=fresh (new ride), resume (same ride), restart (process restart mid-ride). */
        PACE_START("PACE_START"),
        /** Pacing: stopped mid-ride (master / logging off, service destroyed); ride state kept, no PACE_END. */
        PACE_STOP("PACE_STOP"),
        /** Pacing: steep ramps and descents (negative grades) found on route load (phase=route) and each lookahead warning (phase=warn). */
        PACE_WALL("PACE_WALL"),
        /** Ride-end Last-ride record: final totals + whether the ride can be calibrated
         *  (`blocker=` none / NO_RIDE_TIME / TOO_SHORT / LOW_COVERAGE). The last HYD_PERIODIC
         *  can be up to 2 min stale; this is the value the calibration actually judges. */
        FUELING_HYDRATION_END("HYD_END"),
        /** Weigh-in calibration attempt from the settings UI: accepted (ratio, new multiplier)
         *  or rejected (reason). Lands in whichever session is logging when it happens. */
        FUELING_HYDRATION_CALIB("HYD_CALIB"),
        /**
         * A TIME-grid fueling reminder was due but swallowed by the quiet window
         * (`FuelingAlertScheduler.suppressedByRecentAlert`) — a deficit alert had
         * fired less than `QUIET_WINDOW_MS` earlier. Deliberately NOT logged as
         * `*_FIRED`: nothing beeped, and a consumer counting fires must not be
         * inflated (same reasoning as [CRASH_GATE_SUPPRESSED] vs [CRASH_CONFIRMED]).
         * Payload carries `kind=` (carb/hyd) and `since_deficit_ms=`, which is the
         * whole point of the row: the 3-min window was picked from three field
         * samples, and only these rows say whether it is the right number.
         * Since 2.2.4 also emitted (no `since_deficit_ms`) with `reason=deficit_wins` when
         * a deficit alert fires at its own time and consumes a due time tick — same tick, or
         * a tick `FuelingAlertScheduler.resolveTick` held because that deficit was imminent —
         * and with `reason=logged_after_tick` when a held/late tick is dropped because the
         * rider logged after its grid point.
         */
        FUELING_ALERT_QUIETED("FUEL_QUIET"),
        // ─── FIT export (added 2026-05) ──────────────────────────────────────
        /**
         * Karoo invoked `startFit` — the FIT developer-field writer is now active. Lists
         * the developer-field numbers in use so a reader can confirm which streams a given
         * ride actually contains (useful when a rider says "I don't see field X in Strava").
         */
        FIT_WRITER_START("FIT_START"),
        /** `startFit`'s coroutine was cancelled — FIT writes ended for this ride. */
        FIT_WRITER_STOP("FIT_STOP"),
        /** Marker written when logging is disabled — session end boundary. */
        LOG_END("LOG_END"),
    }

    companion object {
        /** Maximum entries kept in the in-memory buffer between flushes. */
        const val MAX_BUFFER = 500
        /** A successful flush within this window means the flush coroutine is alive.
         *  Set to 3 × FLUSH_INTERVAL_MS so a single missed flush (e.g. transient IO
         *  hiccup) doesn't trip a restart — only a genuinely dead flush job does. */
        const val HEALTH_STALE_THRESHOLD_MS = 180_000L
        /** Flush in-memory buffer to disk every 60 seconds. */
        const val FLUSH_INTERVAL_MS = 60_000L
        /** Output CSV file name, written to the app's external files dir. */
        const val FILE_NAME = "ksafe_calibration.csv"
        /** Renamed previous-session file kept around when [enable] is called over an
         *  existing file with content (e.g. extension restarted after a crash before
         *  the previous session's auto-send fired). The rider can still send it from
         *  the Settings UI; it is overwritten each enable() so only the MOST RECENT
         *  un-sent session is preserved — older ones beyond that are lost. */
        const val PREVIOUS_FILE_NAME = "ksafe_calibration_previous.csv"
        const val HEADER = "timestamp_ms,elapsed_s,event,data"
        /** Minimum raw accel magnitude (m/s²) to bother logging HIGH_MAG events. ~2.2g above gravity. */
        const val HIGH_MAG_MIN = 22f
        /** Rate-limit HIGH_MAG_NORISING logs so max 1 per second on the sensor thread. */
        const val HIGH_MAG_INTERVAL_MS = 1_000L
        /** Rate-limit SILENCE_BROKEN logs: at most once per 2 seconds. */
        const val SILENCE_BROKEN_INTERVAL_MS = 2_000L
        /** Rate-limit GYRO_BLOCKED logs: at most once per 1 second. */
        const val GYRO_BLOCKED_INTERVAL_MS = 1_000L
        /** Rate-limit CAD_GATE_SUPPRESSED logs: at most once per 1 second. The
         *  state machine raises `lastCadenceGateSuppressed` on every sample it
         *  stays on-side, so at 50 Hz a single ~1–2 s on-side silence window
         *  emitted 170–260 rows (≈ half a periodic-upload chunk), diluting real
         *  signal and risking eviction of a genuine CRASH_OK from a downloadable
         *  window. The first sample of an episode still logs (the throttle clock
         *  starts stale), so the suppression context is preserved. */
        const val CAD_GATE_SUPPRESSED_INTERVAL_MS = 1_000L

        /**
         * Device model sanitised for filesystem / Telegram filename use.
         * E.g. "Karoo 3" → "Karoo-3", "karoo2mini" → "karoo2mini". Max 20 chars.
         * Computed once via lazy — the hardware model never changes at runtime.
         */
        val DEVICE_LABEL: String by lazy {
            android.os.Build.MODEL.trim()
                .replace(' ', '-')
                .replace(Regex("[^A-Za-z0-9._-]"), "")
                .take(20)
                .ifEmpty { "device" }
        }
    }

    // ─── State ───────────────────────────────────────────────────────────────

    @Volatile var isEnabled = false
        private set

    /**
     * Random 6-character hex session ID generated fresh on each [enable] call.
     *
     * Purpose: distinguish logs from different sessions (and users) in the developer's
     * Telegram inbox. When multiple users send logs simultaneously, each file arrives
     * with a unique ID in the filename and caption — easy to correlate with a specific ride.
     *
     * Privacy: the ID is randomly generated from the lower bits of the system clock at
     * the moment logging is enabled. It does NOT encode the time, date, ride start, or
     * any device identifier. It is purely a session-discriminator with no personal data.
     */
    var sessionId: String = "000000"
        private set

    /**
     * Persistent 6-character hex install ID — see ConfigurationManager.getOrCreateInstallId().
     * Loaded once on first access via the configurationManager dependency.
     * Stable across rides, app restarts, and config resets.
     *
     * Privacy: opaque random identifier with no personal data.
     *
     * runBlocking on Dispatchers.IO is safe here because:
     *  - the lazy is accessed once at startup (or first enable())
     *  - it runs on a background dispatcher so it cannot block Main or the sensor thread
     *  - it completes in microseconds after the first call (DataStore already cached in memory)
     */
    val installId: String by lazy {
        runBlocking(Dispatchers.IO) {
            configurationManager.getOrCreateInstallId()
        }
    }

    /**
     * Telegram-safe filename for the current session's CSV.
     * Format: `ksafe_v{version}_{installId}_{sessionId}_{deviceLabel}.csv`
     * E.g. `ksafe_v2.0.0_a3f9c2_b4e8d1_Karoo-3.csv`
     *
     * installId is stable per install (groups logs from the same user across
     * rides). sessionId is fresh per enable() call (distinguishes individual
     * rides). deviceLabel is the sanitised hardware model.
     */
    val fileNameForSession: String
        get() = "ksafe_v${BuildConfig.VERSION_NAME}_${installId}_${sessionId}_${DEVICE_LABEL}.csv"

    /** Monotonic count of calibration-log chunks successfully uploaded in THIS
     *  session, driving [chunkFileName] so each chunk lands under a unique,
     *  lexically-sortable Telegram filename. Incremented by
     *  [truncateAfterSuccessfulSend] (called once per successful chunk).
     *  In-memory only: a process restart resets it, but a restart also begins a
     *  fresh session with a new [sessionId], so post-restart numbering cannot
     *  collide with the pre-restart files. */
    @Volatile
    private var uploadedChunkCount: Int = 0
    /** Read-only view of [uploadedChunkCount] for the send loop to name the next chunk. */
    val uploadedChunks: Int get() = uploadedChunkCount

    /** Same scheme for the recovered previous-session drain — see [uploadedChunks]. */
    @Volatile
    private var uploadedPreviousChunkCount: Int = 0
    val uploadedPreviousChunks: Int get() = uploadedPreviousChunkCount

    /**
     * Per-chunk Telegram filename. Every uploaded chunk gets a distinct,
     * zero-padded, lexically-sortable name so the receiving inbox keeps the
     * pieces orderable and groupable without opening them — Telegram Desktop
     * otherwise auto-renames identically-named downloads to "(2)", "(3)" … in
     * ARRIVAL order (not logical order), which is what made multi-chunk sessions
     * painful to reassemble.
     * Format: `ksafe_v{version}_{installId}_{sessionId}_c{seq}_{deviceLabel}.csv`
     * with `seq` = [uploadedChunks] at send time (3-digit zero-padded; values
     * past 999 still sort correctly). E.g. `ksafe_v2.0.0_a3f9c2_b4e8d1_c000_k24.csv`.
     */
    fun chunkFileName(seq: Int): String =
        "ksafe_v${BuildConfig.VERSION_NAME}_${installId}_${sessionId}_c${"%03d".format(seq)}_${DEVICE_LABEL}.csv"

    /**
     * Returns a short plain-text caption for the Telegram `sendDocument` call.
     * Shown as the message text alongside the file in the chat — immediately identifies
     * the session without opening the CSV.
     *
     * [lineCount]: total number of data rows in the file (newlines in content); used for
     * a rough size indicator. Pass 0 to omit.
     *
     * Privacy: contains app version, an opaque random grouping tag (installId,
     * shown as "Anon tag"), a random session ID, and the device model. No personal data.
     */
    fun captionForSession(lineCount: Int = 0): String {
        val sizeInfo = if (lineCount > 0) " | $lineCount rows" else ""
        return "📊 kSafe Calibration Log\n" +
               // "Anon tag" (not "Install ID"): same opaque random grouping value,
               // but worded so a rider reading the caption before opting in doesn't
               // read it as a device/personal identifier. See installId KDoc.
               "Anon tag: $installId\n" +
               // DEVICE_LABEL (not raw Build.MODEL): the caption lands in a multipart
               // form-data body, and a model string containing CR/LF or boundary-like
               // bytes would corrupt the framing → Telegram 400 → silent upload failure.
               // DEVICE_LABEL is already stripped to [A-Za-z0-9._-]; the filename uses it too.
               "Session: $sessionId | $DEVICE_LABEL | v${BuildConfig.VERSION_NAME}$sizeInfo"
    }

    /**
     * Lines pending disk flush. Bounded at [MAX_BUFFER]; the oldest entry is evicted
     * on overflow.
     *
     * Synchronisation: `synchronized(buffer)` guards every read/write. The audit
     * suggested swapping to `ConcurrentLinkedDeque` or a lock-free MPSC queue, but
     * the actual contention turned out to be modest — the sensor thread holds the
     * lock for an O(1) `addLast` + conditional `removeFirst` (microseconds), the
     * 60-s flush coroutine holds it for an O(n) `toList()` (a few ms at most given
     * MAX_BUFFER). 5k acquisitions/ride uncontended is essentially free, and the
     * ~60 contended ones per ride wait at most a few ms each. Refactoring to a
     * lock-free structure would require an AtomicInteger size sidecar (since
     * ConcurrentLinkedDeque.size() is O(n)) and add real complexity — not worth
     * the marginal gain. Decision documented; revisit only if profiling shows the
     * sensor thread genuinely blocked here.
     */
    private val buffer = ArrayDeque<String>()

    /**
     * L1 — separate lock for FILE mutations (appendText, writeText) so a concurrent
     * [flush] and [truncateAfterSuccessfulSend] cannot race on the CSV file. The
     * [buffer] lock is held briefly for in-memory state; this one is held across the
     * disk I/O. They protect distinct resources so combining them would unnecessarily
     * stall log entries while a flush writes.
     */
    private val fileLock = Any()

    /** Wall-clock ms of the most recent successful disk flush. Used by [isHealthy] so
     *  KSafeExtension's health-check coroutine can detect a dead flush job and restart
     *  it. Updated in [flush] on success. */
    @Volatile private var lastFlushAtMs: Long = 0L

    /** Wall-clock ms when [enable] last ran. Stops [isHealthy] from immediately flagging
     *  a freshly-enabled logger as unhealthy before the first FLUSH_INTERVAL_MS has elapsed. */
    @Volatile private var enabledAtMs: Long = 0L
    @Volatile private var startTime = 0L
    private var flushJob: Job? = null

    // ─── Lifecycle ───────────────────────────────────────────────────────────

    fun enable() {
        startTime = System.currentTimeMillis()
        enabledAtMs = startTime
        lastFlushAtMs = 0L
        // Generate a new random session ID for this logging session.
        // Uses lower 24 bits of current time (ms) XORed with a pseudo-random salt so two
        // sessions started at nearly the same millisecond still get different IDs.
        sessionId = "%06x".format((startTime xor (startTime.ushr(16))) and 0xFFFFFFL)
        synchronized(buffer) { buffer.clear() }
        isEnabled = true
        flushJob?.cancel()
        // Reset output file + first periodic flush both off-Main. `writeText` is a
        // synchronous disk write which we must not run on the caller's dispatcher
        // (KSafeExtension's Main + SupervisorJob). For a fresh file it's sub-ms but on
        // a slow eMMC it's been measured at tens of ms — enough to drop a frame in the
        // settings UI when the rider toggles the calibration switch.
        flushJob = scope.launch(Dispatchers.IO) {
            try {
                val dir = context.getExternalFilesDir(null)
                if (dir != null) {
                    dir.mkdirs()
                    val file = File(dir, FILE_NAME)
                    // Preserve previous session's content. If the rider had logging on
                    // during a ride and the app crashed (or the rider closed without
                    // sending), the previous file would otherwise be wiped on the next
                    // enable() because `writeText(HEADER)` overwrites unconditionally.
                    // Instead: rename it aside so the rider can still send it via the
                    // Settings "Send" button (which reads getFileContent() = current file
                    // + buffer). The renamed file isn't sent automatically — that would
                    // require background work + retries on every enable, which is more
                    // surprise than fix. If the rider doesn't notice and triggers another
                    // enable(), the OLD previous gets overwritten by the NEW previous.
                    if (file.exists() && file.length() > (HEADER.length + 2)) {
                        try {
                            val prev = File(dir, PREVIOUS_FILE_NAME)
                            if (prev.exists()) prev.delete()
                            file.renameTo(prev)
                            Timber.i("CalibrationLogger: preserved previous session to $PREVIOUS_FILE_NAME (${file.length()} bytes)")
                        } catch (e: Exception) {
                            Timber.w(e, "CalibrationLogger: failed to preserve previous file — overwriting")
                        }
                    }
                    file.writeText("$HEADER\n")
                }
            } catch (e: Exception) {
                Timber.w(e, "CalibrationLogger: failed to reset log file on enable")
            }
            while (true) {
                delay(FLUSH_INTERVAL_MS)
                // Self-terminate if disable() ran while this job was in the delay().
                // Guards against the race where restartFlushJob() or enable() launches
                // this coroutine just after disable() cancelled the previous flushJob
                // and set isEnabled=false — without this check the loop would keep
                // writing after the session has ended.
                if (!isEnabled) return@launch
                flush()
            }
        }
        // Write a marker so the CSV has an anchor timestamp for all elapsed_s values.
        // Includes session ID, device model, and app version so each file is self-identifying.
        addEntryDirect(Event.LOGGER_START,
            "logging_enabled,version=2,install_id=$installId,session=$sessionId,device=${DEVICE_LABEL},app_version=${BuildConfig.VERSION_NAME}")
        Timber.i("CalibrationLogger enabled — install=$installId session=$sessionId device=${DEVICE_LABEL} v${BuildConfig.VERSION_NAME}")
    }

    /**
     * Disables the logger and flushes the remaining buffer **synchronously** on the calling
     * thread. Safe to call from [onDestroy] where we need to guarantee the data lands on
     * disk before the process is torn down — blocking for a few ms there is acceptable.
     *
     * **Do NOT call this from a coroutine running on [Dispatchers.Main]** during a live
     * ride: [appendText] is a blocking eMMC write of up to ~500 lines and will stall the
     * Main dispatcher for tens of milliseconds. Use [disableAsync] instead.
     */
    fun disable() {
        // Already-disabled guard. `KSafeExtension.onDestroy` calls this unconditionally,
        // so without it every teardown — on the ~all installs that never enable calibration
        // logging — formatted a LOG_END row and appended it to a file that has no session
        // in it. `addEntryDirect` writes regardless of [isEnabled] by design (it is how
        // LOG_END gets past the flag we just cleared), so the guard belongs here.
        //
        // It must still FLUSH on the way out. [disableAsync] (the mid-ride settings path)
        // clears `isEnabled` and adds LOG_END synchronously but dispatches the write to
        // IO on a scope that is a child of the extension's job. If the service is destroyed
        // before that coroutine is dispatched, `onDestroy`'s `job.cancel()` kills it — and
        // a bare `return` here would drop up to 500 buffered rows plus the LOG_END that the
        // async path had already queued. `flush()` early-returns on an empty buffer, so this
        // costs nothing on the common never-logged teardown.
        if (!isEnabled) {
            flush()
            return
        }
        isEnabled = false
        flushJob?.cancel()
        flushJob = null
        // Write session-end marker before the final flush so it is included in the sent file.
        // Locale.US — the calibration CSV uses commas as field separators, so the default
        // Locale (es/fr/de etc.) turning "12.0" into "12,0" would split the column.
        addEntryDirect(Event.LOG_END, "session_end,duration_s=${String.format(java.util.Locale.US, "%.0f", (System.currentTimeMillis() - startTime) / 1_000f)}")
        flush()   // write all remaining buffer entries (including LOG_END) to disk
        Timber.i("CalibrationLogger disabled — final flush done")
    }

    /**
     * Disables the logger and dispatches the final buffer flush to [Dispatchers.IO] so the
     * calling coroutine (running on [Dispatchers.Main]) is not blocked by disk I/O.
     *
     * Call this from the config-flow collector (logging toggled off mid-ride). The LOG_END
     * marker is added to the in-memory buffer synchronously before the IO dispatch so it is
     * guaranteed to be written in the same flush — no entries are lost.
     *
     * The returned [Job] can be ignored (fire-and-forget); it completes on the IO thread
     * independently of the caller.
     */
    fun disableAsync(): Job {
        isEnabled = false
        flushJob?.cancel()
        flushJob = null
        // Add the session-end marker synchronously while still on the caller's thread so
        // it lands in the buffer before we hand off to IO. The buffer is synchronized, so
        // this is safe regardless of which thread calls us.
        addEntryDirect(Event.LOG_END, "session_end,duration_s=${String.format(java.util.Locale.US, "%.0f", (System.currentTimeMillis() - startTime) / 1_000f)}")
        // Dispatch only the flush to IO; everything else (state mutation above) is already done.
        return scope.launch(Dispatchers.IO) {
            flush()
            Timber.i("CalibrationLogger disabled — final flush done (async)")
        }
    }

    // ─── Logging API ─────────────────────────────────────────────────────────

    /**
     * Log a calibration event.
     *
     * The lambda [data] is only evaluated when [isEnabled] is true, so when logging is off
     * this call costs exactly one volatile boolean read — no string allocation, no GC pressure.
     * The `inline` + `crossinline` combo ensures the lambda body is inlined at every call site.
     */
    inline fun log(event: Event, crossinline data: () -> String) {
        if (!isEnabled) return
        addEntry(event, data())
    }

    /** Non-inline path called from [log] after the enabled check. */
    fun addEntry(event: Event, data: String) {
        val now = System.currentTimeMillis()
        val elapsed = (now - startTime) / 1_000f
        // Quote the data field when it contains commas so the CSV remains valid in Excel/Sheets.
        // Without quoting, a data value like "speed=5.0,gyro=0.2" gets split into extra columns.
        val csvData = if (',' in data) "\"$data\"" else data
        // Locale.US — the calibration CSV uses commas as field separators, and this is
        // the elapsed_s column rendered on EVERY entry, so a Locale-default "1,5" would
        // shift every subsequent column by one. Same reason as the session_end format.
        val elapsedStr = String.format(java.util.Locale.US, "%.1f", elapsed)
        val line = "$now,$elapsedStr,${event.tag},$csvData"
        synchronized(buffer) {
            if (buffer.size >= MAX_BUFFER) buffer.removeFirst()
            buffer.addLast(line)
        }
    }

    // ─── Data access ─────────────────────────────────────────────────────────

    /**
     * Total entries across the session: lines on disk (excluding the CSV header) plus
     * lines still in the in-memory buffer. The previous implementation returned only
     * the buffer size, which made the rider see "0 entries" most of the time because
     * the 60-s flush coroutine empties the buffer on every flush. Reading the file
     * length on every UI refresh (1 Hz polling from SettingsScreen) is acceptable —
     * `File.readLines` is fast on a few MB of CSV and runs while logging is enabled
     * (the rider is on the Settings screen, not actively riding).
     */
    fun getEntryCount(): Int {
        val bufferCount = synchronized(buffer) { buffer.size }
        val diskCount = try {
            val dir = context.getExternalFilesDir(null) ?: return bufferCount
            val file = File(dir, FILE_NAME)
            if (!file.exists()) 0
            // Subtract 1 for the CSV header row written by enable().
            else (file.bufferedReader().use { it.lineSequence().count() } - 1).coerceAtLeast(0)
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: failed to count disk entries")
            0
        }
        return diskCount + bufferCount
    }

    /**
     * Returns the full CSV file content from disk (all flushed data + any pending buffer entries).
     * This is the correct method to call when you want to send the complete session data.
     */
    fun getFileContent(): String {
        return try {
            val dir = context.getExternalFilesDir(null) ?: return ""
            val file = File(dir, FILE_NAME)
            if (!file.exists()) return ""
            // Append any unflushed buffer entries to the file content in-memory (don't write yet)
            val flushed = file.readText()
            val pending = synchronized(buffer) { buffer.toList() }
            if (pending.isEmpty()) flushed
            else flushed + pending.joinToString("\n", postfix = "\n")
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: failed to read log file")
            ""
        }
    }

    /**
     * Result of [getFileContentChunked]: a prefix of the pending log that fits in a
     * single Karoo-SDK `httpRequest` body, plus a flag indicating whether more
     * pending data was left for subsequent chunks. Pair with [truncateAfterSuccessfulSend]
     * on success — the `linesIncluded` value is exactly what that function expects.
     */
    data class Chunk(
        val content: String,
        /** Total lines in [content] including the HEADER. Pass to [truncateAfterSuccessfulSend]. */
        val linesIncluded: Int,
        /** True when the file still has data beyond this chunk after a successful truncate. */
        val hasMore: Boolean,
    )

    /**
     * Returns the next chunk of pending log content, capped at [maxBytes] so a single
     * `httpRequest` body stays under the Android Binder transaction limit that the
     * Karoo SDK marshals through.
     *
     * **Why chunking exists** (2026-05-25 incident): on the long ride captured in
     * `calibration.csv` the 20-minute periodic send succeeded for the first three
     * windows (38 KB, 64 KB, 77 KB CSV bodies — confirmed by the four
     * `Telegram Desktop/ksafe_v2.0.0_1308ea_58ee00_k24*.csv` files received) and then
     * silently failed every subsequent window. The file grew unbounded to 262 KB and
     * the failure surfaced to the rider as a `IllegalArgumentException: Request too
     * large` from the Karoo SDK's `addConsumer<OnHttpResponse>` Parcel marshal — not
     * Telegram's own 50 MB limit but the much-stricter ~1 MB Binder transaction limit
     * (shared system-wide, practical safe size ≤ ~100 KB). Once the body exceeded that
     * limit, every retry grew the file further (the old loop was `if (result.ok)
     * truncate() else "retry with grown payload"`), guaranteeing the failure was
     * permanent for the rest of the ride.
     *
     * Cap evidence: 77 KB worked reliably, 262 KB failed. We set [maxBytes] callers
     * to use ~72 KB (round, comfortably below 77 KB) so each chunk has clear safety
     * margin against transaction-size jitter (caption length, header padding,
     * environmental Binder buffer pressure).
     *
     * **Buffer semantics**: this function calls [flush] first, so any in-memory log
     * entries written since the last flush land on disk before the chunk is computed.
     * The chunk therefore reflects ALL pending data up to entry time, not just what
     * the prior 60 s flush coroutine has persisted.
     *
     * **HEADER always included**: each chunk is a self-contained CSV — receivers
     * (Telegram bot, dev analysis pipeline) see a header row at the top. The line
     * count returned (`linesIncluded`) includes that header so the caller can pass
     * it directly to [truncateAfterSuccessfulSend], which already understands the
     * "first line is HEADER, drop N total lines" contract.
     *
     * Returns null when there is no data to send (file missing, only-HEADER file,
     * or read error).
     */
    fun getFileContentChunked(maxBytes: Int): Chunk? {
        // Drain the in-memory buffer to disk first so the chunk reflects every
        // entry written so far. Without this, samples written in the last 60 s
        // would be invisible to the chunker (they live in `buffer`, not in the
        // file) and would be missed by the periodic send.
        flush()
        val dir = context.getExternalFilesDir(null) ?: return null
        return readChunkStreaming(File(dir, FILE_NAME), maxBytes)
    }

    /**
     * Returns the current in-memory buffer as a CSV string (only entries not yet flushed to disk).
     * Useful for quick checks; for complete data use [getFileContent].
     */
    fun getContent(): String = synchronized(buffer) {
        if (buffer.isEmpty()) return "(buffer empty — data is on disk)"
        buildString {
            appendLine(HEADER)
            buffer.forEach { appendLine(it) }
        }
    }

    fun clear() {
        synchronized(buffer) { buffer.clear() }
        try {
            context.getExternalFilesDir(null)?.let { dir ->
                File(dir, FILE_NAME).delete()
                // Also wipe the preserved previous-session file — rider's intent on
                // "Clear" is "I don't want any of this data", not just the current run.
                File(dir, PREVIOUS_FILE_NAME).delete()
            }
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: failed to delete log file")
        }
        Timber.i("CalibrationLogger: buffer and files cleared")
    }

    fun getLogFile(): File? =
        context.getExternalFilesDir(null)?.let { dir ->
            File(dir, FILE_NAME).takeIf { it.exists() }
        }

    /** Returns the content of the previous-session file (preserved across [enable] when
     *  a previous logging session ended without sending), or `null` if no such file
     *  exists. Used by `KSafeExtension.sendCalibrationLog` to recover data from a ride
     *  whose extension was killed before the auto-send fired.
     *
     *  **Prefer [getPreviousFileContentChunked]** when sending over the Karoo SDK —
     *  a long crashed ride can leave a >100 KB recovered file that hits the same
     *  Binder transaction limit the current-session chunked send was built for. */
    fun getPreviousFileContent(): String? = try {
        val dir = context.getExternalFilesDir(null)
        if (dir == null) null else {
            val prev = File(dir, PREVIOUS_FILE_NAME)
            if (!prev.exists() || prev.length() <= (HEADER.length + 2L)) null
            else prev.readText()
        }
    } catch (e: Exception) {
        Timber.w(e, "CalibrationLogger: failed to read previous session file")
        null
    }

    /**
     * Returns the next chunk of the preserved previous-session file capped at
     * [maxBytes], with the same semantics as [getFileContentChunked] (HEADER
     * always present, byte cap enforced). Pair with
     * [truncatePreviousAfterSuccessfulSend] on success. Returns null when the
     * preserved file does not exist or is HEADER-only.
     *
     * Why this exists: the v18 chunked-send fix addressed the live current
     * session but the `sendCalibrationLog` manual path was still reading the
     * previous-session file whole and shipping it in a single `httpRequest`
     * — a long ride that ended in an extension crash can leave a 200 KB+
     * recovered file, which is exactly the case that motivated chunking in
     * the first place.
     */
    fun getPreviousFileContentChunked(maxBytes: Int): Chunk? {
        val dir = context.getExternalFilesDir(null) ?: return null
        return readChunkStreaming(File(dir, PREVIOUS_FILE_NAME), maxBytes)
    }

    /**
     * Shared streaming reader for [getFileContentChunked] and
     * [getPreviousFileContentChunked]. Reads the file LINE BY LINE under
     * [fileLock] and stops as soon as the byte budget is exhausted, so a 300 KB
     * file never materialises in RAM all at once (the previous
     * `file.readLines()` call did exactly that — fine in production today but
     * brittle if a future periodic-send failure mode accumulates a multi-MB
     * file).
     *
     * Determining `hasMore` requires peeking at the file beyond the included
     * lines. The reader keeps a single boolean ("did we see another non-empty
     * line after the byte budget?") rather than holding the tail in memory.
     */
    private fun readChunkStreaming(file: File, maxBytes: Int): Chunk? {
        return try {
            if (!file.exists()) return null
            synchronized(fileLock) {
                file.bufferedReader().use { reader ->
                    val header = reader.readLine() ?: return null
                    // Treat anything else as "no usable data" — the file is
                    // either empty or its first line isn't the canonical
                    // HEADER (rare; could happen if the file was hand-edited
                    // or the HEADER constant changed without migration).
                    if (header != HEADER) return null

                    val builder = StringBuilder()
                    builder.append(HEADER).append('\n')
                    var included = 0
                    var hasMore = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        val projected = builder.length + line.length + 1
                        // Stop before adding this line if the chunk would
                        // exceed the byte cap — but ALWAYS include at least
                        // one data line, even if a single line is pathologically
                        // larger than maxBytes (would otherwise stall forever).
                        if (projected > maxBytes && included > 0) {
                            hasMore = true
                            break
                        }
                        builder.append(line).append('\n')
                        included++
                        if (projected > maxBytes) {
                            // The huge single-line case: emit this line and
                            // peek one more to set hasMore correctly.
                            hasMore = reader.readLine() != null
                            break
                        }
                    }
                    if (included == 0) return null
                    Chunk(
                        content = builder.toString(),
                        linesIncluded = 1 + included,  // HEADER + data
                        hasMore = hasMore,
                    )
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: streaming chunk read failed for ${file.name}")
            null
        }
    }

    /**
     * After a successful chunked send of the previous-session file, drop the
     * sent lines from disk so the next chunk picks up from where this one
     * stopped. Mirrors [truncateAfterSuccessfulSend] for the current file but
     * targets [PREVIOUS_FILE_NAME]. If the truncation leaves the previous
     * file as HEADER-only (everything sent), the file is deleted entirely so
     * the rider doesn't see "previous: ✓" again on the next manual send.
     *
     * Returns the number of data lines dropped from disk (excluding the
     * preserved HEADER).
     */
    fun truncatePreviousAfterSuccessfulSend(uploadedLineCount: Int): Int {
        return try {
            val dir = context.getExternalFilesDir(null) ?: return 0
            val prev = File(dir, PREVIOUS_FILE_NAME)
            if (!prev.exists()) return 0
            val dropped: Int
            synchronized(fileLock) {
                val allLines = prev.readLines()
                val keptTail = allLines.drop(uploadedLineCount)
                if (keptTail.isEmpty()) {
                    prev.delete()
                    dropped = (uploadedLineCount - 1).coerceAtLeast(0)
                    Timber.i("CalibrationLogger: previous session fully drained — file deleted")
                } else {
                    val newContent = buildString {
                        append(HEADER).append('\n')
                        append(keptTail.joinToString(separator = "\n", postfix = "\n"))
                    }
                    prev.writeText(newContent)
                    dropped = (uploadedLineCount - 1).coerceAtLeast(0)
                    Timber.i("CalibrationLogger: truncated previous session (sent=$uploadedLineCount, kept_tail=${keptTail.size})")
                }
            }
            // Advance the recovered-session chunk counter so the next previous-file
            // chunk gets a unique, sortable filename via [previousChunkFileName].
            uploadedPreviousChunkCount++
            dropped
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: truncatePreviousAfterSuccessfulSend failed")
            0
        }
    }

    /**
     * Telegram-safe filename for a recovered previous-session CSV.
     * Format: `ksafe_v{version}_{installId}_previous_{deviceLabel}.csv`
     *
     * Matches the structure of [fileNameForSession] (carrying the install ID
     * so the developer can grep the inbox to attribute the recovery log) but
     * uses the literal `previous` token instead of a random sessionId — the
     * recovered file is tied to whichever session was interrupted, not the
     * one currently being recorded.
     */
    fun previousFileNameForSession(): String = "ksafe_v${BuildConfig.VERSION_NAME}_${installId}_previous_${DEVICE_LABEL}.csv"

    /** Per-chunk variant of [previousFileNameForSession] — same unique/sortable
     *  scheme as [chunkFileName] so a multi-chunk recovered-session drain doesn't
     *  collide on arrival. `seq` = [uploadedPreviousChunks] at send time. */
    fun previousChunkFileName(seq: Int): String =
        "ksafe_v${BuildConfig.VERSION_NAME}_${installId}_previous_c${"%03d".format(seq)}_${DEVICE_LABEL}.csv"

    /** Deletes the preserved previous-session file. Called by the Settings "Send" path
     *  after a successful upload so the rider doesn't see "previous: ✓" forever. */
    fun deletePreviousFile() {
        try {
            context.getExternalFilesDir(null)?.let { dir ->
                val prev = File(dir, PREVIOUS_FILE_NAME)
                if (prev.exists()) {
                    prev.delete()
                    Timber.i("CalibrationLogger: previous session file deleted after successful send")
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: failed to delete previous session file")
        }
    }

    // ─── Disk flush ──────────────────────────────────────────────────────────

    /**
     * Atomically grabs the current buffer, clears it, then appends those lines to the CSV file.
     * Using append+clear (instead of overwrite) means the file accumulates the full session
     * history without the buffer growing unboundedly in memory.
     */
    private fun flush() {
        // Drain AND append under fileLock. Draining outside it let a reader (the ride-end
        // getFileContentChunked) flush an already-empty buffer and snapshot the file in the
        // gap between a concurrent periodic flush taking the rows and appending them, so the
        // last rows (e.g. HYD_END) missed that upload. Lock order is fileLock -> buffer, and
        // nothing takes fileLock while holding buffer; the buffer lock still guards only the
        // in-memory copy, never disk IO.
        synchronized(fileLock) {
            val lines: List<String>
            synchronized(buffer) {
                if (buffer.isEmpty()) {
                    // Empty-buffer flush still counts as healthy — the loop ran, the IO
                    // dispatcher is alive. Without this, an idle logger looks unhealthy
                    // and triggers a spurious restart.
                    lastFlushAtMs = System.currentTimeMillis()
                    return
                }
                lines = buffer.toList()
                buffer.clear()
            }
            try {
                val dir = context.getExternalFilesDir(null) ?: return
                dir.mkdirs()
                // Append mode — the header was written on enable(), we just add rows. fileLock
                // also serialises this against [truncateAfterSuccessfulSend]'s read-and-rewrite.
                File(dir, FILE_NAME).appendText(lines.joinToString("\n", postfix = "\n"))
                lastFlushAtMs = System.currentTimeMillis()
                Timber.d("CalibrationLogger: appended ${lines.size} entries to $FILE_NAME")
            } catch (e: Exception) {
                Timber.w(e, "CalibrationLogger: flush failed (${lines.size} entries lost)")
            }
        }
    }

    /**
     * Is the flush coroutine alive and writing? Returns false when the logger is
     * enabled but the flush job has not run a successful flush within
     * [HEALTH_STALE_THRESHOLD_MS]. Used by `KSafeExtension`'s health-check loop
     * to auto-restart a stuck logger (covers cases where the IO dispatcher dies
     * or the flush coroutine gets stuck).
     *
     * Returns true when:
     *  - logger is disabled (nothing to be healthy about)
     *  - logger was just enabled (give it one flush interval before judging)
     *  - last successful flush was within the threshold
     */
    fun isHealthy(): Boolean {
        if (!isEnabled) return true
        val now = System.currentTimeMillis()
        // Grace period: don't judge the logger as unhealthy in the first ~2 flush
        // intervals after enable() — the very first flush only runs after delay().
        if (now - enabledAtMs < 2 * FLUSH_INTERVAL_MS) return true
        if (lastFlushAtMs == 0L) return false
        return (now - lastFlushAtMs) < HEALTH_STALE_THRESHOLD_MS
    }

    /**
     * Cancels and re-launches the flush coroutine WITHOUT touching the on-disk file,
     * buffer, or session id. Used by the health-check restart path so a stuck flush
     * job recovers without losing data or causing the rider to see a fresh "0 entries".
     * No-op when the logger is disabled.
     */
    fun restartFlushJob() {
        if (!isEnabled) return
        Timber.w("CalibrationLogger: restarting flush job (health-check triggered)")
        flushJob?.cancel()
        lastFlushAtMs = System.currentTimeMillis()  // reset clock so we don't immediately re-restart
        // Re-check isEnabled after the cancel — disable() may have run between the guard at
        // the top of this function and here, leaving flushJob=null and isEnabled=false.
        // Without this re-check we would launch a new flush loop after disable() intended
        // to stop all activity.
        if (!isEnabled) return
        flushJob = scope.launch(Dispatchers.IO) {
            while (true) {
                delay(FLUSH_INTERVAL_MS)
                // Self-terminate if disable() ran while this job was suspended in delay().
                if (!isEnabled) return@launch
                flush()
            }
        }
    }

    /**
     * After a successful periodic upload, drop the rows that were uploaded so the next
     * 20-minute window starts fresh — but PRESERVE any rows that the flush coroutine
     * wrote to disk during the upload window (which can take up to ~60 s for Telegram).
     *
     * Pass [uploadedLineCount] = the line count of the content that was actually sent.
     * Anything beyond that count is a flush-write that happened DURING the upload and
     * must survive to the next periodic window — otherwise that ~60 s of telemetry is
     * silently lost from the developer's tuning dataset on every periodic send.
     *
     * L1 — previous version did `writeText(HEADER)` unconditionally, racing the flush
     * coroutine: any rows flushed between `getFileContent()` (upload-prepare moment)
     * and this call were wiped. Caller didn't know how many lines to keep, so it
     * couldn't compensate. The race window is the entire HTTP upload duration.
     *
     * Returns the number of lines uploaded that were dropped (so the caller can log
     * progress). The fileLock serialises against [flush]'s `file.appendText` so a
     * concurrent flush can't tear the read-and-rewrite below.
     */
    fun truncateAfterSuccessfulSend(uploadedLineCount: Int): Int {
        return try {
            val dir = context.getExternalFilesDir(null) ?: return 0
            val file = File(dir, FILE_NAME)
            if (!file.exists()) return 0
            val dropped: Int
            synchronized(fileLock) {
                val allLines = file.readLines()
                val before = allLines.size
                // Drop the first [uploadedLineCount] lines — those were just sent.
                // Anything after that is a flush-write that arrived during the upload
                // and must persist to the next window. The header is re-prepended so
                // a downstream reader still sees a well-formed CSV.
                val keptTail = allLines.drop(uploadedLineCount)
                val newContent = buildString {
                    append(HEADER).append('\n')
                    if (keptTail.isNotEmpty()) {
                        append(keptTail.joinToString(separator = "\n", postfix = "\n"))
                    }
                }
                file.writeText(newContent)
                dropped = (uploadedLineCount - 1).coerceAtLeast(0) // exclude the HEADER row
                Timber.i(
                    "CalibrationLogger: truncated after successful periodic send " +
                        "(uploaded=$uploadedLineCount lines, file_was=$before, kept_tail=${keptTail.size})"
                )
            }
            // This chunk has been uploaded — advance the per-session chunk counter so
            // the NEXT chunk (this drain or a later periodic cycle) gets a fresh,
            // sortable filename via [chunkFileName].
            uploadedChunkCount++
            // Log a marker row so the next chunk's CSV self-identifies as a continuation.
            // Done OUTSIDE the fileLock — addEntryDirect only touches the in-memory buffer.
            //
            // Only while the session is still LIVE. The "Logging disabled" drain also lands
            // here, after LOG_END has been written and the file fully sent; queueing a
            // continuation row for a session that has ended leaves it in the buffer for the
            // next flush to append — resurrecting a drained, HEADER-only file into a sendable
            // one and producing a phantom session that gets uploaded again. There is no next
            // chunk to self-identify when logging is off, so the marker has no purpose here.
            if (isEnabled) {
                addEntryDirect(Event.LOGGER_START,
                    "logging_resumed_after_periodic_send,install_id=$installId,session=$sessionId,uploaded_lines=$uploadedLineCount,uploaded_chunks=$uploadedChunkCount")
            }
            dropped
        } catch (e: Exception) {
            Timber.w(e, "CalibrationLogger: truncate after send failed")
            0
        }
    }

    // ─── Internal helpers ────────────────────────────────────────────────────

    /** Writes a log entry without checking [isEnabled] — used only during [enable]/[disable]. */
    private fun addEntryDirect(event: Event, data: String) {
        val now = System.currentTimeMillis()
        val csvData = if (',' in data) "\"$data\"" else data
        val line = "$now,0.0,${event.tag},$csvData"
        synchronized(buffer) {
            if (buffer.size >= MAX_BUFFER) buffer.removeFirst()
            buffer.addLast(line)
        }
    }
}
