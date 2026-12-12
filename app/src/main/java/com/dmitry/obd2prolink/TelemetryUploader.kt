package com.dmitry.obd2prolink

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Sends a one-per-drive summary to the Supabase "ingest" function, only after the user has said yes
 * ("Share anonymous car data"). The server keeps 11 VIN characters, rounds the odometer to thousands
 * and stores min/max/average per signal; no location, no raw rows. Failed sends wait in a small
 * folder and go out with the next drive. Claude 2026-12-07.
 */
object TelemetryUploader {
    private const val KEY_INSTALL = "install_id"
    private const val KEY_CONSENT_VER = "telemetry_consent_version"
    private const val KEY_CONSENT_AT = "telemetry_consented_at"
    private const val MAX_QUEUE = 50

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)

    fun installId(ctx: Context): String {
        val p = prefs(ctx)
        p.getString(KEY_INSTALL, null)?.let { return it }
        val id = UUID.randomUUID().toString()
        p.edit().putString(KEY_INSTALL, id).apply()
        return id
    }

    private const val KEY_LAST_CODE = "telemetry_last_code"
    private const val KEY_LAST_AT = "telemetry_last_at"

    /** Last upload attempt, for the "Last upload" line under the sharing switch (v5.8.7). */
    fun status(ctx: Context): String {
        val p = prefs(ctx)
        return JSONObject().apply {
            put("lastCode", p.getInt(KEY_LAST_CODE, 0))
            put("lastAt", p.getLong(KEY_LAST_AT, 0L))
            put("queued", queueDir(ctx).listFiles()?.size ?: 0)
        }.toString()
    }

    fun hasConsent(ctx: Context): Boolean = prefs(ctx).getString(KEY_CONSENT_VER, null) != null

    fun setConsent(ctx: Context, yes: Boolean) {
        val e = prefs(ctx).edit()
        if (yes) e.putString(KEY_CONSENT_VER, AppConfig.TELEMETRY_CONSENT_VERSION).putString(KEY_CONSENT_AT, isoNow())
        else e.remove(KEY_CONSENT_VER).remove(KEY_CONSENT_AT)
        e.apply()
        if (!yes) runCatching { queueDir(ctx).listFiles()?.forEach { it.delete() } }
    }

    /** Running min / max / sum / count per numeric signal for one drive. */
    class SessionStats {
        private val s = HashMap<String, DoubleArray>()   // n, min, max, sum
        private var lastRpm: Double? = null
        private var lastMph: Double? = null
        private fun put(k: String, v: Double) {
            val a = s.getOrPut(k) { doubleArrayOf(0.0, v, v, 0.0) }
            a[0] += 1; if (v < a[1]) a[1] = v; if (v > a[2]) a[2] = v; a[3] += v
        }
        private fun num(row: JSONObject, k: String): Double? = row.optDouble(k, Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }
        fun add(row: JSONObject) {
            val it = row.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (k == "ts" || k == "type") continue
                val v = row.optDouble(k, Double.NaN)
                if (v.isNaN() || v.isInfinite()) continue
                put(k, v)
            }
            // Derived per-drive signals for the Scan root-cause card (rpm/mph carried forward; they're polled less often).
            num(row, "rpm")?.let { lastRpm = it }
            num(row, "mph")?.let { lastMph = it }
            val rpm = lastRpm
            val stft = num(row, "stft"); val ltft = num(row, "ltft")
            if (stft != null && ltft != null && rpm != null) {
                val tot = stft + ltft
                if (rpm > 400 && rpm < 1050 && (lastMph == null || lastMph!! < 3)) put("trimIdle", tot)
                else if (rpm >= 1600) put("trimLoad", tot)
            }
            val volts = num(row, "volts")
            if (volts != null && volts >= 6.0 && volts <= 18.0 && rpm != null) {
                if (rpm > 500) put("voltsRun", volts) else if (rpm < 100) put("voltsRest", volts)
            }
        }
        fun max(k: String): Double? = s[k]?.get(2)
        fun toJson(): JSONObject = JSONObject().apply {
            for ((k, a) in s) if (a[0] > 0) put(k, JSONObject().put("n", a[0].toInt()).put("min", a[1]).put("max", a[2]).put("avg", a[3] / a[0]))
        }
    }

    /**
     * What this car answers, for the cloud's new-vehicle discovery flags (v5.8.7).
     * Protocol, supported-PID bitmaps per computer (from 0100/0120/0140/0160 with headers on),
     * the last module scan saved by the app screen, and which Mode 06 tests answered. No VIN.
     */
    fun buildCapabilities(ctx: Context, vin: String, rawReplies: JSONObject?, mode06: JSONObject?): JSONObject {
        val caps = JSONObject()
        val dpn = rawReplies?.optString("ATDPN", "").orEmpty().uppercase().replace(Regex("[^0-9A-F]"), "")
        if (dpn.isNotEmpty()) {
            val code = dpn.last()
            caps.put("protocol", when (code) {
                '6' -> "ISO 15765-4 CAN 11-bit 500k"; '7' -> "ISO 15765-4 CAN 29-bit 500k"
                '8' -> "ISO 15765-4 CAN 11-bit 250k"; '9' -> "ISO 15765-4 CAN 29-bit 250k"
                '1' -> "SAE J1850 PWM"; '2' -> "SAE J1850 VPW"; '3' -> "ISO 9141-2"
                '4' -> "ISO 14230-4 KWP 5-baud"; '5' -> "ISO 14230-4 KWP fast"
                else -> "ATDPN $code"
            })
            caps.put("bus29", code == '7' || code == '9')
        }
        val bitmaps = JSONObject()
        val lineRe = Regex("^(7E[0-9A-F]|18DAF1[0-9A-F]{2})0?[0-9A-F]41(00|20|40|60)([0-9A-F]{8})")
        rawReplies?.keys()?.forEach { k ->
            if (!k.endsWith("_ATH1")) return@forEach
            rawReplies.optString(k).uppercase().split('\r', '\n').forEach { line ->
                val m = lineRe.find(line.replace(Regex("[^0-9A-F]"), "")) ?: return@forEach
                val ecu = m.groupValues[1]
                val pages = bitmaps.optJSONObject(ecu) ?: JSONObject().also { bitmaps.put(ecu, it) }
                pages.put(m.groupValues[2], m.groupValues[3])
            }
        }
        if (bitmaps.length() > 0) caps.put("pid_bitmaps", bitmaps)
        if (mode06 != null && mode06.length() > 0) caps.put("mode06", mode06)
        // Module scan results saved by the app screen for this car (MainActivity.setModuleScan).
        if (vin.length >= 11) {
            prefs(ctx).getString("module_scan_${vin.uppercase()}", null)?.let { raw ->
                runCatching { JSONObject(raw) }.getOrNull()?.let { ms ->
                    ms.optJSONArray("modules")?.let { caps.put("modules", it) }
                    ms.optString("scanned_at").takeIf { it.isNotEmpty() }?.let { caps.put("modules_scanned_at", it) }
                }
            }
        }
        return caps
    }

    fun buildPayload(
        ctx: Context, sessionId: String, startedAtMs: Long, durationS: Long, vin: String, vehicleName: String,
        stats: SessionStats, sampleCount: Int, dtcs: List<String>, watchMode: Boolean, faultMode: Boolean, appVersion: String,
        capabilities: JSONObject? = null
    ): JSONObject = buildPayloadFromStats(ctx, sessionId, startedAtMs, durationS, vin, vehicleName, stats.toJson(),
        stats.max("odometerMi"), sampleCount, dtcs, watchMode, faultMode, appVersion, capabilities)

    /** Same payload from ready-made stats ({signal: {n, min, max, avg}}), used by drives recorded on screen. */
    fun buildPayloadFromStats(
        ctx: Context, sessionId: String, startedAtMs: Long, durationS: Long, vin: String, vehicleName: String,
        statsJson: JSONObject, odometerMi: Double?, sampleCount: Int, dtcs: List<String>, watchMode: Boolean,
        faultMode: Boolean, appVersion: String, capabilities: JSONObject?
    ): JSONObject {
        val p = prefs(ctx)
        // Never send the full VIN inside the name (names like "2011 Honda Odyssey (5FNRL5H42BB100219)").
        val safeName = vehicleName
            .replace(Regex("\\(?\\b(?=[A-HJ-NPR-Z0-9]*\\d)[A-HJ-NPR-Z0-9]{11,17}\\b\\)?", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("[()]"), " ")
        val parts = safeName.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        val year = parts.firstOrNull()?.toIntOrNull()?.takeIf { it in 1980..2100 }
        val make = if (year != null) parts.getOrNull(1) else parts.getOrNull(0)
        val model = parts.drop(if (year != null) 2 else 1).joinToString(" ").take(64).ifBlank { null }
        return JSONObject().apply {
            put("install_id", installId(ctx))
            put("consent_version", p.getString(KEY_CONSENT_VER, ""))
            put("consented_at", p.getString(KEY_CONSENT_AT, ""))
            put("app_version", appVersion)
            put("vehicle", JSONObject().apply {
                if (vin.length >= 11) put("vin", vin.uppercase())
                if (year != null) put("model_year", year)
                if (make != null) put("make", make)
                if (model != null) put("model", model)
            })
            put("session", JSONObject().apply {
                put("client_session", sessionId)
                put("started_at", iso(startedAtMs))
                put("duration_s", durationS)
                odometerMi?.let { put("odometer_mi", it) }
                put("sample_count", sampleCount)
                put("watch_mode", watchMode)
                put("fault_mode", faultMode)
            })
            put("signal_stats", statsJson)
            // Which signals this car actually produced (feeds vehicle_supported_signals).
            put("supported_signals", JSONObject().apply { statsJson.keys().forEach { put(it, true) } })
            if (capabilities != null && capabilities.length() > 0) put("capabilities", capabilities)
            put("dtcs", JSONArray().apply { dtcs.distinct().forEach { put(JSONObject().put("code", it).put("kind", "stored")) } })
        }
    }

    /** Queue this drive's summary and try to send everything waiting. Never throws. */
    suspend fun submit(ctx: Context, payload: JSONObject) = withContext(Dispatchers.IO) {
        if (!hasConsent(ctx)) return@withContext
        runCatching {
            val dir = queueDir(ctx)
            File(dir, "s_${System.currentTimeMillis()}.json").writeText(payload.toString())
            dir.listFiles()?.sortedBy { it.name }?.let { files -> files.dropLast(MAX_QUEUE).forEach { it.delete() } }
        }
        flush(ctx)
    }

    suspend fun flush(ctx: Context) = withContext(Dispatchers.IO) {
        if (!hasConsent(ctx)) return@withContext
        val files = queueDir(ctx).listFiles()?.sortedBy { it.name } ?: return@withContext
        for (f in files) {
            val code = runCatching { post(f.readText()) }.getOrDefault(-1)
            prefs(ctx).edit().putInt(KEY_LAST_CODE, code).putLong(KEY_LAST_AT, System.currentTimeMillis()).apply()
            if (code in 200..299 || code == 400 || code == 403) f.delete()   // sent, or never acceptable
            else break                                                       // offline / server busy: retry next drive
        }
    }

    private fun post(body: String): Int {
        val conn = java.net.URL("${AppConfig.TELEMETRY_BASE_URL}/ingest").openConnection() as java.net.HttpURLConnection
        return try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("apikey", AppConfig.TELEMETRY_PUBLISHABLE_KEY)
            conn.setRequestProperty("Authorization", "Bearer ${AppConfig.TELEMETRY_PUBLISHABLE_KEY}")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } finally { conn.disconnect() }
    }

    private fun queueDir(ctx: Context) = File(ctx.filesDir, "telemetry_queue").apply { mkdirs() }
    private fun isoNow() = iso(System.currentTimeMillis())
    private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))
}
