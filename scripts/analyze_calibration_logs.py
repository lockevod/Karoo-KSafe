#!/usr/bin/env python3
"""
KSafe calibration log aggregator.

Reads every CSV under logs/ (recursively) and surfaces both the per-file
incident audit trail and a global aggregated summary by
(device, profile, preset, app_version).

Event catalogue understood by this script:

  Crash pipeline:
    PERIODIC, HIGH_MAG, IMPACT_IN, IMPACT_TMO, CRASH_OK (CRASH_CONFIRMED),
    CRASH_NO (CRASH_CANCELLED), RST_SNAP, CAD_GATE,
    CAD_GATE_SUPPRESSED (diagnostic — cadence gate suppressed by on-side angle),
    GAP_VETO (GAP_UPRIGHT_VETO — upright confirm vetoed because the bike was
    within the tight upright cone. `regime=GAP` (R6-F, delayed stop) or
    `regime=PROMPT` (R6-G, prompt stop — additionally gated on `gyro_peak` <
    gyro_thr so a tumble/endo is not vetoed); `angle` is the measured silence
    orientation, a potential FN if closely followed by EMERG_TRIG/MANUAL_SOS),
    ONSIDE_DEMOTE (on-side latch demoted to the upright 20 s window at the
    confirm gate because the live silence angle fell below 45°; `latched`/`live`),
    GYRO_BLK, GPS_STALE, TERRAIN_CLUST, SIL_IN, SIL_TMO, SIL_BRK, SPD_REJECT,
    POST_TMO_BOOST, CRASH_SUPPRESSED (gate suppressed inside cooldown)

  Moving vigilance (post-veto on-side confirm diverted to speed watch):
    VIGIL_ARM (on-side confirm diverted into moving vigilance because orientation
    was read mid-motion), VIGIL_CLEAR (moving vigilance silent-cleared — sustained
    riding speed confirmed false positive, no alert), VIGIL_ESCALATE (moving
    vigilance escalated to emergency countdown — speed collapsed or GPS went stale),
    VIGIL_SHADOW (diagnostic only, no behaviour: emitted once per ARM at
    arm+window_ms with would_be=CLEAR|ESCALATE — the verdict a window-end-only
    staleness rule would have reached. Compare against the real VIGIL_ESCALATE:
    an early escalate (spd_age_ms already past fresh_thr_ms at arm) paired with
    would_be=CLEAR is an FP that deferring the verdict would have suppressed)
    VIGIL_TRACE (2.2.4, diagnostic only: speed at 1 Hz from ARM for window+30 s,
    spd=a|b|-|c, cut= when ended early). SIL_IN gained via=onside_relax|speed_drop,
    entry_angle, entry_n.

  Speed-drop watchdog (added 2026-05):
    SPDRP_EVAL (SPEEDDROP_EVAL), SPDRP_WSTART (SPEEDDROP_WIN_START),
    SPDRP_WCLOSE (SPEEDDROP_WIN_CLOSE)

  Medical / wellness:
    HR_FLAT, HR_COLLAPSE, MED_NO, HR_STALE, HR_PERIODIC, WLNS_HR,
    WARN (INCIDENT_WARNING), SILENT (INCIDENT_SILENT),
    INC_SUPP (INCIDENT_SUPPRESSED — co-occurring incident dropped),
    INC_NO (INCIDENT_CANCELLED — non-crash/medical cancel: wellness /
    SOS / check-in / speed-drop, with `subkind=<reason>` payload)

  Pacing advisor (shadow/live; analysed by pacing_summary):
    PACE_ROUTE (src, karoo_n, karoo_ok, own_n, sig_n, blocks_n), PACE_POS
    (pos_m, trusted, reason), PACE_ADV (state, would_alert, suppressed_by, live),
    PACE_WALL (phase=route|warn; negative avg/max = descent),
    PACE_FUEL (reason incl. carb_reminder_due; overlap=carb_after_hint rows), PACE_CLIMB (phase=start|end|ease, pred_s_first, actual_s, p3_w, after_ease_w),
    PACE_END (kjkg_at_drift5, moving_s, power_cov), PACE_START (reason=fresh|resume|restart),
    PACE_STOP (reason, mid-ride stop), PACE_RESET (reason=weight|ftp|kind)

  Fueling (carbs + hydration):
    CARB_START / CARB_LOG / CARB_UNDO / CARB_FIRE / CARB_PERIODIC
    HYD_START / HYD_LOG / HYD_UNDO / HYD_FIRE / HYD_PERIODIC / HYD_OVER_SHADOW
    HYD_END / HYD_CALIB
    2.3.0 hydration keys:
      HYD_PERIODIC adds mult (personal sweat multiplier %), repl (replacement %),
        sweat (cumulative estimated sweat ml, incl. multiplier), base (same without
        the multiplier), na_mg (cumulative sodium mg), cov_pct (model-covered share
        of the Karoo ride time, -1 if unknown), low_pct (share of integrated time at
        LOW confidence) and spd (speed km/h). conf= now reports the real estimator
        confidence in fixed mode too, so filter by mode= when analysing confidence.
        In dynamic mode rate_ml_h is the BASE sweat rate, while cum_target
        integrates at base x mult x repl, so rate_ml_h x hours != cum_target.
      HYD_START adds mult, repl and na (sweat sodium mmol/L).
      HYD_OVER_SHADOW (SHADOW only, never an alert): logged each time logged fluid
        exceeds estimated sweat by a new 500 ml level. Keys: excess, cum_logged,
        cum_sweat, mult, conf, cov_pct, mode, ride_min.
      HYD_END (once at ride end): final Last-ride totals. Keys: ride_min, cov_pct,
        low_min, sweat, base, logged, na_mg, na, mult, mode, blocker (none /
        NO_RIDE_TIME / TOO_SHORT / LOW_COVERAGE). Full rides with blocker=LOW_COVERAGE
        mean the 0.85 coverage gate or the 2 km/h movement gate is too strict.
      HYD_CALIB (weigh-in from the settings UI): loss_g, drink_ml, food_g, urinated,
        old_mult, result=accepted (measured_ml, ratio, new_mult, n_ratios) or
        result=rejected (reason). Usually lands in the NEXT ride's file.
    FUEL_QUIET  — a time-grid reminder was due but the 3-min quiet window
                  swallowed it (a deficit alert had just fired). Never a fire.
                  Since 2.2.4 also reason=deficit_wins: a deficit alert fired at its
                  own time and consumed a due time tick (same tick, or one held because
                  that deficit was imminent); reason=logged_after_tick: a held/late
                  tick dropped because the rider logged after its grid point.

  Emergency dispatch:
    EMERG_TRIG (EMERGENCY_TRIGGERED), ALERT_FAIL (ALERT_DELIVERY_FAILED),
    ALERT_OK (ALERT_DELIVERED, > 2.3.2: provider, reason, delivered/total,
      send_ms), INC_PAUSE (CHECKIN_CANCELLED_BY_PAUSE, > 2.3.2: check-in
      countdown dropped by a ride pause; how_long_ms, subkind, auto),
    LOGGER_START, LOG_END

  FIT writer:
    FIT_START (FIT_WRITER_START), FIT_STOP (FIT_WRITER_STOP)

The per-file report surfaces the rows a post-incident dev cares about
FIRST (CRASH_OK, CRASH_NO, ALERT_FAIL, EMERG_TRIG, INC_SUPP, MED_NO)
before falling back to aggregate statistics.

Robustness:
  - Handles both decimal-point ('27.7') and decimal-comma ('27,7') payloads
    so v1.2.0 logs from es/fr/de locales (pre-formatUs fix) parse cleanly.
  - Tolerates tiny logs (4-5 rows) — does not crash on missing sections.
  - Skips malformed lines silently and reports the count at the end.
  - Unknown event tags are counted but not interpreted (forward-compatible
    with future event additions).

Usage:
    python3 scripts/analyze_calibration_logs.py
    python3 scripts/analyze_calibration_logs.py path/to/specific.csv [more.csv ...]
    python3 scripts/analyze_calibration_logs.py --root logs/logs_sergi
"""

from __future__ import annotations

import argparse
import csv
import re
import statistics
import sys
from collections import Counter, defaultdict
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_ROOT = REPO_ROOT / "logs"

# ─────────────────────────────────────────────────────────────────────────────
# v2.0.0 sensitivity preset → (smoothed_threshold, peak_threshold) in m/s².
# Mirrors `impactThresholds` and `peakImpactThresholds` in
# app/src/main/kotlin/com/enderthor/kSafe/extension/crash/CrashDetectionManager.kt
# (verbatim from lines 50-75). Used for the "retro-projection" pass that asks
# what v2.0.0 would have done with v1.2.0 logs.
V2_0_0_THRESHOLDS: dict[str, tuple[float, float]] = {
    "LOW":    (55.0, 60.0),
    "MEDIUM": (45.0, 50.0),
    "HIGH":   (35.0, 40.0),
}

# ─────────────────────────────────────────────────────────────────────────────
# Parsing

# kv pair regex: key=value where value is non-comma OR a decimal with a
# comma-as-separator like "23,7" (we'll fix locale on the value).
KV_PAIR = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)=([^,]*(?:,\d+(?!\d*=))*)")


def _normalize_decimal(value: str) -> str:
    """
    Convert European decimal-comma to dot, but only for simple numerics.
    'speed=23,7' → '23.7'; '7,7|6,8|59,8' → '7.7|6.8|59.8'.
    Leaves non-numeric values alone.
    """
    if "|" in value:
        return "|".join(_normalize_decimal(p) for p in value.split("|"))
    if re.fullmatch(r"-?\d+,\d+", value):
        return value.replace(",", ".")
    return value


def _parse_payload(payload: str) -> dict[str, str]:
    """Parse a 'k=v,k=v,...' KSafe payload tolerating decimal commas."""
    out: dict[str, str] = {}
    for m in KV_PAIR.finditer(payload):
        out[m.group(1)] = _normalize_decimal(m.group(2))
    return out


def _to_float(v: str | None) -> float | None:
    if v is None:
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def _row_iter(path: Path):
    """
    Yield (timestamp_ms, elapsed_s, event, payload_dict) for each data row.

    Handles the pre-fix v1.2.0 k24 quirk where the elapsed_s column was
    written as '23,3' (decimal comma) and thus split across two CSV cells.
    """
    with path.open(newline="", encoding="utf-8", errors="replace") as f:
        reader = csv.reader(f)
        try:
            header = next(reader)
        except StopIteration:
            return
        if not header or header[0].strip() != "timestamp_ms":
            return  # not a KSafe calibration log
        for row in reader:
            if not row:
                continue
            # Normal v2.x case: exactly 4 cells (last one is the quoted payload)
            if len(row) == 4:
                ts, el, ev, payload = row
            elif len(row) == 5:
                # v1.2.0 k24 quirk: elapsed_s split into "23","3"
                ts, el_int, el_frac, ev, payload = row
                el = f"{el_int}.{el_frac}"
            else:
                continue
            try:
                ts_ms = int(ts)
                el_s = float(el)
            except ValueError:
                continue
            yield ts_ms, el_s, ev, _parse_payload(payload)


# ─────────────────────────────────────────────────────────────────────────────
# Per-file summary

class FileSummary:
    def __init__(self, path: Path):
        self.path = path
        self.session = ""
        self.device = ""
        self.app_version = ""
        self.profile = ""
        self.preset = ""
        self.duration_s = 0.0
        self.event_counts: Counter[str] = Counter()
        self.high_mag_raw: list[float] = []
        self.high_mag_smooth: list[float] = []
        # Per-sample (raw, smooth) pairs for retro-projection. Same length as
        # high_mag_raw/smooth but kept as tuples so we can evaluate "would this
        # row have fired IMPACT_IN under v2.0.0 preset X" sample-by-sample.
        self.high_mag_pairs: list[tuple[float, float]] = []
        # IMPACT_IN raw/smooth at the firing sample (from CrashDetectionManager
        # logImpactEnter payload). Captured so we can replay them against v2.0.0
        # and see whether v2.0.0 would still trigger them.
        self.impact_in_pairs: list[tuple[float, float]] = []
        # IMPACT_TMO with reason=SPEED — the min_spd actually observed during
        # the impact window. Useful to spot "rider rode through it at >5 km/h"
        # vs "rider almost stopped but not quite".
        self.impact_tmo_speed_min_spd: list[float] = []
        self.periodic_speed: list[float] = []
        self.periodic_accel_dev: list[float] = []
        self.periodic_noise: list[float] = []
        self.grade_boost_active_count = 0
        self.periodic_count = 0
        self.impact_in_count = 0
        self.impact_tmo_count = 0
        self.impact_tmo_reasons: Counter[str] = Counter()
        self.crash_confirmed_count = 0
        # Each entry is the full payload dict of a CRASH_CONFIRMED row, plus
        # an `elapsed_min` field so post-hoc analysis can see when in the ride
        # it fired (real crash, drop test, false positive — all useful).
        self.crash_confirmed_payloads: list[dict[str, str | float]] = []

        # ─── Post-incident audit rows (added 2026-05) ────────────────────────
        # The dev's first-resort fields when triaging a "what happened" report.
        # Each list stores the full payload + elapsed_min for verbatim printing.
        self.crash_cancelled_payloads: list[dict[str, str | float]] = []
        # R6-F: gap-regime confirms vetoed by the tight upright cone. Each is a
        # potential FP AVOIDED; one closely followed by EMERG_TRIG/MANUAL_SOS is
        # a potential FALSE NEGATIVE. `angle` is the measured silence orientation.
        self.gap_upright_veto_payloads: list[dict[str, str | float]] = []
        self.medical_cancelled_payloads: list[dict[str, str | float]] = []
        # Non-crash/medical cancels (wellness / SOS / check-in / speed-drop).
        # `subkind` payload field carries the EmergencyReason.name.
        self.incident_cancelled_payloads: list[dict[str, str | float]] = []
        self.alert_delivery_failed_payloads: list[dict[str, str | float]] = []
        self.emergency_triggered_payloads: list[dict[str, str | float]] = []
        self.incident_suppressed_payloads: list[dict[str, str | float]] = []
        self.medical_fired_payloads: list[dict[str, str | float]] = []
        self.wellness_fired_payloads: list[dict[str, str | float]] = []
        # Fueling firings — every CARB_FIRE / HYD_FIRE row gets surfaced verbatim
        # so a "I got a fuel alert every 5 min" report is auditable. The legacy
        # tags CARB_DEFICIT/CARB_TIME/HYD_DEFICIT/HYD_TIME never made it to
        # production — the single FIRE row carries `source=deficit|time` instead.
        self.carb_fired_payloads: list[dict[str, str | float]] = []
        self.hydration_fired_payloads: list[dict[str, str | float]] = []
        # Time-grid reminders swallowed by the 3-min quiet window (a deficit
        # alert had just fired). Surfaced verbatim: `since_deficit_ms` is the
        # only field evidence for whether QUIET_WINDOW_MS is the right number.
        self.fueling_quieted_payloads: list[dict[str, str | float]] = []
        # Periodic 2-minute fueling snapshots — counted only (not surfaced row by
        # row to keep the per-file report terse).
        self.carb_periodic_count = 0
        self.hydration_periodic_count = 0
        # Diagnostic-only: cadence-gate fired the cross-check but was suppressed
        # by the live on-side angle. Rare (only after IMPACT_IN→onSideRelaxed or
        # a latched SILENCE_CHECK angle); count is enough to spot a regression.
        self.cadence_gate_suppressed_count = 0

        # ─── Speed-drop watchdog telemetry (added 2026-05) ───────────────────
        # SPDRP_WSTART / SPDRP_WCLOSE pairs. The W_CLOSE payload's max_speed_kmh
        # is the key field for tuning the 3.5 km/h threshold — see
        # docs/crash-detection-algorithm.md.
        self.speeddrop_win_start_count = 0
        self.speeddrop_win_close_count = 0
        self.speeddrop_win_close_reasons: Counter[str] = Counter()
        # max_speed_kmh seen inside each closed window. Distribution separates
        # "GPS jitter at rest" (most < 1 km/h) from "near-threshold hike-a-bike"
        # (mass > 3 km/h) — drives the threshold-tuning histogram.
        self.speeddrop_win_max_speeds: list[float] = []
        self.speeddrop_win_elapsed_ms: list[float] = []

        self.rows_total = 0
        self.malformed = 0

    @property
    def is_tiny(self) -> bool:
        return self.rows_total <= 5

    @property
    def is_legacy(self) -> bool:
        """
        Pre-versioning logs (no `app_version` in LOG_START) or logs where the
        IMPACT_TMO schema didn't yet include `why_no_silence`. These typically
        come from the monolith era before the state-machine refactor; their
        IMPACT_TMO `?` reasons inflate the MEDIUM aggregate without telling us
        anything actionable about the current v2.0.0 code paths.
        """
        if not self.app_version:
            return True
        if not self.device:
            return True
        # Tolerate the case where the version is present but the reason column
        # is missing on every TMO — the log was written by an older build that
        # ran a hybrid schema.
        if self.impact_tmo_count > 0 and self.impact_tmo_reasons.get("?", 0) == self.impact_tmo_count:
            return True
        return False

    def absorb(self):
        for ts_ms, el_s, ev, p in _row_iter(self.path):
            self.rows_total += 1
            self.duration_s = max(self.duration_s, el_s)
            self.event_counts[ev] += 1

            if ev == "LOG_START":
                self.session = p.get("session", self.session)
                self.device = p.get("device", self.device)
                self.app_version = p.get("app_version", self.app_version)
            elif ev == "PERIODIC":
                self.periodic_count += 1
                self.profile = p.get("profile", self.profile)
                self.preset = p.get("preset", self.preset)
                self._push(self.periodic_speed, p.get("speed"))
                self._push(self.periodic_accel_dev, p.get("accel_dev"))
                self._push(self.periodic_noise, p.get("noise"))
                gb = _to_float(p.get("grade_boost"))
                if gb is not None and gb > 0:
                    self.grade_boost_active_count += 1
            elif ev == "HIGH_MAG":
                self._push(self.high_mag_raw, p.get("raw"))
                self._push(self.high_mag_smooth, p.get("smooth"))
                r = _to_float(p.get("raw"))
                s = _to_float(p.get("smooth"))
                if r is not None and s is not None:
                    self.high_mag_pairs.append((r, s))
            elif ev == "IMPACT_IN":
                self.impact_in_count += 1
                r = _to_float(p.get("raw"))
                s = _to_float(p.get("smooth"))
                if r is not None and s is not None:
                    self.impact_in_pairs.append((r, s))
            elif ev == "IMPACT_TMO":
                self.impact_tmo_count += 1
                reason = p.get("why_no_silence", "?")
                self.impact_tmo_reasons[reason] += 1
                if reason == "SPEED":
                    self._push(self.impact_tmo_speed_min_spd, p.get("min_spd"))
            elif ev == "CRASH_CONFIRMED" or ev == "CRASH_OK":
                self.crash_confirmed_count += 1
                # Snapshot the full payload so a real crash (or drop-test) is
                # printed verbatim downstream. This is the canonical "true
                # positive" evidence — keep every field so post-hoc tuning
                # never lacks context. List, not set, in case the same session
                # somehow confirms twice.
                self.crash_confirmed_payloads.append({
                    "elapsed_min": el_s / 60.0,
                    **p,
                })
            # ─── Post-incident audit events (added 2026-05) ──────────────────
            elif ev == "CRASH_CANCELLED" or ev == "CRASH_NO":
                # Rider tapped Cancel during the countdown — confirmed false
                # positive. The how_long_ms payload field tells if it was an
                # immediate-cancel (obvious FP) or a hesitation cancel.
                self.crash_cancelled_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "MED_NO" or ev == "MEDICAL_CANCELLED":
                # Rider cancelled a medical-event countdown — FLATLINE or COLLAPSE
                # was a false positive. Subkind field separates the two.
                self.medical_cancelled_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "ALERT_FAIL" or ev == "ALERT_DELIVERY_FAILED":
                # Outbound alert reached nobody. The `superseded` field distinguishes
                # "this emergency was orphaned by a newer one" from "the rider's
                # contacts truly were never reached". The `cause` field (added
                # 2026-06-03) classifies WHY without inferring it from the timestamp:
                # NO_CREDENTIALS/NO_CONFIG = fail-fast misconfiguration (row ~1 s after
                # the countdown); TIMEOUT/EXHAUSTED = genuine retry exhaustion (~30 min).
                # Pre-2026-06-03 logs have no `cause` key — it renders blank, as on
                # session 27baa0 whose immediate ALERT_FAIL we had to date-diff by hand.
                # CRITICAL for "my contacts didn't get the alert" support tickets.
                self.alert_delivery_failed_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "EMERG_TRIG" or ev == "EMERGENCY_TRIGGERED":
                # Captures what KIND of event triggered the countdown (crash,
                # manual SOS, medical, check-in expiry). Useful timeline anchor.
                self.emergency_triggered_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "INC_SUPP" or ev == "INCIDENT_SUPPRESSED":
                # A medical / wellness / SOS incident arrived while another
                # emergency was already in progress and was dropped. The
                # `reason` and `blocked_by` fields tell what got eaten.
                # Surfaces co-occurring detectors that the timeline would
                # otherwise hide.
                self.incident_suppressed_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "INC_NO" or ev == "INCIDENT_CANCELLED":
                # Non-crash/medical countdown cancelled (wellness / SOS /
                # check-in / speed-drop). `subkind` holds the EmergencyReason
                # name; pair with EMERG_TRIG to compute per-detector FP rate.
                self.incident_cancelled_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "CARB_FIRE" or ev == "FUELING_CARB_FIRED":
                # Carb tracker fired an alert. `source` field separates
                # deficit-driven from time-driven firings — pre-v18 schemas
                # may carry CARB_DEFICIT/CARB_TIME instead, but those tags
                # never shipped, so this branch is the only one that matters
                # in production logs.
                self.carb_fired_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "HYD_FIRE" or ev == "FUELING_HYDRATION_FIRED":
                # Hydration tracker fired an alert — same contract as
                # CARB_FIRE; `source` separates deficit from time.
                self.hydration_fired_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "FUEL_QUIET" or ev == "FUELING_ALERT_QUIETED":
                # NOT a fire — nothing beeped. Kept out of *_fired_payloads so
                # alert-fatigue counts stay honest.
                self.fueling_quieted_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "CARB_PERIODIC" or ev == "FUELING_CARB_PERIODIC":
                self.carb_periodic_count += 1
            elif ev == "HYD_PERIODIC" or ev == "FUELING_HYDRATION_PERIODIC":
                self.hydration_periodic_count += 1
            elif ev == "CAD_GATE_SUPPRESSED" or ev == "CADENCE_GATE_SUPPRESSED":
                self.cadence_gate_suppressed_count += 1
            elif ev == "GAP_VETO" or ev == "GAP_UPRIGHT_VETO":
                # R6-F: gap-regime confirm vetoed because the bike was within the
                # tight upright cone. `angle` is the measured silence orientation
                # (the old gap regime logged pre_impact_angle=-1.0). Surfaced
                # verbatim: a veto is a potential FP avoided, but one closely
                # followed by EMERG_TRIG / MANUAL_SOS is a potential FALSE NEGATIVE.
                self.gap_upright_veto_payloads.append({"elapsed_min": el_s / 60.0, **p})
            elif ev == "HR_FLAT" or ev == "HR_COLLAPSE":
                # Medical detector fired. May or may not have reached the
                # alert path depending on response-level config.
                self.medical_fired_payloads.append({
                    "elapsed_min": el_s / 60.0,
                    "subkind": ev,
                    **p,
                })
            elif ev == "WLNS_HR":
                # Wellness tier (critical / sustained / decoupling) fired.
                # WARNING-level only — InRideAlert, not outbound SOS.
                self.wellness_fired_payloads.append({"elapsed_min": el_s / 60.0, **p})
            # ─── Speed-drop watchdog window telemetry (added 2026-05) ────────
            elif ev == "SPDRP_WSTART" or ev == "SPEEDDROP_WIN_START":
                self.speeddrop_win_start_count += 1
            elif ev == "SPDRP_WCLOSE" or ev == "SPEEDDROP_WIN_CLOSE":
                self.speeddrop_win_close_count += 1
                self.speeddrop_win_close_reasons[p.get("reason", "?")] += 1
                self._push(self.speeddrop_win_max_speeds, p.get("max_speed_kmh"))
                self._push(self.speeddrop_win_elapsed_ms, p.get("elapsed_ms"))

    @staticmethod
    def _push(target: list[float], v: str | None):
        f = _to_float(v)
        if f is not None:
            target.append(f)


# ─────────────────────────────────────────────────────────────────────────────
# Stats helpers

def _display_path(p: Path) -> Path | str:
    """Render a path nicely: relative to the repo when it lives inside it,
    absolute otherwise. Centralises the try/except so callers stay readable."""
    try:
        if p.is_absolute():
            return p.relative_to(REPO_ROOT)
    except ValueError:
        # Path is absolute but lives outside REPO_ROOT (e.g. user passed
        # --root pointing at ~/Downloads). Show the absolute path verbatim.
        return p
    return p


def _stats(xs: list[float]) -> dict[str, float]:
    if not xs:
        return {"n": 0, "min": 0.0, "max": 0.0, "mean": 0.0, "p50": 0.0, "p95": 0.0}
    xs_sorted = sorted(xs)
    n = len(xs_sorted)

    def pct(p: float) -> float:
        if n == 1:
            return xs_sorted[0]
        k = (n - 1) * p
        lo, hi = int(k), min(int(k) + 1, n - 1)
        return xs_sorted[lo] + (xs_sorted[hi] - xs_sorted[lo]) * (k - lo)

    return {
        "n": n,
        "min": xs_sorted[0],
        "max": xs_sorted[-1],
        "mean": statistics.fmean(xs_sorted),
        "p50": pct(0.50),
        "p95": pct(0.95),
    }


def _fmt_stats(xs: list[float]) -> str:
    if not xs:
        return "  (no samples)"
    s = _stats(xs)
    return f"  n={s['n']:<5d} min={s['min']:6.2f}  p50={s['p50']:6.2f}  mean={s['mean']:6.2f}  p95={s['p95']:6.2f}  max={s['max']:6.2f}"


# ─────────────────────────────────────────────────────────────────────────────
# Aggregation

def _bucket_key(fs: FileSummary) -> tuple[str, str, str, str]:
    return (
        fs.device or "?",
        fs.profile or "?",
        fs.preset or "?",
        fs.app_version or "?",
    )


# ─────────────────────────────────────────────────────────────────────────────
# v2.0.0 retro-projection
#
# For each (raw, smooth) sample observed under any version, evaluate the
# v2.0.0 impact-entry rule per preset:
#
#     would_fire = (peak > peak_threshold) OR (smooth > smoothed_threshold)
#
# `peak` is not in the v1.2.0 calibration payload (it's a SensorReader-only
# field, see SensorSample.peakMagnitude). We use `raw` as a LOWER BOUND for
# `peak` — peak is the max raw over the last peakWindowMs, so peak >= raw
# always. That means `raw > peak_threshold` is a SUFFICIENT-but-not-necessary
# condition for the peak branch firing; the count is conservative (it
# undercounts real fires via peak). The smoothed branch is exact.

def _project_pairs(pairs: list[tuple[float, float]]) -> dict[str, int]:
    """Count how many (raw, smooth) pairs would have crossed each v2.0.0 preset."""
    counts: dict[str, int] = {preset: 0 for preset in V2_0_0_THRESHOLDS}
    for raw, smooth in pairs:
        for preset, (smoothed_thr, peak_thr) in V2_0_0_THRESHOLDS.items():
            if smooth > smoothed_thr or raw > peak_thr:
                counts[preset] += 1
    return counts


def _headroom_line(label: str, p95_value: float, threshold: float) -> str:
    """One-line headroom report: how far p95 sits below the v2.0.0 threshold."""
    if p95_value <= 0:
        return f"  {label} p95={p95_value:6.2f}  → (no headroom calc, no samples)"
    delta = threshold - p95_value
    ratio = threshold / p95_value if p95_value > 0 else float("inf")
    return f"  {label} p95={p95_value:6.2f}  → v2.0.0 headroom: {delta:+5.1f} m/s² (×{ratio:.2f})"


def _print_per_file(summaries: list[FileSummary]):
    print("=" * 88)
    print(" Per-file summary")
    print("=" * 88)
    for fs in summaries:
        rel = _display_path(fs.path)
        tag = " (tiny)" if fs.is_tiny else ""
        dur_min = fs.duration_s / 60.0
        crash_flag = ""
        if fs.crash_confirmed_count > 0:
            crash_flag = f"  CRASH_CONFIRMED={fs.crash_confirmed_count}"
        print(f"\n· {rel}{tag}")
        print(f"  device={fs.device or '?'}  profile={fs.profile or '?'}  preset={fs.preset or '?'}  v{fs.app_version or '?'}")
        print(f"  duration≈{dur_min:5.1f} min  rows={fs.rows_total}  PERIODIC={fs.periodic_count}  HIGH_MAG={fs.event_counts.get('HIGH_MAG', 0)}  IMPACT_IN={fs.impact_in_count}  IMPACT_TMO={fs.impact_tmo_count}{crash_flag}")
        if fs.impact_tmo_reasons:
            reasons = ", ".join(f"{k}={v}" for k, v in fs.impact_tmo_reasons.most_common())
            print(f"  IMPACT_TMO reasons: {reasons}")

        # ─── Incident audit (added 2026-05) ──────────────────────────────────
        # Surface the rows a "what happened" support ticket needs FIRST. Each
        # block is silent when the count is zero so clean rides stay terse.
        _print_payload_block(
            "EMERGENCY TRIGGERED", fs.emergency_triggered_payloads,
            fields=("reason", "countdown_s"),
        )
        _print_payload_block(
            "ALERT DELIVERY FAILED", fs.alert_delivery_failed_payloads,
            fields=("provider", "reason", "cause", "superseded"),
            highlight=True,
        )
        _print_payload_block(
            "INCIDENT SUPPRESSED (co-occurring detector dropped)",
            fs.incident_suppressed_payloads,
            fields=("reason", "level", "blocked_by"),
        )
        _print_payload_block(
            "CRASH CANCELLED by rider", fs.crash_cancelled_payloads,
            fields=("how_long_ms", "reason"),
        )
        _print_payload_block(
            "UPRIGHT VETO (R6-F gap / R6-G prompt: upright confirm suppressed — "
            "check for a following EMERG_TRIG/MANUAL_SOS = potential FN)",
            fs.gap_upright_veto_payloads,
            fields=("regime", "angle", "veto_thr", "gyro_peak", "gyro_thr", "speed", "deviation", "cadence"),
            highlight=True,
        )
        _print_payload_block(
            "MEDICAL CANCELLED by rider", fs.medical_cancelled_payloads,
            fields=("how_long_ms", "subkind"),
        )
        _print_payload_block(
            "INCIDENT CANCELLED by rider (wellness / SOS / check-in / speed-drop)",
            fs.incident_cancelled_payloads,
            fields=("how_long_ms", "subkind"),
        )
        _print_payload_block(
            "MEDICAL FIRED (HR_FLAT / HR_COLLAPSE)", fs.medical_fired_payloads,
            fields=("subkind", "bpm", "since_ms"),
        )
        _print_payload_block(
            "WELLNESS FIRED", fs.wellness_fired_payloads,
            fields=("subkind", "bpm", "threshold", "drift_pct", "sustained_min"),
        )
        _print_payload_block(
            "CARB FIRED", fs.carb_fired_payloads,
            fields=("source", "deficit_g", "since_log_min", "burn_rate_gph", "confidence", "zone"),
        )
        _print_payload_block(
            "HYDRATION FIRED", fs.hydration_fired_payloads,
            fields=("source", "deficit_ml", "since_log_min"),
        )

        _print_payload_block(
            "FUELING TIME REMINDER QUIETED (not fired)", fs.fueling_quieted_payloads,
            fields=("kind", "reason", "since_deficit_ms"),
        )

        # Fueling periodic + cadence-gate-suppressed counts — compact one-liners.
        # Only printed when non-zero so clean rides stay terse.
        if fs.carb_periodic_count or fs.hydration_periodic_count:
            print(f"  FUELING periodic snapshots: carb={fs.carb_periodic_count}  hyd={fs.hydration_periodic_count}")
        if fs.cadence_gate_suppressed_count:
            print(f"  CAD_GATE_SUPPRESSED (on-side angle vetoed cadence gate): {fs.cadence_gate_suppressed_count}")

        # Speed-drop watchdog telemetry — surfaced compactly when active.
        if fs.speeddrop_win_start_count > 0 or fs.speeddrop_win_close_count > 0:
            print(f"  SPEED-DROP windows: opened={fs.speeddrop_win_start_count}  closed={fs.speeddrop_win_close_count}")
            if fs.speeddrop_win_close_reasons:
                reasons = ", ".join(f"{k}={v}" for k, v in fs.speeddrop_win_close_reasons.most_common())
                print(f"    close reasons: {reasons}")
            if fs.speeddrop_win_max_speeds:
                ms_stats = _stats(fs.speeddrop_win_max_speeds)
                print(f"    max_speed_kmh inside window: n={ms_stats['n']}  p50={ms_stats['p50']:.2f}  mean={ms_stats['mean']:.2f}  p95={ms_stats['p95']:.2f}  max={ms_stats['max']:.2f}")


def _print_payload_block(
    title: str,
    payloads: list[dict[str, str | float]],
    fields: tuple[str, ...] = (),
    highlight: bool = False,
):
    """
    Compact per-event payload printer for the incident-audit section.
    Silently skips when the payload list is empty so clean rides stay terse.
    `highlight=True` adds a leading "⚠ " marker for the smoking-gun events
    (currently ALERT_FAIL) so they jump off the page in a support triage.
    """
    if not payloads:
        return
    marker = "⚠ " if highlight else ""
    print(f"  {marker}{title} ({len(payloads)}):")
    for p in payloads:
        elapsed = p.get("elapsed_min", 0.0)
        try:
            elapsed_str = f"{float(elapsed):6.1f}m"
        except (TypeError, ValueError):
            elapsed_str = str(elapsed)
        if fields:
            kvs = []
            for k in fields:
                v = p.get(k)
                if v is not None and v != "":
                    kvs.append(f"{k}={v}")
            tail = "  ".join(kvs) if kvs else "(no payload fields)"
        else:
            tail = ", ".join(f"{k}={v}" for k, v in p.items() if k != "elapsed_min")
        print(f"    @{elapsed_str}  {tail}")


def _print_bucket(key: tuple[str, str, str, str], group: list[FileSummary]):
    device, profile, preset, version = key
    total_dur_min = sum(fs.duration_s for fs in group) / 60.0
    total_rows = sum(fs.rows_total for fs in group)
    total_periodic = sum(fs.periodic_count for fs in group)
    total_highmag = sum(fs.event_counts.get("HIGH_MAG", 0) for fs in group)
    total_impact_in = sum(fs.impact_in_count for fs in group)
    total_impact_tmo = sum(fs.impact_tmo_count for fs in group)
    total_crash = sum(fs.crash_confirmed_count for fs in group)
    grade_boost_pct = (
        100.0 * sum(fs.grade_boost_active_count for fs in group) / total_periodic
        if total_periodic
        else 0.0
    )
    hm_per_min = total_highmag / total_dur_min if total_dur_min > 0 else 0.0
    impact_in_per_hr = (total_impact_in / total_dur_min * 60.0) if total_dur_min > 0 else 0.0

    all_raw = [v for fs in group for v in fs.high_mag_raw]
    all_smooth = [v for fs in group for v in fs.high_mag_smooth]
    all_speed = [v for fs in group for v in fs.periodic_speed]
    all_accel_dev = [v for fs in group for v in fs.periodic_accel_dev]
    all_noise = [v for fs in group for v in fs.periodic_noise]
    all_high_mag_pairs = [pair for fs in group for pair in fs.high_mag_pairs]
    all_impact_in_pairs = [pair for fs in group for pair in fs.impact_in_pairs]
    all_speed_min_spd = [v for fs in group for v in fs.impact_tmo_speed_min_spd]

    tmo_reason_total: Counter[str] = Counter()
    for fs in group:
        tmo_reason_total.update(fs.impact_tmo_reasons)

    print(f"\n── device={device}  profile={profile}  preset={preset}  v{version}  (rides={len(group)}) ──")
    print(f"  total duration: {total_dur_min:6.1f} min   total rows: {total_rows}")
    print(f"  HIGH_MAG: total={total_highmag}  rate={hm_per_min:5.2f}/min")
    print(f"  IMPACT_IN: total={total_impact_in}  rate={impact_in_per_hr:5.2f}/h")
    if total_impact_in:
        tmo_pct = 100.0 * total_impact_tmo / total_impact_in
        print(f"  IMPACT_TMO: total={total_impact_tmo}  ({tmo_pct:.1f}% of IMPACT_IN)")
        if tmo_reason_total:
            reasons = ", ".join(f"{k}={v}" for k, v in tmo_reason_total.most_common())
            print(f"    reasons:        {reasons}")
    print(f"  CRASH_CONFIRMED: {total_crash}")
    print(f"  grade_boost active: {grade_boost_pct:5.1f}% of PERIODIC samples")
    print(f"  HIGH_MAG raw    (m/s²):")
    print(_fmt_stats(all_raw))
    print(f"  HIGH_MAG smooth (m/s²):")
    print(_fmt_stats(all_smooth))
    print(f"  PERIODIC speed (km/h):")
    print(_fmt_stats(all_speed))
    print(f"  PERIODIC accel_dev:")
    print(_fmt_stats(all_accel_dev))
    print(f"  PERIODIC noise:")
    print(_fmt_stats(all_noise))

    # ── v2.0.0 retro-projection on HIGH_MAG samples ─────────────────────────
    #
    # Asks: of all the HIGH_MAG samples this bucket observed (samples above
    # the 22 m/s² logging floor but below the *bucket-version* thresholds),
    # how many would have crossed each v2.0.0 preset's impact bar?
    #
    # Useful in two directions:
    #   • v1.2.0 buckets → "if these riders had run v2.0.0, how many fresh
    #     IMPACT_IN events would the new thresholds have produced?"
    #   • v2.0.0 buckets → "if we shipped MEDIUM instead of LOW, how many
    #     terrain spikes would have crossed the bar?"
    if all_high_mag_pairs:
        proj = _project_pairs(all_high_mag_pairs)
        total = len(all_high_mag_pairs)
        print(f"  v2.0.0 retro-projection — HIGH_MAG samples that would cross each preset:")
        for p in ("LOW", "MEDIUM", "HIGH"):
            c = proj[p]
            pct = 100.0 * c / total if total else 0.0
            smoothed_thr, peak_thr = V2_0_0_THRESHOLDS[p]
            print(f"    {p:<7s}: {c:4d} / {total:<4d}  ({pct:4.1f}%)   thr smooth>{smoothed_thr:.0f} or peak>{peak_thr:.0f}")

    # ── v2.0.0 retro-projection on IMPACT_IN events ─────────────────────────
    #
    # Asks: of the IMPACT_IN events this bucket actually fired (under its
    # own version's thresholds), how many would v2.0.0 still fire?
    # Conservative on the peak branch (raw is a lower bound for peak).
    if all_impact_in_pairs:
        proj = _project_pairs(all_impact_in_pairs)
        total = len(all_impact_in_pairs)
        print(f"  v2.0.0 retro-projection — IMPACT_IN events that v2.0.0 would still fire:")
        for p in ("LOW", "MEDIUM", "HIGH"):
            c = proj[p]
            pct = 100.0 * c / total if total else 0.0
            print(f"    {p:<7s}: {c:4d} / {total:<4d}  ({pct:4.1f}%)")

    # ── Headroom vs v2.0.0 thresholds ───────────────────────────────────────
    #
    # How far the p95 of observed HIGH_MAG values sits below each v2.0.0
    # threshold. A small or negative headroom signals a rider whose terrain
    # routinely brushes the impact bar — bandera roja for FP risk if they
    # switch to that preset.
    if all_raw or all_smooth:
        raw_p95 = _stats(all_raw)["p95"] if all_raw else 0.0
        smooth_p95 = _stats(all_smooth)["p95"] if all_smooth else 0.0
        print(f"  Headroom (HIGH_MAG p95 vs v2.0.0 thresholds):")
        for p in ("LOW", "MEDIUM", "HIGH"):
            smoothed_thr, peak_thr = V2_0_0_THRESHOLDS[p]
            print(f"    {p:<7s}:")
            print("      " + _headroom_line("raw   ", raw_p95, peak_thr).lstrip())
            print("      " + _headroom_line("smooth", smooth_p95, smoothed_thr).lstrip())

    # ── IMPACT_TMO why_no_silence=SPEED distribution ────────────────────────
    #
    # Shows the rider's actual minimum speed during the impact window when
    # the speed gate was the reason for not confirming. min_spd much higher
    # than crashConfirmSpeedKmh = "rider rode straight through it" → terrain.
    # min_spd close to crashConfirmSpeedKmh = "almost confirmed, near miss"
    # → worth investigating those rides individually.
    if all_speed_min_spd:
        s = _stats(all_speed_min_spd)
        print(f"  IMPACT_TMO reason=SPEED  min_spd during window (km/h):")
        print(f"  n={s['n']:<5d} min={s['min']:6.2f}  p50={s['p50']:6.2f}  mean={s['mean']:6.2f}  p95={s['p95']:6.2f}  max={s['max']:6.2f}")

    # ── CRASH_CONFIRMED detail (true positives — real crashes / drop tests) ─
    #
    # Always dump verbatim. These are the ground-truth events any future
    # tuning has to keep firing. If this section ever shows entries from a
    # ride the rider didn't actually crash on, that's a v2.0.0 false positive
    # that needs investigation.
    if total_crash:
        print(f"  CRASH_CONFIRMED events (verbatim, n={total_crash}):")
        for fs in group:
            for entry in fs.crash_confirmed_payloads:
                rel = _display_path(fs.path)
                elapsed = entry.get("elapsed_min", 0.0)
                kv = ", ".join(f"{k}={v}" for k, v in entry.items() if k != "elapsed_min")
                print(f"    • {rel} @ t≈{elapsed:.1f}min: {kv}")


def _print_aggregated(summaries: list[FileSummary], header: str):
    buckets: dict[tuple[str, str, str, str], list[FileSummary]] = defaultdict(list)
    for fs in summaries:
        buckets[_bucket_key(fs)].append(fs)

    print("\n" + "=" * 88)
    print(f" {header}")
    print("=" * 88)
    if not buckets:
        print(" (no logs in this cohort)")
        return
    for key in sorted(buckets):
        _print_bucket(key, buckets[key])


# ─────────────────────────────────────────────────────────────────────────────
# Main

def _med_p90(xs: list[float]) -> str:
    if not xs:
        return "n/a"
    # Linear-interpolated p90 (inclusive): n=10 no longer reports the max.
    p90 = statistics.quantiles(xs, n=10, method="inclusive")[8] if len(xs) > 1 else xs[0]
    return f"median {statistics.median(xs):.0f}s  p90 {p90:.0f}s  (n={len(xs)})"


def pacing_summary(paths: list[Path]) -> None:
    """Per-session pacing report; prints nothing when no PACE_* row exists."""
    out: list[str] = []
    covs: list[float] = []
    for path in paths:
        rows = [r for r in _row_iter(path) if r[2].startswith("PACE_")]
        if not rows:
            continue
        by: dict[str, list] = defaultdict(list)
        for ts, el, ev, d in rows:
            by[ev].append((el, d))
        out.append(f"\n  session {path.name}")
        reasons = lambda ev: dict(Counter(d.get("reason", "?") for _, d in by[ev]))
        out.append(f"    lifecycle: PACE_START {reasons('PACE_START')}  PACE_STOP {reasons('PACE_STOP')}  "
                   f"PACE_RESET {reasons('PACE_RESET')}  PACE_END {len(by['PACE_END'])}")
        sess_cov = [c for _, d in by["PACE_END"] if (c := _to_float(d.get("power_cov"))) is not None]
        covs += sess_cov
        out.append(f"    PACE_END power_cov: {sess_cov or 'none'}")
        routes = by["PACE_ROUTE"]
        out.append(f"    routes: {len(routes)}  src: {dict(Counter(d.get('src', '?') for _, d in routes))}")
        kn = sum(_to_float(d.get("karoo_n")) or 0 for _, d in routes)
        ko = sum(_to_float(d.get("karoo_ok")) or 0 for _, d in routes)
        out.append(f"    karoo_n={kn:.0f} karoo_ok={ko:.0f}")
        pos = by["PACE_POS"]
        untr = Counter(d.get("reason", "?") for _, d in pos if d.get("trusted") == "false")
        pct = 100.0 * sum(untr.values()) / len(pos) if pos else 0.0
        out.append(f"    PACE_POS untrusted: {pct:.0f}% of {len(pos)}  by reason: {dict(untr)}")
        adv = by["PACE_ADV"]
        if adv:
            end = by["PACE_END"]
            mov_s = _to_float(end[-1][1].get("moving_s")) if end else None
            basis = "moving" if mov_s else "logged"
            if not mov_s:
                mov_s = adv[-1][0] - adv[0][0]
            hrs = mov_s / 3600.0 if mov_s and mov_s > 0 else None
            states = [d.get("state") for _, d in adv]
            changes = sum(1 for a, b in zip(states, states[1:]) if a != b)
            wa = len({d.get("key") for _, d in adv if d.get("would_alert") == "true"})
            live = any(d.get("live") == "true" for _, d in adv)
            wa_tag = " (live)" if live else " (shadow: not a bound on live alerts \u2014 live may re-fire a key when it worsens)"
            sup_tag = " (live)" if live else " (shadow: arbiter fires not recorded \u2014 pacing_rate/repeat cannot appear)"
            per_h = (lambda n: f"{n / hrs:.1f}/h ({basis} h)") if hrs else (lambda n: "n/a")
            out.append(f"    PACE_ADV: state changes {changes} = {per_h(changes)}")
            out.append(f"    would_alert distinct candidate keys{wa_tag}: {wa} = {per_h(wa)}")
            out.append(f"    suppressed_by{sup_tag}: {dict(Counter(d.get('suppressed_by', '?') for _, d in adv if d.get('would_alert') == 'false'))}")
            byp = Counter(d.get("bypass") for _, d in adv if d.get("bypass") not in (None, "none", "na"))
            out.append(f"    bypass (rule waived, live only): {dict(byp) or 'none'}")
            # Ease-off cue followed by its own block's CONSERVE / HIGH_MARGIN (would_alert, shadow or live).
            wa_keys = [d.get("key", "") for _, d in adv if d.get("would_alert") == "true"]
            cue_blocks = {k.split("#", 1)[1] for k in wa_keys if k.startswith("INTENSITY#")}
            follow = {k.split("#", 1)[1] for k in wa_keys if k.startswith(("CONSERVE#", "HIGH_MARGIN#"))} & cue_blocks
            out.append(f"    ease-off cue blocks: {len(cue_blocks)}  then own-block CONSERVE/HIGH_MARGIN: {len(follow)}")
        wall = by["PACE_WALL"]
        if wall:
            listed = [[w.split(":") for w in d.get("walls", "").split(";") if w] for _, d in wall if d.get("phase") == "route"]
            down = lambda g: (_to_float(g) or 0) < 0
            out.append(f"    PACE_WALL per route load (ramps, descents; first 24): {[(sum(not down(w[-1]) for w in r), sum(down(w[-1]) for w in r)) for r in listed]}  total n: {[d.get('n') for _, d in wall if d.get('phase') == 'route']}")
            for _, d in wall:
                if d.get("phase") == "warn":
                    out.append(f"      {'descent' if down(d.get('max')) else 'ramp'} @{d.get('wall')} m: {d.get('dist_m')} m ahead at {d.get('speed')} km/h, "
                               f"len {d.get('len_m')} avg {d.get('avg')} max {d.get('max')}  shown={d.get('shown')} suppressed_by={d.get('suppressed_by')}")
        fuel = by["PACE_FUEL"]
        if fuel:
            out.append(f"    PACE_FUEL reasons: {dict(Counter(d.get('reason', '?') for _, d in fuel if d.get('block') != 'na'))}")
            ov = [d for _, d in fuel if d.get("overlap")]
            out.append(f"    double 'eat' (carb reminder < 15 min after a fuel hint): {len(ov)}"
                       + (f"  since_hint_s: {[d.get('since_hint_s') for d in ov]}" if ov else ""))
        errs = []
        for _, d in by["PACE_CLIMB"]:
            p_, a_ = _to_float(d.get("pred_s_first")), _to_float(d.get("actual_s"))
            if d.get("phase") == "start" and p_ is not None and a_ is not None:
                errs.append(abs(p_ - a_))
        out.append(f"    PACE_CLIMB |pred_s_first - actual_s|: {_med_p90(errs)}")
        ease = [d for _, d in by["PACE_CLIMB"] if d.get("phase") == "ease"]
        after = [(d.get("block"), d.get("after_ease_w")) for _, d in by["PACE_CLIMB"] if _to_float(d.get("after_ease_w")) is not None]
        if ease:
            out.append(f"    in-climb ease cue (shadow): {[(d.get('block'), d.get('p3_w'), d.get('cap_w')) for d in ease]}  (block, p3_w, cap_w)"
                       f"  after_ease_w: {after or 'none'}")
        knees = [d.get("kjkg_at_drift5") for _, d in by["PACE_END"] if _to_float(d.get("kjkg_at_drift5")) is not None]
        out.append(f"    PACE_END kjkg_at_drift5 (knee calibration): {knees or 'none'}")
    if covs:
        xs = sorted(covs)
        out.append(f"\n  power_cov over PACE_END rows (n={len(xs)}): min {xs[0]:.2f}  median {statistics.median(xs):.2f}  "
                   f"max {xs[-1]:.2f}  <0.90: {sum(1 for c in xs if c < 0.90)}")
    if out:
        print("\n" + "=" * 88 + "\n Pacing advisor" + "\n" + "=" * 88)
        print("\n".join(out))


def _discover(root: Path) -> list[Path]:
    if not root.exists():
        return []
    return sorted(p for p in root.rglob("*.csv") if p.is_file())


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description="Aggregate KSafe calibration CSV logs.")
    ap.add_argument("paths", nargs="*", help="Specific CSV files to analyse. Defaults to all CSVs under --root.")
    ap.add_argument("--root", type=Path, default=DEFAULT_ROOT, help=f"Root directory to scan recursively (default: {DEFAULT_ROOT.relative_to(REPO_ROOT)}).")
    args = ap.parse_args(argv)

    paths = [Path(p) for p in args.paths] if args.paths else _discover(args.root)
    if not paths:
        print(f"No CSV files found (looked under {args.root}).", file=sys.stderr)
        return 1

    summaries: list[FileSummary] = []
    for p in paths:
        if not p.exists():
            print(f"⚠️  skip (missing): {p}", file=sys.stderr)
            continue
        fs = FileSummary(p)
        try:
            fs.absorb()
        except Exception as e:  # noqa: BLE001
            print(f"⚠️  failed to parse {p}: {e}", file=sys.stderr)
            continue
        if fs.rows_total == 0:
            print(f"⚠️  skip (empty/not a KSafe log): {p}", file=sys.stderr)
            continue
        summaries.append(fs)

    if not summaries:
        print("No usable logs after parsing.", file=sys.stderr)
        return 1

    _print_per_file(summaries)

    # Partition: legacy = no app_version, no device, or pre-state-machine schema
    # (every IMPACT_TMO `?`). Legacy logs contaminate aggregated stats because
    # they predate the state-machine refactor — their IMPACT_TMO entries lack
    # `why_no_silence` and their PERIODIC rows lack `noise`. Keep them as a
    # diagnostic-only cohort.
    primary = [fs for fs in summaries if not fs.is_legacy]
    legacy = [fs for fs in summaries if fs.is_legacy]

    _print_aggregated(primary, "Aggregated by (device, profile, preset, app_version)")
    if legacy:
        _print_aggregated(
            legacy,
            "Legacy cohort (no version/device or pre-state-machine schema — diagnostic only)",
        )

    pacing_summary([fs.path for fs in summaries])

    print("\n" + "=" * 88)
    tiny = sum(1 for fs in summaries if fs.is_tiny)
    print(
        f" Parsed {len(summaries)} logs  ·  primary: {len(primary)}  ·  legacy: {len(legacy)}"
        f"  ·  tiny (≤5 rows): {tiny}"
    )
    print("=" * 88)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
