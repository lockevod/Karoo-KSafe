# Pacing advisor (beta)

Optional, **on by default**, guidance only. Enable it in the Settings tab, section **Pacing advice (beta)** (above FIT export). There are no other settings: FTP, weight and HR/power zones come from your Karoo rider profile, and W′ uses a default by bike type (15 kJ road/gravel, 20 kJ MTB, from the ride profile's routing preference).

## Requirements
Every alert needs a **route loaded** on the Karoo. Without a trusted GPS fix, or when you are off-route, there is no advice. What else each alert needs:

| Alert | Needs |
|---|---|
| **Save it for the climb** / **Save energy** (Conserva) | A power meter **or** a heart-rate strap. With HR only the work is estimated: wider margin, no watts ceiling |
| **Ease off before the climb** (Suelta antes del puerto) | A heart-rate strap + HR zones in your Karoo rider profile |
| **High margin** (Margen alto) | A power meter |
| **Recover before the climb** (Recupera antes de subir) | A power meter + FTP in your Karoo rider profile |
| **Good moment to eat** (Buen momento para comer) | Carb tracking on (no power needed) |
| **Steep ramp ahead** (Rampa X %) | Only the route (no sensor needed) |
| **Steep descent ahead** (Bajada X %) | Only the route (no sensor needed) |

The HR-only estimate also needs **age and sex** (Carbs tab → Rider physiology) and your **weight** in the Karoo rider profile, and HR for at least 90 % of the moving time. With a power meter sending, the work always comes from power, never from HR.

## How it works
It looks at the climbs ahead — the Karoo route climbs, confirmed against the route elevation; on reversed routes KSafe detects climbs itself — and at your measured state: accumulated work, HR/power drift on steady efforts and W′ balance. It also learns your speed per gradient from your rides (stored locally on the Karoo) to time the alerts.

The work left is projected from the terrain. Climbing is priced by physics (lifting you and a 10 kg bike); the flat, by the work you have needed per kilometre so far; descents count as free. So a hard opening climb is not read as the pace of the whole ride, and a fast flat start does not inflate the climbs ahead. Without route elevation it uses your mean power over the time left.

Without power, accumulated work is estimated from heart rate (Keytel, HR + age + sex + weight — the same formula as the carb tracker), reading 1 kcal burned as about 1 kJ of work. Being an estimate, it raises Conserva only when the projection is 10 % past the limit; drift, High margin and W′ stay power-only. Once a ride has had about a minute of power, the heart-rate estimate is not used for the rest of it: the two scales differ, and a short dropout would raise a false Conserva.

The ease-off cue is separate and works with or without power: when your mean HR over the last 5 moving minutes is at or above the lower bound of your Karoo HR zone 4, a climb is about 5 min ahead and over 40 % of the ride is left. It is not raised for a climb already flagged Conserva or High margin.

The steep-ramp warning is separate too and needs no sensor. KSafe scans the route elevation for ramps of **≥ 13 % over 100 m** or **≥ 16 % over 50 m** (the route elevation is smoother than the road, so a real 20 % ramp can read under 15 %). Ramps less than 100 m apart count as one. It warns once per ramp, about **30 s before it at your current speed**, whether you arrive descending or climbing. When you are slow it warns within the last 100 m instead. It never warns once you are on the ramp, or for a ramp more than 600 m away.

**Steep descents** *(v2.5)* get the same warning with the same limits and the same timing. A long descent is one warning, given before its start (steep stretches more than 100 m apart warn separately); the title carries its steepest 50 m, which may come later. A ramp and a descent back to back warn one after the other. A descent in the first metres of the route is not warned: there is no time.

With calibration logging on, KSafe also evaluates an ease-off cue **inside** a climb (W′ under 60 % and the last 3 min of power would empty it before the top). It is only logged for now, never shown.

## Alerts
| Alert | Meaning |
|---|---|
| **Save it for the climb** / **Save energy** (Conserva) | Save energy for the climb ahead; with power, a watts ceiling when it is a plausible ease-off |
| **Ease off before the climb** (Suelta antes del puerto) | Your HR has been high (zone 4+) going into a climb: ease the pace |
| **High margin** (Margen alto) | You have margin. Descriptive; it never tells you to push |
| **Recover before the climb** (Recupera antes de subir) | W′ is low before a climb |
| **Good moment to eat** (Buen momento para comer) | Fuel hint before a climb (when carb tracking is on) |
| **Pace OK** (Ritmo correcto) | You are leaving conserve |
| **Steep ramp ahead** (indigo, rising-slope icon: "Rampa 19 %" / "19% ramp") | A steep ramp is about 30 s ahead. The title is its steepest 50 m; below, the distance to it, its length and average grade ("En 250 m: 400 m, media 14 %" / "In 250 m: 400 m, avg 14%") |
| **Steep descent ahead** (teal, falling-slope icon: "Bajada 19 %" / "19% descent") | The same for a steep descent |

Alerts are rare:
- Pacing and W′ alerts keep at least 3 min from any other KSafe alert.
- At most one pacing alert at a time, and at most one per 10 min (a harder later climb may come after 3 min; so may that climb's Conserva / High margin after an ease-off cue).
- No double "eat": the fuel hint is skipped when the carb tracker reminded you in the last 15 min or a timed carb reminder is due within 15 min. Once shown, the hint counts as the carb deficit reminder: that reminder's interval restarts from the hint, so the next carb reminder comes at most one interval (your setting, longer only if you ignored several reminders) after it.
- Once per climb.
- The steep ramp / descent warning is the exception, because it is about the terrain right ahead. Only an SOS or a recent medical alert holds it back (a heart-rate drift warning does not), and it holds other alerts back for just 20 s.
- Never while stopped or off-route, never during an SOS, countdown or SOS retry, nor within 3 min after it.

Advice is withheld when data is missing or stale.

## Reserve data field
`CONS` / `OK` / `MARGIN` / `W′!`, with W′ % or km to the next climb as a hint. Grey `OFF` when the switch is off; `---` while waiting for data. With HR only it shows `CONS` / `OK` (once the HR estimate is usable) and km to the next climb; `MARGIN` and W′ need power.

## Limits
Beta: thresholds are initial values and will be calibrated from calibration logs. Guidance only, not coaching.

No descent warning does not mean an easy descent: KSafe knows the grade, not the surface or the bends.

Steep ramps and descents are only as good as the route's elevation data. A kick shorter than the spacing of its elevation points can be averaged out and missed. A ramp averaging over 40 % is treated as a data error (bridge, tunnel) and ignored.

## Privacy
Everything runs on the Karoo. With calibration logging on, the advisor also runs in shadow and writes `PACE_*` rows, which travel with the anonymous calibration log — see [calibration-logging.md](calibration-logging.md).
