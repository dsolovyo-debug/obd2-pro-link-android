# Multi-Make Vehicle Controls & Bi-Directional Research Catalog

Updated: **2026-12-07**  
Machine-readable companion: `docs/vehicle-controls-catalog.json`

> **Mandatory App Disclaimer (show on every experimental control card):**  
> *"Experimental — not guaranteed to work on every year, trim, or ECU firmware. Use at your own risk (parked, ignition ON unless noted). Please report whether this worked; if you opted into anonymous sharing, the ECU's response code is logged automatically to improve compatibility."*

---

## 1. How Auto-Outcome Detection + Crowdsourced Verification Works

Every UDS / GMLAN command returns a deterministic response frame, so the app can **automatically classify success or failure** without relying solely on manual user reports:

| ECU Response | Auto-Outcome Tag | Meaning |
|---|---|---|
| Starts with `expected_positive_prefix` (`6E`, `71`, `7B`, `EE`) | `positive` | ECU accepted the command |
| `7F <svc> 33` or `7F <svc> 35` | `nrc_security` | ECU requires `$27` seed-key unlock or physical SGM bypass |
| `7F <svc> 11` / `12` / `31` | `nrc_unsupported` | Service, sub-function, or DID/Routine ID not on this trim/firmware |
| `7F <svc> 22` | `nrc_conditions` | Preconditions not met (not in Park, engine running, low voltage) |
| `NO DATA` / timeout | `no_data` | Wrong CAN header or module absent on this bus |

When a user has opted into **Share anonymous car data**, the app POSTs one anonymous row to Supabase (`control-outcome` Edge Function → `vehicle_control_outcomes` table, zero PII: 11-char VIN prefix, make/model/year, `feature_id`, `auto_outcome`, `nrc_hex`, and optional user tap `worked` / `did_not_work`). Once a feature hits e.g. **5+ auto-positive & user-confirmed runs** on a given year/model, we promote it from `experimental` to `verified`!

---

## 2. Publicly Documented Controls by Make

| Platform | Feature | ECU / Header | Command / Block | Security Gate | Status |
|---|---|---|---|---|---|
| **Toyota / Lexus** | Reverse Beep → Single Beep | `7C0` (`7C8`) | Read `21 AC` → Write `3B AC 40` (revert `3B AC 00`) | None (2010–2022) | `community_documented` |
| **Toyota / Lexus** | Driver/Pass Seatbelt Chime | `7C0` (`7C8`) | Read `21 A7` → Write `3B A7 C0` (revert `3B A7 00`) | None (2010–2022) | `community_documented` |
| **Ford / Lincoln / Mazda** | Auto Start-Stop Disable (BMS) | BCM `726` + IPC `720` | `726-48-02 x0xx xxxx xxxx` (+ `720-01-01 xxxx 1xxx xxxx`) | AsBuilt checksum | `community_documented` |
| **Ford / Lincoln / Mazda** | Exit Double-Honk Disable | BCM `726` | `726-41-02 xxx0 xxxx xxxx` | AsBuilt checksum | `community_documented` |
| **Ford / Lincoln / Mazda** | Bambi Mode (Fogs + High Beams) | BCM `726` | `726-27-01 xxxx xxx0 01xx` | AsBuilt checksum | `community_documented` |
| **GM (Gen IV/V)** | AFM/V4 Inhibit (Keep-Alive) | ECM `7E0` (`7E8`) | `$AE` / `$31` keep-alive + `3E 00` (release `AE 00`) | Seed-key / sniff; 2019+ Global B blocked | `requires_sniff` |
| **GM (Gen IV/V)** | Cooling Fan / Fuel Pump Active Test | ECM `7E0` | GMLAN `$AE` / UDS `$2F` | None or `$27` | `requires_sniff` |
| **VW / Audi (MQB)** | Needle Sweep (Staging) | Cluster `714` (`77E`) | Long Coding `22 06 00` → `2E 06 00` Byte 1 Bit 0 = 1 | SFD on 2021+ | `community_documented` |
| **VW / Audi (MQB)** | Auto Start-Stop (Voltage Trick) | Gateway `710` (`77A`) | Adaptation Start/Stop Voltage Limit → `12.1V` | `$27` / SFD on 2020+ | `experimental_unverified` |
| **BMW / MINI** | 12V Battery Registration | DME/BDC `6F1` | Extended addressing + `31 01 [RID]` | `$27` | `experimental_unverified` |
| **Hyundai / Kia / Genesis** | EPB Service Mode / 12V BMS Reset | EPB `7D1` / BCM `7A0` | `10 03` + `31 01 [RID]` | `$27` | `requires_sniff` |
| **Honda / Acura** | EPB Brake Maintenance Mode | VSA/EPB `7B0` | `10 03` + `31 01 [RID]` | None or `$27` | `requires_sniff` |
| **Subaru** | EPB Pad Replacement Mode | EPB `7B0` | `10 03` + `31 01 [RID]` | None or `$27` | `requires_sniff` |
| **Mercedes-Benz** | ASSYST PLUS Service Reset | IC / ZGW | `10 03` + `31 01 [RID]` | `$27` | `requires_sniff` |
| **Chrysler / Jeep / Ram** | EPB Service Mode | ABS/EPB `744` | `10 03` + `31 01 [RID]` | SGM cable required 2018+ | `experimental_unverified` |

---

## 3. Fastest High-Impact Rollout Order
1. **Tier 1 (Zero seed-key, works over standard BLE ELM327 today):** Toyota/Lexus `7C0` (`21/3B` reverse beep & seatbelt chime) + Ford/Mazda AsBuilt read-modify-checksum-write engine (`726` BCM).
2. **Tier 2 (Sniffed with Dmitry's ICON T10 + Y-splitter):** Hyundai Elantra Hybrid EPB/BMS, 2017 Honda CR-V EPB, 2015 Subaru Legacy EPB, 2016 Mercedes E350 ASSYST, and GM Gen IV/V AFM keep-alive.
3. **Tier 3 (Crowdsourced via `control-outcome`):** Expose experimental controls behind the risk acknowledgment + auto-outcome logging + Worked / Didn't work buttons so real users validate trims we don't own.

## In-app tiers (v5.6.0, Claude 2026-12-07)

The app's `CONTROL_TIERS` map decides who sees each feature:

| Tier | Who sees it | How it runs |
|---|---|---|
| Check my car | Everyone with a matching car | Read-only probe per module (e.g. `21 AC` on 7C0, `22 F1 88` on Ford BCM 726, GMLAN `1A 90`). Changes nothing. Result logged to `vehicle_control_outcomes` as `probe:<feature_id>` when the user shares anonymous data. |
| Labs | Everyone, after turning on the Labs switch | Reversible comfort settings only. Reads the byte, saves the original per car on the phone, sets only the feature's bit, writes, reads back to verify. Revert writes the saved original. Today: Toyota reverse single beep (7C0 byte AC, bit 0x40). |
| Experimental | Everyone, after a two-checkbox at-your-own-risk unlock | Service routines, keep-alives and anything that needs a pasted frame (EPB, start-stop, AFM, battery registration, Ford AsBuilt, VW coding). |
| Owner only | Developer mode | Safety-warning changes (Toyota seatbelt chime). |

Every write (Labs or Experimental) first reads speed (`01 0D`) and runs only at exactly 0 mph.
Promote a feature (e.g. Experimental -> Labs) once `control_success_rates` shows real cars succeeding.
