# Calibration Logging

> Detailed reference for the **"Send anonymous calibration data"** toggle in the Settings tab. The README has a short summary; this page is the full disclosure of what is collected, how it is sent, and why it helps.

Calibration logging is **disabled by default** and completely optional. Enabling it helps the developer improve and calibrate the crash detection algorithm over time, using real-world data from different riding styles and terrain types.

## What data is collected

When enabled, KSafe records detailed sensor events to a local CSV file:

| Data recorded | Examples |
|---|---|
| Accelerometer magnitude values | `raw=52.3 m/s²`, `smooth=49.1 m/s²` |
| Detection thresholds in use | `threshold=45 m/s²`, `peakThreshold=50 m/s²` |
| GPS speed at the moment of each event | `speed=28.4 km/h` |
| Crash detection state | `MONITORING`, `IMPACT`, `SILENCE_CHECK` |
| Sensitivity preset active | `preset=MEDIUM` |
| Gyroscope magnitude | `gyro=0.82 rad/s` |
| GPS stale flag | `gps_stale=false` |
| Elapsed ride time | `elapsed_s=1247.3` |
| Road grade (slope) | `grade=-5.2` (% descent) |
| Pedalling cadence | `cadence=82 RPM` |
| Heart rate *(when paired)* | `bpm=152`, `avg5min=149` |
| Terrain noise level | `noise=2.4 m/s²` (std-dev over 5 s) |
| Ride profile type | `profile=GRAVEL` (from Karoo profile) |
| Fueling *(when Carbs / Hydration is on)* | what you logged, estimated burn, sweat and sodium, e.g. `cum_logged=1200`, `sweat=1500` |
| Weigh-in calibration *(only if you use it)* | the weight **change** in grams (`loss_g=900`, never your body weight), what you drank and ate, and whether you urinated before the second weigh-in |
| **Anonymous session ID** | `session=a3f9c2` (random, per-session) |
| Device model | `device=Karoo-3` |
| App version | `app_version=1.5.3` |

## What is NOT collected

- ❌ GPS coordinates — no location data, no maps, no tracking
- ❌ Emergency messages or contact information
- ❌ Account data, email, phone number, or any personal identifier
- ❌ Anything that reveals who you are, where you ride, or when

**Session ID**: a random 6-character code (e.g. `a3f9c2`) generated fresh each time you enable logging. It contains no timestamp, no location, and no device fingerprint — it is a random discriminator so multiple logs sent to the developer can be told apart. Two sessions from the same device will have completely different IDs.

The data consists exclusively of raw sensor readings and algorithm states — the same numbers the crash detection algorithm reads internally. It is not possible to identify you, your location, your route, or your contacts from this data.

## How the data is sent

The CSV file is sent automatically to the developer via Telegram (a private bot) when you:

- **Disable** the calibration logging toggle, or
- **Finish a ride** (if logging was active during the ride)

You can also tap **Send now** to transmit the current log immediately. The file is typically 50–400 KB for a 2–4 hour ride session.

**Secure gateway:** the Karoo never talks to Telegram directly. The log is uploaded over HTTPS
to a small write-only relay (a Cloudflare Worker) that forwards it to the developer's private
chat. The Telegram bot token lives only on that relay, never inside the KSafe app, so nobody
can extract it from the APK to read the chat or the logs other riders have sent. The relay
can only *receive* a log file; it cannot read anything back from your Karoo or from Telegram.

A long ride is uploaded in several **size-capped chunks** (and periodically during the
ride, so a flat battery or a crash mid-ride can't lose the data already recorded). Each
file arrives in the developer's Telegram with:

- A **descriptive filename** — e.g. `ksafe_v2.0.0_a3f9c2_b4e8d1_c000_Karoo-3.csv`. The
  parts are: app version, an opaque per-install grouping tag, the random session ID, an
  incrementing **chunk index** (`c000`, `c001`, …) and the device model. The chunk index
  keeps the pieces ordered and prevents the chat from collapsing them onto one repeated
  name. There is deliberately **no date, time or location** in the name (see "What is NOT
  collected") — Telegram's own per-message arrival time already orders them, with nothing
  about *when* you rode embedded in the file.
- A **caption** in Telegram — e.g. `📊 kSafe Calibration Log | Session: a3f9c2 | Karoo 3 | v2.0.0 | 1247 rows`

This makes it easy for the developer to identify and organise logs from multiple testers without any personal information.

## Why this helps

Crash detection thresholds (impact magnitudes, silence durations, speed gates) need to be tuned to real-world conditions across different riding disciplines — MTB, gravel, road, velodrome. Each discipline generates a different noise floor and a different impact distribution. The calibration data allows the developer to:

- Understand the terrain noise distribution at different speed/terrain combinations
- Identify conditions where the speed gate is too aggressive (misses real crashes)
- Identify conditions that produce false positives (terrain spikes that look like crashes)
- Tune the `SILENCE_CHECK` duration and deviation thresholds to real post-crash physics

This data is processed by the developer and never shared with third parties.

## Event catalogue

Every CSV row is tagged with a short event identifier. The current catalogue:

### Crash detection pipeline
| Tag | Meaning |
|---|---|
| `IMPACT_IN` / `IMPACT_TMO` | Entered IMPACT phase / IMPACT timed out without confirming |
| `SIL_IN` / `SIL_TMO` / `SIL_BRK` | Entered SILENCE_CHECK / timed out / broken by motion |
| `CRASH_OK` | Crash CONFIRMED — alert dispatched |
| `CRASH_NO` | Crash CANCELLED by rider during countdown — labelled false positive |
| `CRASH_GATE_SUPPRESSED` | Confirm landed inside the cooldown window of a previous confirm |
| `CAD_GATE` | Cadence-active exit from SILENCE_CHECK (rider still pedalling) |
| `CAD_GATE_SUPPRESSED` | Cadence-active gate WOULD have fired but was suppressed because the live orientation evidence shows the device decisively non-upright (angle ≥ uprightAngleThresholdDegrees). A bike on its side cannot be pedalled; the "fresh" cadence is therefore phantom/stale. Payload: `cadence`, `speed`, `deviation`, `grade`, `angle`, `upright_thr` |
| `GYRO_BLK` | IMPACT→SILENCE_CHECK blocked because gyro is still high |
| `RST_SNAP` | Post-reset snapshot — see `docs/crash-detection-algorithm.md` |
| `HIGH_MAG` | Sample crossed the peak threshold but didn't enter IMPACT. **Rate-limited to 1 row/s** — row counts are not sample counts. |
| `SPD_REJECT` | Speed-gate rejection (sample below minSpeedForCrashKmh). **Not** rate-limited — one row per sample, deliberately: this is the only event carrying supra-threshold magnitudes recorded under the speed gate, and a throttle drops the burst peak. |
| `TERRAIN_CLUST` | ≥3 IMPACT_TMOs within the rough-terrain window — cluster detected |
| `GPS_STALE` | Detected GPS-stale entry / exit |
| `POST_TMO_BOOST` | Peak-threshold boost active after recent IMPACT_TMO |
| `GAP_VETO` | An upright confirm was suppressed by the orientation veto. Payload: `angle`, `veto_thr`, `regime`, `gyro_peak`, `speed`, `deviation`, `cadence`, pre-impact and in-silence gravity vectors |
| `VIGIL_ARM` | An on-side confirm was read mid-motion (‖silence orientation‖ below the trust floor) and diverted into a 4 s speed-verification window instead of alerting. Payload: `sil_mag`, `trust_min`, `speed`, `window_ms`, `spd_age_ms`, `floor_kmh`, `fresh_thr_ms` |
| `VIGIL_CLEAR` | That window ended with the rider verifiably still riding — no alert was raised |
| `VIGIL_ESCALATE` | That window ended in doubt — speed collapsed or GPS went stale (`reason` absent), the ride was paused (`reason=manual_pause`), or the ride was stopped mid-verification (`reason=ride_stop`) — routed to the normal cancellable countdown |
| `VIGIL_SHADOW` | Diagnostic only, changes nothing: records what a candidate alternative rule *would* have decided at the end of the window, so a rule change can be judged on real data before being shipped. Payload: `would_be`, `floor_breach`, `speed`, `spd_age_ms`, `gps_stale` |

### Speed-drop watchdog (L1)
| Tag | Meaning |
|---|---|
| `SPDRP_EVAL` | Per-30 s evaluation while window is open (only emitted when timer is active) |
| `SPDRP_WSTART` | Zero-speed window opened. Payload: `trigger_speed_kmh`, `gps_stale`, `threshold_kmh` |
| `SPDRP_WCLOSE` | Zero-speed window closed. Payload: `reason` ∈ `{speed_recovered, paused, stopped, confirmed}`, `elapsed_ms`, `trigger_speed_kmh`, `max_speed_kmh`, `gps_stale`, `recovered_at_kmh` (only on `speed_recovered`) |

### Medical / wellness / fueling
| Tag | Meaning |
|---|---|
| `HR_FLAT` / `HR_COLLAPSE` | Medical detector fired |
| `MED_NO` | Medical countdown CANCELLED by rider |
| `INC_NO` | Any OTHER incident countdown CANCELLED by rider (wellness / check-in / SOS / speed-drop). Payload: `how_long_ms`, `subkind=<EmergencyReason.name>`. Lets post-incident analysis quantify false-positive rates across all six emergency reasons, not just CRASH/MEDICAL. |
| `WLNS_HR` | Wellness tier fired (critical / sustained / decoupling) |
| `WARN` / `SILENT` | Generic incident dispatched at WARNING / SILENT level |
| `INC_SUPP` | An incident arrived while another emergency was in progress and was dropped (audit trail for co-occurring detectors) |
| `HR_STALE` / `HR_PERIODIC` | HR signal staleness transition / 2-min periodic snapshot |
| `CARB_START` / `CARB_LOG` / `CARB_UNDO` / `CARB_FIRE` / `CARB_PERIODIC` | Carbs tracker: config at start, logs, undos, alerts fired (deficit or time), 2-min snapshot |
| `HYD_START` / `HYD_LOG` / `HYD_UNDO` / `HYD_FIRE` / `HYD_PERIODIC` | Hydration tracker, same shape as the carb rows |
| `FUEL_QUIET` | A time reminder was due but swallowed because a deficit alert had just fired (never counts as a fire) |
| `HYD_OVER_SHADOW` | *(2.3.0, shadow only)* logged drinks exceed estimated sweat by a new 500 ml level; never alerts |
| `HYD_END` | *(2.3.0)* once at ride end: final sweat / sodium / logged totals, coverage and `blocker` (why this ride can't be calibrated, or `none`) |
| `HYD_CALIB` | *(2.3.0)* each weigh-in calibration from the Hydration tab: accepted (ratio, new multiplier) or rejected (reason). Usually lands in the next ride's log |

### Pacing advisor (beta)
When calibration logging is on, the pacing advisor also runs in **shadow** (no alerts unless the pacing switch is on) and writes these rows. `would_alert` in `PACE_ADV` is a shadow verdict, not the live alert rate (`live=` says whether alerts were enabled).
| Tag | Meaning |
|---|---|
| `PACE_START` / `PACE_STOP` | Evaluation (re)started (`reason=fresh/resume/restart`) / stopped mid-ride (`reason`) |
| `PACE_ROUTE` | Route loaded or changed: length, reversed, climb source, Karoo vs own climbs (`karoo_n` = climbs used, reached ones kept; `karoo_live` = the Karoo's current list, which only holds climbs ahead) |
| `PACE_POS` | Route position every 60 s: distance, trusted flag + reason |
| `PACE_ADV` | Each advisor state change, and each evaluated alert candidate (`key`, `sev`), with all inputs, `would_alert`, `suppressed_by`, `bypass` (a waived rule: `after_cue` = a climb's Conserva / High margin let through the 10-min limit after its ease-off cue; `none` otherwise), `live`. `src=power/hr/none` is the work source (`kjkg` / `proj_*` come from it), `hr_cov` the share of moving time with an HR work estimate (`na` without age/sex/weight), `hr5` the mean HR over the last 5 moving minutes and `z4` the Karoo HR zone 4 lower bound (`na` when unknown) |
| `PACE_CLIMB` | Climb block start/end: predicted vs actual arrival, W′ minimum, mean power, drift, and `after_ease_w` (mean power after the cue below). `phase=ease` = in-climb ease-off cue, shadow only (`shown=false` always): `to_top_s`, `w_pct` now, `p3_w` last 3 min, `w_top` projected W′ at the top, `cap_w` power that would just empty W′ there, `would_alert`, `suppressed_by` |
| `PACE_FUEL` | Fuel-hint evaluation inside a fuel window (`reason`: `recent_carb_alert` / `carb_reminder_due` = skipped to avoid a double "eat"; logged on every fire and on each reason change). A shown hint restarts the carb deficit cooldown and logs `FUEL_QUIET kind=carb,reason=pacing_fuel_hint`. A row with `block=na,overlap=carb_after_hint` (`source`, `since_hint_s`) marks a carb reminder within 15 min after a fuel hint the arbiter let through |
| `PACE_WALL` | Steep ramps and, since 2.5.0, steep descents (negative `avg` / `max`): `phase=route` lists those found when a route loads (`start_m:len_m:avg:max`, first 24; 12 before 2.5.0); `phase=profile` (once per route geometry) carries the raw Karoo elevation profile: `pts`, `reversed`, `enc` = Google-polyline at precision 1 (lat = distance m, lng = elevation m), NOT reversed — decode it to compare wall detection against the ridden FIT; `phase=warn` is each warning (`dist_m`, `speed`, `len_m`, `avg`, `max`, `would_alert`, `suppressed_by`, `shown`, `live`) |
| `PACE_RESET` | Partial reset on a mid-ride FTP / weight / bike-type change |
| `PACE_END` | Ride-end summary: projected vs actual (power) kJ/kg, kJ/kg at first drift > 5 %, `power_cov`, `src` at the last evaluation, `hr_cov` |

`scripts/analyze_calibration_logs.py` prints a pacing section. See [pacing-advisor.md](pacing-advisor.md).

### Emergency dispatch
| Tag | Meaning |
|---|---|
| `EMERG_TRIG` | `triggerEmergency` fired (countdown started) |
| `ALERT_FAIL` | Outbound alert delivery FAILED across every retry cycle. Payload: `provider`, `reason`, `superseded` (true = this alert was overridden by a newer emergency; the rider-facing fallback notification was suppressed but the audit row is always logged) |
| `ALERT_PARTIAL` | Outbound alert reached at least one but NOT every eligible contact (e.g. 1 of 3 — a contact in a coverage gap or with an expired key). The amber rider-facing partial-delivery notice fires alongside. Payload: `provider`, `reason`, `reached`, `total`, `superseded`. Always logged (even when superseded) so a contact reporting they never got an alert is correlatable |
| `LOG_START` / `LOG_END` | CSV session boundaries |
