package com.dmitry.obd2prolink

import android.content.Context

object AppConfig {
    const val PREFS_NAME = "obd2_pro_link_prefs"
    const val DEFAULT_DRIVE_URL =
        "https://script.google.com/macros/s/AKfycbz1hGnF56n-N6ebow9QNXd0KwS22C2-o1OJPTUDHN9yHNXzlkL-B2PsaLobKa5nPT0k/exec"
    // Opt-in anonymous telemetry backend (Supabase). The publishable key is public by design:
    // tables have RLS on and no grants to public roles; the app can only call these two functions.
    const val TELEMETRY_BASE_URL = "https://clckvuwcxfotwgmcvxfh.supabase.co/functions/v1"
    const val TELEMETRY_PUBLISHABLE_KEY = "sb_publishable_XvALcKIGiNFTZ8GINGCB7Q_3q6DJzOv"
    const val TELEMETRY_CONSENT_VERSION = "2026-12-05"

    const val DEFAULT_CAR_KEYWORDS =
        "ELANTRA,HYUNDAI,SUBARU,LEGACY,MB BLUETOOTH,MERCEDES,HANDSFREELINK,HONDA,IOS-VLINK"
    const val DEFAULT_DURATION_MIN = 20

    // Verified Vgate iCar Pro BLE GATT UUIDs
    const val VGATE_DEVICE_HINT = "IOS-Vlink"
    const val VGATE_SERVICE_UUID = "e7810a71-73ae-499d-8c15-faa9aef0c3f2"
    const val VGATE_CHAR_UUID = "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    fun isAutoStartEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean("auto_start", true)

    fun setAutoStartEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("auto_start", enabled).apply()
    }

    fun getDurationMinutes(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt("duration_min", DEFAULT_DURATION_MIN).coerceIn(1, 180)

    fun setDurationMinutes(ctx: Context, min: Int) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putInt("duration_min", min.coerceIn(1, 180)).apply()
    }

    fun getDriveUrl(ctx: Context): String =
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("drive_url", DEFAULT_DRIVE_URL)?.trim().orEmpty()
            .ifEmpty { DEFAULT_DRIVE_URL }

    fun setDriveUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("drive_url", url.trim()).apply()
    }

    fun getCarKeywords(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("car_keywords", DEFAULT_CAR_KEYWORDS) ?: DEFAULT_CAR_KEYWORDS
        return raw.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
    }

    fun setCarKeywords(ctx: Context, raw: String) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("car_keywords", raw.trim()).apply()
    }

    fun identifyFleetVehicle(vin: String?): String {
        val v = vin?.uppercase().orEmpty()
        return when {
            v.startsWith("KMHLN4DJ") -> "2024 Hyundai Elantra Hybrid Limited"
            v.startsWith("4S3BNAN") -> "2015 Subaru Legacy 2.5i Limited"
            v.startsWith("WDDHF8JB") -> "2016 Mercedes-Benz E350 4Matic"
            v.startsWith("2HKRW1") || v.startsWith("5J6RW1") || v.startsWith("7FARW1") || v.startsWith("JHLRW1") -> "2017 Honda CR-V 1.5T FWD"
            v.startsWith("2HKRW2") || v.startsWith("5J6RW2") || v.startsWith("7FARW2") || v.startsWith("JHLRW2") -> "2017 Honda CR-V 1.5T AWD"
            v.startsWith("2HKRW5") || v.startsWith("5J6RW5") || v.startsWith("7FARW5") || v.startsWith("JHLRW5") -> "2017 Honda CR-V 2.4L FWD"
            v.startsWith("2HKRW6") || v.startsWith("5J6RW6") || v.startsWith("7FARW6") || v.startsWith("JHLRW6") -> "2017 Honda CR-V 2.4L AWD"
            v.startsWith("2HKRW") || v.startsWith("5J6RW") || v.startsWith("7FARW") || v.startsWith("JHLRW") -> "2017 Honda CR-V"
            v.startsWith("2HKRM") || v.startsWith("5J6RM") || v.startsWith("JHLRM") -> "2015 Honda CR-V"
            v.length >= 10 -> decodeGenericVin(v)
            v.length >= 8 -> "Vehicle ($v)"
            else -> "Fleet Vehicle"
        }
    }

    fun getSavedScannerAddresses(ctx: Context): Set<String> {
        val raw = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("saved_scanner_macs", "") ?: ""
        return raw.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    }

    fun addSavedScannerAddress(ctx: Context, mac: String) {
        val clean = mac.trim().uppercase()
        if (clean.isEmpty()) return
        val cur = getSavedScannerAddresses(ctx).toMutableSet()
        cur.add(clean)
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("saved_scanner_macs", cur.joinToString(",")).apply()
    }

    /**
     * Google Drive sync sends drive logs to the owner's personal Drive (the developer's Apps Script),
     * so it is OFF for new installs. Phones that already synced to Drive before 2026-12-07 (the
     * owner's own phones) keep it on. Claude 2026-12-07.
     */
    fun isCloudSyncEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (p.contains("cloud_sync_enabled")) return p.getBoolean("cloud_sync_enabled", false)
        val legacy = runCatching { ObdLocalDb(ctx).use { it.hasUsedDriveSync() } }.getOrDefault(false)
        p.edit().putBoolean("cloud_sync_enabled", legacy).apply()
        return legacy
    }

    fun setCloudSyncEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean("cloud_sync_enabled", enabled).apply()
    }

    private fun decodeGenericVin(v: String): String {
        val yrMap = mapOf(
            'A' to 2010, 'B' to 2011, 'C' to 2012, 'D' to 2013, 'E' to 2014,
            'F' to 2015, 'G' to 2016, 'H' to 2017, 'J' to 2018, 'K' to 2019,
            'L' to 2020, 'M' to 2021, 'N' to 2022, 'P' to 2023, 'R' to 2024,
            'S' to 2025, 'T' to 2026, 'V' to 2027
        )
        val yr = yrMap[v[9]]?.toString() ?: ""
        val wmi = v.substring(0, 3)
        val make = when {
            wmi in setOf("1HG", "2HG", "2HK", "5J6", "7FA", "JHM", "JHL", "19U", "5FN", "5FP") -> "Honda"
            wmi in setOf("KMH", "5NP", "KM8") -> "Hyundai"
            wmi in setOf("KNA", "KND", "5XY") -> "Kia"
            wmi in setOf("4T1", "4T3", "5TD", "JTD", "JTE", "JTM", "2T1", "2T3", "JTJ") -> "Toyota"
            wmi in setOf("4S3", "4S4", "JF1", "JF2") -> "Subaru"
            wmi in setOf("WDD", "WDB", "W1K", "W1N", "4JG", "55S") -> "Mercedes-Benz"
            wmi in setOf("WBA", "WBS", "5UX", "5YM") -> "BMW"
            wmi in setOf("1FA", "1FM", "1FT", "2FM", "3FA") -> "Ford"
            wmi in setOf("1G1", "1GC", "1GN", "2G1", "3GC") -> "Chevrolet"
            wmi in setOf("1GT", "1GK") -> "GMC"
            wmi in setOf("1C4", "1J4", "1C6", "2C3", "3C6") -> "Jeep/Stellantis"
            wmi in setOf("1N4", "1N6", "3N1", "5N1", "JN1", "JN8", "KNM") -> "Nissan"
            wmi in setOf("JM1", "JM3", "3MZ") -> "Mazda"
            wmi in setOf("1VW", "3VW", "WVW", "WAU", "WA1") -> "VW/Audi"
            wmi in setOf("5YJ", "7SA", "XP7") -> "Tesla"
            wmi in setOf("YV1", "YV4") -> "Volvo"
            else -> ""
        }
        // A few common model codes (VIN characters 1-5) so cars outside the family fleet get a real model name.
        val model = when {
            v.startsWith("5FNRL") -> "Odyssey"
            v.startsWith("5FNYF") || v.startsWith("5FNYG") -> "Pilot"
            v.startsWith("1HGCP") || v.startsWith("1HGCR") || v.startsWith("1HGCV") -> "Accord"
            v.startsWith("19XFB") || v.startsWith("2HGFB") || v.startsWith("2HGFC") || v.startsWith("19XFC") -> "Civic"
            v.startsWith("5J6RE") || v.startsWith("2HKRE") -> "CR-V"
            // Nissan: model code is VIN characters 4-6 (Claude 2026-12-11, after a 2017 Rogue logged as "2017 Nissan")
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) in setOf("AT2", "AS5", "BT3") -> "Rogue"
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) == "BJ1" -> "Rogue Sport"
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) in setOf("AL3", "BL4", "CL4") -> "Altima"
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) in setOf("AB7", "BB7", "AB8") -> "Sentra"
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) == "AZ2" -> "Murano"
            make == "Nissan" && v.length >= 6 && v.substring(3, 6) in setOf("DR2", "DR3") -> "Pathfinder"
            else -> ""
        }
        val label = listOf(yr, make, model).filter { it.isNotEmpty() }.joinToString(" ")
        return if (label.isNotEmpty()) "$label ($v)" else "Vehicle ($v)"
    }


    fun getCarAutoParams(ctx: Context, carKey: String = "default"): List<String> {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val safeKey = carKey.lowercase(java.util.Locale.US).replace(Regex("[^a-z0-9_]"), "").ifEmpty { "default" }
        val raw = prefs.getString("car_auto_params_$safeKey", null)
            ?: prefs.getString("car_auto_params", "auto")
            ?: "auto"
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(6)
    }

    fun setCarAutoParams(ctx: Context, csv: String, carKey: String = "default") {
        val safeKey = carKey.lowercase(java.util.Locale.US).replace(Regex("[^a-z0-9_]"), "").ifEmpty { "default" }
        val clean = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.take(6).joinToString(",")
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("car_auto_params_$safeKey", clean.ifEmpty { "auto" }).apply()
    }

    /** Per-vehicle saved Vehicle Controls JSON (toggles default OFF on fresh install). */
    fun getVehicleControlsJson(ctx: Context, vinOrKey: String): String {
        val safeKey = vinOrKey.uppercase(java.util.Locale.US).replace(Regex("[^A-Z0-9_]"), "").ifEmpty { "DEFAULT" }
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString("vehicle_controls_$safeKey", "{}") ?: "{}"
    }

    fun setVehicleControlsJson(ctx: Context, vinOrKey: String, json: String) {
        val safeKey = vinOrKey.uppercase(java.util.Locale.US).replace(Regex("[^A-Z0-9_]"), "").ifEmpty { "DEFAULT" }
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString("vehicle_controls_$safeKey", json.ifBlank { "{}" }).apply()
    }

    /** Returns list of active (featureId, canHeader, hexPayload) overrides enabled for this vehicle. */
    fun getActiveOverridesForVehicle(ctx: Context, vin: String, vehicleName: String): List<Triple<String, String, String>> {
        val keysToCheck = mutableListOf<String>()
        val v = vin.uppercase(java.util.Locale.US).trim()
        if (v.length >= 8) keysToCheck.add(v)
        val n = vehicleName.lowercase(java.util.Locale.US)
        val gmPrefixes = listOf("1GC", "2GC", "3GC", "1GN", "1GT", "2GT", "3GT", "1GY")
        if (gmPrefixes.any { v.startsWith(it) } ||
            listOf("silverado", "sierra", "tahoe", "yukon", "suburban", "escalade", "avalanche", "chevy", "chevrolet", "gmc").any { n.contains(it) }) {
            keysToCheck.add("GM_V8_AFM")
        }
        val out = mutableListOf<Triple<String, String, String>>()
        val seen = mutableSetOf<String>()
        for (k in keysToCheck) {
            val raw = getVehicleControlsJson(ctx, k)
            if (raw.length <= 2) continue
            runCatching {
                val obj = org.json.JSONObject(raw)
                val it = obj.keys()
                while (it.hasNext()) {
                    val fid = it.next()
                    if (seen.contains(fid)) continue
                    val item = obj.optJSONObject(fid) ?: continue
                    val enabled = item.optBoolean("enabled", false)
                    val hex = item.optString("hex", "").uppercase(java.util.Locale.US).replace(Regex("[^0-9A-F]"), "")
                    val hdr = item.optString("header", "7E0").uppercase(java.util.Locale.US).replace(Regex("[^0-9A-F]"), "").ifEmpty { "7E0" }
                    if (enabled && hex.length >= 2) {
                        seen.add(fid)
                        out.add(Triple(fid, hdr, hex))
                    }
                }
            }
        }
        return out
    }
}
