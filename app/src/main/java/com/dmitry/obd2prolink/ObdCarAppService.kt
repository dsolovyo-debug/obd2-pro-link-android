package com.dmitry.obd2prolink

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import java.util.Locale

class ObdCarAppService : CarAppService() {
    // Only Google's approved Android Auto hosts may bind in the Play build, so other apps on the
    // phone can't read live vehicle data. A debuggable build still allows any host for DHU testing.
    // (Claude: re-applied 2026-12-04 after v4.11.0 reverted it — keep this when editing the file.)
    override fun createHostValidator(): HostValidator {
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return if (debuggable) HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        else HostValidator.Builder(applicationContext)
            .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
            .build()
    }
    override fun onCreateSession(): Session = ObdCarSession()
}

class ObdCarSession : Session() {
    init {
        // While the car screen is open, the capture service keeps streaming live values even after
        // the timed recording ends (watch mode). Claude 2026-12-06.
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { ObdCaptureService.carScreenVisible = true }
            override fun onStop(owner: LifecycleOwner) { ObdCaptureService.carScreenVisible = false }
            override fun onDestroy(owner: LifecycleOwner) { ObdCaptureService.carScreenVisible = false }
        })
    }
    override fun onCreateScreen(intent: Intent): Screen = ObdCarDashboardScreen(carContext)
}

class ObdSystemPickerScreen(
    carContext: CarContext,
    private val activeSystemId: String,
    private val onToggleCapture: () -> Unit,
    private val onSelect: (String) -> Unit
) : Screen(carContext) {

    override fun onGetTemplate(): Template {
        val systems = listOf(
            Triple(ObdCarDashboardScreen.SYS_CUSTOM, "Overview (Custom)", "Your 6 favorite tiles or Smart Auto Preset"),
            Triple(ObdCarDashboardScreen.SYS_ENGINE, "1. Engine System", "RPM, Misfires, Timing, MAF, MAP, Throttle"),
            Triple(ObdCarDashboardScreen.SYS_TRANS, "2. Transmission & Drivetrain", "Gear, Fluid Temp, Clutch/Brake, Load, Faults"),
            Triple(ObdCarDashboardScreen.SYS_FUEL, "3. Fuel System", "Fuel Rail PSI, Flow, STFT/LTFT, Lambda, Cat"),
            Triple(ObdCarDashboardScreen.SYS_ELEC, "4. Electrical & Charging", "12V Volts/SOH, HV Battery SOC/V/A/Cell Δ"),
            Triple(ObdCarDashboardScreen.SYS_THERMAL, "5. Thermal & Cooling", "Coolant, Oil, Intake IAT, Trans, Cat, HV Temp"),
            Triple(ObdCarDashboardScreen.SYS_TIRES, "6. Tires & Wheel Dynamics", "4-Wheel TPMS PSI, Temps & Max-Min Spread")
        )
        val list = ItemList.Builder()
        systems.forEach { (id, title, sub) ->
            val mark = if (id == activeSystemId) "✓ $title" else title
            list.addItem(
                Row.Builder()
                    .setTitle(mark)
                    .addText(sub)
                    .setOnClickListener {
                        onSelect(id)
                        screenManager.pop()
                    }
                    .build()
            )
        }
        val running = ObdCaptureService.isRunning
        val recStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(if (running) "Stop Rec" else "Start Rec")
                    .setOnClickListener {
                        onToggleCapture()
                        screenManager.pop()
                    }
                    .build()
            )
            .build()
        return ListTemplate.Builder()
            .setTitle(if (running) "● REC • OBD2 Systems" else "○ Idle • OBD2 Systems")
            .setHeaderAction(Action.BACK)
            .setActionStrip(recStrip)
            .setSingleList(list.build())
            .build()
    }
}

class ObdCarDashboardScreen(carContext: CarContext) : Screen(carContext) {

    private val handler = Handler(Looper.getMainLooper())
    private var activeSystemId = SYS_CUSTOM

    companion object {
        const val SYS_CUSTOM = "sys_custom"
        const val SYS_ENGINE = "sys_engine"
        const val SYS_TRANS = "sys_trans"
        const val SYS_FUEL = "sys_fuel"
        const val SYS_ELEC = "sys_elec"
        const val SYS_THERMAL = "sys_thermal"
        const val SYS_TIRES = "sys_tires"

        private const val COL_OK = 0xFF10B981.toInt()      // Emerald green
        private const val COL_WATCH = 0xFFF59E0B.toInt()   // Amber
        private const val COL_ALERT = 0xFFF43F5E.toInt()   // Rose red
        private const val COL_CYAN = 0xFF22D3EE.toInt()    // Cyan neutral live
        private const val COL_IDLE = 0xFF64748B.toInt()    // Slate standby
    }

    private data class GaugeMetric(
        val title: String,
        val valueText: String,
        val badgeSub: String,
        val detailText: String,
        val ringColor: Int
    )

    /** Short car-screen alert for new serious codes only (misfire, overheating, oil pressure...).
     *  Safe-to-drive codes just update the Faults tile, so nothing distracts the driver. Claude 2026-12-07. */
    private val alertedCodes = mutableSetOf<String>()
    private fun alertSeriousNewFaults(diag: JSONObject) {
        runCatching {
            val arr = diag.optJSONArray("dtcs") ?: return
            for (i in 0 until arr.length()) {
                val code = arr.optString(i).trim().uppercase().take(5)
                if (code.length != 5 || !alertedCodes.add(code)) continue
                if (FaultText.severity(code) >= 2) {
                    CarToast.makeText(carContext, "${FaultText.title(code)}: ${FaultText.verdict(2).lowercase()}", CarToast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val refreshTick = object : Runnable {
        override fun run() {
            if (ObdCaptureService.isRunning) invalidate()
            handler.postDelayed(this, 2500L)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                handler.removeCallbacks(refreshTick)
                handler.postDelayed(refreshTick, 2500L)
            }
            override fun onStop(owner: LifecycleOwner) {
                handler.removeCallbacks(refreshTick)
            }
        })
    }

    private fun toggleCapture() {
        val intent = Intent(carContext, ObdCaptureService::class.java).apply {
            action = if (ObdCaptureService.isRunning) ObdCaptureService.ACTION_STOP else ObdCaptureService.ACTION_START
            if (!ObdCaptureService.isRunning) putExtra("trigger_device", "AndroidAuto")
        }
        runCatching {
            if (ObdCaptureService.isRunning) carContext.startService(intent)
            else ContextCompat.startForegroundService(carContext, intent)
        }
        invalidate()
    }

    private val systemOrder = listOf(
        SYS_CUSTOM, SYS_ENGINE, SYS_TRANS, SYS_FUEL, SYS_ELEC, SYS_THERMAL, SYS_TIRES
    )

    private fun stepSystem(delta: Int) {
        val idx = systemOrder.indexOf(activeSystemId).coerceAtLeast(0)
        val nextIdx = (idx + delta + systemOrder.size) % systemOrder.size
        activeSystemId = systemOrder[nextIdx]
        invalidate()
    }

    private fun renderChevronIcon(forward: Boolean): CarIcon {
        val size = 48
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = COL_CYAN
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path().apply {
            if (forward) {
                moveTo(18f, 11f)
                lineTo(32f, 24f)
                lineTo(18f, 37f)
            } else {
                moveTo(30f, 11f)
                lineTo(16f, 24f)
                lineTo(30f, 37f)
            }
        }
        c.drawPath(path, p)
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    private fun optD(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optDouble(key, Double.NaN)
        return if (v.isNaN()) null else v
    }

    private fun fmt1(v: Double?): String = if (v == null) "--" else String.format(Locale.US, "%.1f", v)
    private fun fmt2(v: Double?): String = if (v == null) "--" else String.format(Locale.US, "%.2f", v)
    private fun fmtInt(v: Double?): String = if (v == null) "--" else String.format(Locale.US, "%.0f", v)

    private fun detectCarKey(vin: String, vehName: String): String {
        val v = vin.uppercase(Locale.US)
        val n = vehName.lowercase(Locale.US)
        return when {
            v.startsWith("KMH") || n.contains("elantra") -> "elantra"
            v.startsWith("4S3") || v.startsWith("JF") || n.contains("legacy") || n.contains("subaru") -> "legacy"
            v.startsWith("WDD") || v.startsWith("WDB") || n.contains("e350") || n.contains("mercedes") -> "e350"
            v.startsWith("2HKRW") || v.startsWith("5J6RW") || v.startsWith("7FARW") || v.startsWith("JHLRW") || (n.contains("2017") && (n.contains("cr-v") || n.contains("crv"))) -> "crv2017"
            v.startsWith("2HK") || v.startsWith("5J6") || v.startsWith("JHL") || n.contains("cr-v") || n.contains("crv") -> "crv"
            else -> "default"
        }
    }

    // 128x128 ARGB_8888 = 64 KB per tile (6 tiles = 384 KB, safely under Android's 1 MB Binder limit)
    private fun renderGaugeTileBitmap(valueText: String, badgeSub: String, ringColor: Int): Bitmap {
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0F172A.toInt()
            style = Paint.Style.FILL
        }
        c.drawRoundRect(RectF(4f, 4f, size - 4f, size - 4f), 22f, 22f, bgPaint)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1E293B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        val ringRect = RectF(13f, 13f, size - 13f, size - 13f)
        c.drawOval(ringRect, trackPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ringColor
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
        }
        c.drawArc(ringRect, -225f, 270f, false, ringPaint)

        val textSizePx = when {
            valueText.length <= 4 -> 31f
            valueText.length <= 6 -> 24f
            else -> 19f
        }
        val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = textSizePx
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(valueText, size / 2f, size / 2f + 5f, valPaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ringColor
            textSize = 12f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(badgeSub.take(10), size / 2f, size - 22f, subPaint)

        return bmp
    }

    private fun renderPlayStopIcon(running: Boolean): CarIcon {
        val size = 48
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (running) COL_ALERT else COL_OK
            style = Paint.Style.FILL
        }
        if (running) {
            c.drawRoundRect(RectF(12f, 12f, 36f, 36f), 4f, 4f, p)
        } else {
            val path = Path().apply {
                moveTo(15f, 10f)
                lineTo(38f, 24f)
                lineTo(15f, 38f)
                close()
            }
            c.drawPath(path, p)
        }
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    private fun tireTile(label: String, psiKey: String, tempKey: String, extra: JSONObject): GaugeMetric {
        val tpms = extra.optJSONObject("tpms") ?: JSONObject()
        val psi = optD(tpms, psiKey)
        val tf = optD(tpms, tempKey)
        val col = when {
            psi == null || psi <= 5.0 -> COL_IDLE
            psi < 27.0 -> COL_ALERT
            psi < 30.0 -> COL_WATCH
            else -> COL_OK
        }
        val big = if (psi != null && psi > 5.0) fmt1(psi) else "--"
        val det = if (tf != null && tf > -30) "Temp ${fmtInt(tf)}°F" else "PSI"
        return GaugeMetric(label, big, "PSI", det, col)
    }

    private fun buildMetric(
        key: String,
        live: JSONObject,
        hv: JSONObject,
        extra: JSONObject,
        diag: JSONObject
    ): GaugeMetric {
        return when (key) {
            // 1. Engine System
            "rpm_speed" -> {
                val rpm = optD(live, "rpm")
                val load = optD(live, "load")
                val col = when {
                    rpm == null -> COL_IDLE
                    rpm == 0.0 && hv.length() > 0 -> COL_OK
                    rpm > 5200 -> COL_WATCH
                    else -> COL_CYAN
                }
                val big = if (rpm != null && rpm == 0.0 && hv.length() > 0) "EV" else fmtInt(rpm)
                val detail = if (rpm != null && rpm == 0.0 && hv.length() > 0) "EV Drive" else "Load ${fmtInt(load)}%"
                GaugeMetric("Engine", big, "RPM", detail, col)
            }
            "timing" -> {
                val ign = optD(live, "timingDeg")
                GaugeMetric("Spark Timing", "${fmt1(ign)}°", "ADVANCE", "Ignition Timing", if (ign == null) COL_IDLE else COL_CYAN)
            }
            "maf" -> {
                val maf = optD(live, "maf")
                val load = optD(live, "load")
                GaugeMetric("Mass Air Flow", fmt1(maf), "MAF g/s", "Load ${fmtInt(load)}%", if (maf == null) COL_IDLE else COL_CYAN)
            }
            "map" -> {
                val map = optD(live, "mapKpa")
                val baro = optD(live, "baroKpa")
                GaugeMetric("Manifold MAP", fmtInt(map), "kPa", "Baro ${fmtInt(baro)} kPa", if (map == null) COL_IDLE else COL_CYAN)
            }
            "throttle_timing" -> {
                val rpmVal = optD(live, "rpm")
                val thr = optD(live, "throttle")
                val ign = optD(live, "timingDeg")
                val isEv = rpmVal != null && rpmVal == 0.0 && hv.length() > 0
                val big = if (isEv) "EV" else "${fmtInt(thr)}%"
                GaugeMetric("Throttle", big, "THR %", if (isEv) "Engine off (EV)" else "Throttle Opening", if (thr == null) COL_IDLE else if (isEv) COL_OK else COL_CYAN)
            }
            "misfires" -> {
                val m6 = diag.optJSONObject("mode06")
                var total = -1
                if (m6 != null) {
                    total = 0
                    val keys = m6.keys()
                    while (keys.hasNext()) total += m6.optJSONObject(keys.next())?.optInt("current", 0) ?: 0
                }
                val col = when {
                    total < 0 -> COL_IDLE
                    total >= 25 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Misfires", if (total < 0) "--" else "$total", "MODE 06", if (total in 0..24) "Normal" else "Watch (25+)", col)
            }

            // 2. Transmission & Drivetrain
            "trans_gear" -> {
                val dct = extra.optJSONObject("dct") ?: JSONObject()
                val gear = dct.optString("actualGear", "").ifBlank { dct.optString("shifter", "--") }
                val cmd = dct.optString("commandedGear", "")
                val col = if (gear == "--") COL_IDLE else COL_CYAN
                GaugeMetric("Gear / Shift", gear.take(5), "GEAR", if (cmd.isNotBlank()) "Cmd: $cmd" else "Drivetrain", col)
            }
            "trans_temp" -> {
                val tTemp = optD(extra, "atfTempF") ?: optD(extra, "cvtTempF")
                val col = when {
                    tTemp == null -> COL_IDLE
                    tTemp >= 230 -> COL_ALERT
                    tTemp >= 205 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Trans Fluid", "${fmtInt(tTemp)}°", "ATF/CVT", "Thermal", col)
            }
            "trans_clutch" -> {
                val dct = extra.optJSONObject("dct") ?: JSONObject()
                val brake = dct.optString("brakeSwitch", "--")
                val slip = optD(extra, "tccSlipRpm")
                val big = if (slip != null) fmtInt(slip) else brake.take(5)
                val sub = if (slip != null) "SLIP RPM" else "BRAKE"
                GaugeMetric("Clutch / Brake", big, sub, if (slip != null) "TCC Slip" else "Pedal Status", if (big == "--") COL_IDLE else COL_CYAN)
            }
            "load_only" -> {
                val load = optD(live, "load")
                val tq = optD(live, "actualTqPct")
                GaugeMetric("Engine Load", "${fmtInt(load)}%", "LOAD", "Torque ${fmtInt(tq)}%", if (load == null) COL_IDLE else COL_CYAN)
            }

            // 3. Fuel System
            "fuel_rail" -> {
                val psi = optD(live, "fuelRailPsi")
                val big = if (psi != null && psi >= 1000) String.format(Locale.US, "%.1fk", psi / 1000.0) else fmtInt(psi)
                GaugeMetric("Fuel Rail", big, "PSI", if (psi != null) "${fmtInt(psi)} psi" else "Pump Pressure", if (psi == null) COL_IDLE else COL_CYAN)
            }
            "fuel_rate" -> {
                val rate = optD(live, "fuelRateGs")
                GaugeMetric("Fuel Flow", fmt2(rate), "g/s", "Injector Rate", if (rate == null) COL_IDLE else COL_CYAN)
            }
            "stft" -> {
                val stft = optD(live, "stft")
                val absS = stft?.let { kotlin.math.abs(it) }
                val col = when {
                    absS == null -> COL_IDLE
                    absS >= 15.0 -> COL_ALERT
                    absS > 8.0 -> COL_WATCH
                    else -> COL_OK
                }
                val big = stft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                GaugeMetric("Short Trim", big, "STFT", "Live Correction", col)
            }
            "fuel_trims" -> {
                val ltft = optD(live, "ltft")
                val stft = optD(live, "stft")
                val absL = ltft?.let { kotlin.math.abs(it) }
                val col = when {
                    absL == null -> COL_IDLE
                    absL >= 15.0 -> COL_ALERT
                    absL > 8.0 -> COL_WATCH
                    else -> COL_OK
                }
                val big = ltft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                val stStr = stft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                GaugeMetric("Long Trim", big, "LTFT", "Learned Correction", col)
            }
            "lambda" -> {
                val lam = optD(live, "o2Lambda")
                val col = when {
                    lam == null || lam >= 1.99 -> COL_IDLE
                    lam < 0.85 || lam > 1.15 -> COL_WATCH
                    else -> COL_OK
                }
                val big = if (lam != null && lam < 1.99) fmt2(lam) else "--"
                GaugeMetric("Air-Fuel", big, "LAMBDA", "Target ~1.00", col)
            }
            "fuel_level" -> {
                val fl = optD(live, "fuelLevelPct")
                val col = when {
                    fl == null -> COL_IDLE
                    fl < 12.0 -> COL_ALERT
                    fl < 20.0 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Fuel Tank", "${fmtInt(fl)}%", "LEVEL", "Remaining", col)
            }

            // 4. Electrical & Charging System
            "volts" -> {
                val v = optD(live, "volts")
                val col = when {
                    v == null -> COL_IDLE
                    v < 11.9 || v > 15.2 -> COL_ALERT
                    v < 12.2 || v > 14.9 -> COL_WATCH
                    else -> COL_OK
                }
                val st = when {
                    v == null -> "Standby"
                    v >= 13.4 -> "Alternator OK"
                    v >= 12.2 -> "Resting OK"
                    else -> "Low 12V"
                }
                GaugeMetric("12V System", "${fmt1(v)}V", "VOLTS", "${fmt2(v)}V • $st", col)
            }
            "ibs_12v" -> {
                val ibs = extra.optJSONObject("ibs12v") ?: JSONObject()
                val soh = optD(ibs, "batt12vSohPct")
                val soc = optD(ibs, "batt12vSocPct")
                val col = when {
                    soh == null -> COL_IDLE
                    soh < 70.0 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("12V Health", "${fmtInt(soh)}%", "12V SOH", "SOC ${fmtInt(soc)}%", col)
            }
            "hv_bms" -> {
                val soc = optD(hv, "socPct")
                val pv = optD(hv, "packV")
                val pa = optD(hv, "currentA")
                val col = when {
                    soc == null -> COL_IDLE
                    soc < 25.0 -> COL_WATCH
                    else -> COL_OK
                }
                val aStr = pa?.let { String.format(Locale.US, "%+.0fA", it) } ?: "--"
                GaugeMetric("HV Pack", "${fmtInt(soc)}%", "HV SOC", "${fmtInt(pv)}V • $aStr", col)
            }
            "hv_power" -> {
                val pv = optD(hv, "packV")
                val pa = optD(hv, "currentA")
                val big = pa?.let { String.format(Locale.US, "%+.0fA", it) } ?: "--"
                GaugeMetric("HV Current", big, "PACK A", "Pack ${fmtInt(pv)}V", if (pa == null) COL_IDLE else COL_CYAN)
            }
            "hv_delta" -> {
                val dmv = optD(hv, "cellDeltaMv")
                val iso = optD(hv, "isolationKohm")
                val col = when {
                    dmv == null -> COL_IDLE
                    dmv >= 60 -> COL_ALERT
                    dmv > 40 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("HV Cell Δ", "${fmtInt(dmv)}", "mV", "Iso ${fmtInt(iso)} kΩ", col)
            }
            "hv_soh" -> {
                val soh = optD(extra, "hvSohPct")
                val col = when {
                    soh == null -> COL_IDLE
                    soh < 80.0 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("HV Health", "${fmtInt(soh)}%", "HV SOH", "Battery SOH", col)
            }

            // 5. Thermal & Cooling System
            "coolant" -> {
                val clt = optD(live, "coolantF")
                val col = when {
                    clt == null -> COL_IDLE
                    clt >= 225 -> COL_ALERT
                    clt >= 212 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Coolant (ECT)", "${fmtInt(clt)}°", "TEMP F", "Engine Coolant", col)
            }
            "oil_temp" -> {
                val oil = optD(extra, "oilTempF")
                val col = when {
                    oil == null -> COL_IDLE
                    oil >= 250 -> COL_ALERT
                    oil >= 230 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Oil Temp", "${fmtInt(oil)}°", "OIL F", "Engine Oil", col)
            }
            "intake_temp" -> {
                val iat = optD(live, "intakeF")
                GaugeMetric("Intake (IAT)", "${fmtInt(iat)}°", "AIR F", "Intake Air", if (iat == null) COL_IDLE else COL_CYAN)
            }
            "ambient_temp" -> {
                val amb = optD(live, "ambientF")
                GaugeMetric("Ambient Air", "${fmtInt(amb)}°", "OUT F", "Outside Temp", if (amb == null) COL_IDLE else COL_CYAN)
            }
            "cat_temp" -> {
                val cat = optD(live, "catTemp1F")
                val col = when {
                    cat == null -> COL_IDLE
                    cat >= 1650 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Catalyst", "${fmtInt(cat)}°", "CAT F", "Exhaust Temp", col)
            }
            "hv_temp" -> {
                val rel = optD(hv, "relayTempF") ?: optD(hv, "tempF")
                GaugeMetric("HV Temp", "${fmtInt(rel)}°", "HV F", "Pack / Relay", if (rel == null) COL_IDLE else COL_CYAN)
            }

            // 6. Tires & Wheel Dynamics
            "tire_fl" -> tireTile("Front Left", "tpmsFlPsi", "tpmsFlF", extra)
            "tire_fr" -> tireTile("Front Right", "tpmsFrPsi", "tpmsFrF", extra)
            "tire_rl" -> tireTile("Rear Left", "tpmsRlPsi", "tpmsRlF", extra)
            "tire_rr" -> tireTile("Rear Right", "tpmsRrPsi", "tpmsRrF", extra)
            "tpms" -> {
                val tpms = extra.optJSONObject("tpms") ?: JSONObject()
                val vals = listOf("tpmsFlPsi", "tpmsFrPsi", "tpmsRlPsi", "tpmsRrPsi")
                    .mapNotNull { optD(tpms, it) }.filter { it > 5.0 }
                val minP = vals.minOrNull()
                val col = when {
                    minP == null -> COL_IDLE
                    minP < 27.0 -> COL_ALERT
                    minP < 30.0 -> COL_WATCH
                    else -> COL_OK
                }
                val detail = if (vals.size == 4) {
                    "${fmtInt(optD(tpms, "tpmsFlPsi"))}/${fmtInt(optD(tpms, "tpmsFrPsi"))} • ${fmtInt(optD(tpms, "tpmsRlPsi"))}/${fmtInt(optD(tpms, "tpmsRrPsi"))}"
                } else "4-Wheel TPMS"
                GaugeMetric("Lowest Tire", "${fmtInt(minP)}", "PSI", detail, col)
            }
            "tire_spread" -> {
                val tpms = extra.optJSONObject("tpms") ?: JSONObject()
                val vals = listOf("tpmsFlPsi", "tpmsFrPsi", "tpmsRlPsi", "tpmsRrPsi")
                    .mapNotNull { optD(tpms, it) }.filter { it > 5.0 }
                val spread = if (vals.size >= 2) (vals.maxOrNull()!! - vals.minOrNull()!!) else null
                val col = when {
                    spread == null -> COL_IDLE
                    spread >= 5.0 -> COL_ALERT
                    spread >= 3.0 -> COL_WATCH
                    else -> COL_OK
                }
                val big = if (spread != null) fmt1(spread) else "--"
                val detail = if (vals.size >= 2) "Max-Min PSI" else "Waiting..."
                GaugeMetric("Tire Spread", big, "Δ PSI", detail, col)
            }
            "odometer" -> {
                // Standard odometer omitted from Android Auto — fall back to Faults/I/M status
                val dtcs = diag.optJSONArray("dtcs")
                val cnt = dtcs?.length() ?: 0
                val col = if (diag.length() == 0 && !ObdCaptureService.isRunning) COL_IDLE else if (cnt > 0) COL_ALERT else COL_OK
                GaugeMetric("Faults", "$cnt", "DTC", if (cnt > 0) "Active DTC" else "All Clear", col)
            }
            "maf_load" -> {
                val maf = optD(live, "maf")
                val load = optD(live, "load")
                GaugeMetric("Airflow", fmt1(maf), "MAF g/s", "Load ${fmtInt(load)}%", if (maf == null) COL_IDLE else COL_CYAN)
            }
            else -> { // "faults"
                val dtcs = diag.optJSONArray("dtcs")
                val cnt = dtcs?.length() ?: 0
                val im = diag.optJSONObject("im")
                val imTxt = if (im != null) "${im.optInt("readyCount", 0)}/${im.optInt("supportedCount", 0)} I/M" else "All Clear"
                val col = if (diag.length() == 0 && !ObdCaptureService.isRunning) COL_IDLE else if (cnt > 0) COL_ALERT else COL_OK
                val codeTxt = if (cnt > 0 && dtcs != null) (0 until minOf(cnt, 2)).joinToString(", ") { dtcs.optString(it) } else imTxt
                GaugeMetric("Faults", "$cnt", "DTC", codeTxt, col)
            }
        }
    }

    override fun onGetTemplate(): Template {
        return try {
            val live = runCatching { JSONObject(ObdCaptureService.liveSnapshotJson) }.getOrElse { JSONObject() }
            val hv = runCatching { JSONObject(ObdCaptureService.hvBmsJson) }.getOrElse { JSONObject() }
            val extra = runCatching { JSONObject(ObdCaptureService.extraSensorsJson) }.getOrElse { JSONObject() }
            val diag = runCatching { JSONObject(ObdCaptureService.diagSnapshotJson) }.getOrElse { JSONObject() }
            alertSeriousNewFaults(diag)

            val veh = ObdCaptureService.currentVehicle.ifBlank { "OBD2 Pro Link" }
            val carKey = detectCarKey(ObdCaptureService.currentVin, veh)
            val isHybrid = hv.length() > 0 || veh.contains("Hybrid", ignoreCase = true)

            val keys: List<String> = when (activeSystemId) {
                SYS_ENGINE -> listOf("rpm_speed", "misfires", "timing", "maf", "map", "throttle_timing")
                SYS_TRANS -> listOf("trans_gear", "trans_temp", "trans_clutch", "load_only", "throttle_timing", "faults")
                SYS_FUEL -> listOf("fuel_rail", "fuel_rate", "stft", "fuel_trims", "lambda", "cat_temp")
                SYS_ELEC -> listOf("volts", "ibs_12v", "hv_bms", "hv_power", "hv_delta", "hv_soh")
                SYS_THERMAL -> listOf("coolant", "oil_temp", "intake_temp", "trans_temp", "cat_temp", "hv_temp")
                SYS_TIRES -> listOf("tire_fl", "tire_fr", "tire_rl", "tire_rr", "tpms", "tire_spread")
                else -> {
                    val saved = AppConfig.getCarAutoParams(carContext, carKey)
                    if (saved.isNotEmpty() && saved.first() != "auto") saved.take(6)
                    else if (isHybrid) listOf("hv_bms", "hv_delta", "coolant", "oil_temp", "volts", "rpm_speed")
                    else listOf("coolant", "oil_temp", "fuel_trims", "volts", "tpms", "rpm_speed")
                }
            }

            val sysLabel = when (activeSystemId) {
                SYS_ENGINE -> "1. Engine"
                SYS_TRANS -> "2. Trans"
                SYS_FUEL -> "3. Fuel"
                SYS_ELEC -> "4. Electrical"
                SYS_THERMAL -> "5. Thermal"
                SYS_TIRES -> "6. Tires"
                else -> "Overview"
            }

            val listBuilder = ItemList.Builder()
            keys.take(6).forEach { k ->
                val m = buildMetric(k, live, hv, extra, diag)
                val icon = CarIcon.Builder(
                    IconCompat.createWithBitmap(renderGaugeTileBitmap(m.valueText, m.badgeSub, m.ringColor))
                ).build()
                listBuilder.addItem(
                    GridItem.Builder()
                        .setTitle(m.title)
                        .setText(m.detailText)
                        .setImage(icon, GridItem.IMAGE_TYPE_LARGE)
                        .setOnClickListener { invalidate() }
                        .build()
                )
            }

            val running = ObdCaptureService.isRunning
            val recBadge = if (running) "● REC" else "○ Idle"
            val actionStrip = ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setTitle("Systems")
                        .setOnClickListener {
                            screenManager.push(
                                ObdSystemPickerScreen(
                                    carContext = carContext,
                                    activeSystemId = activeSystemId,
                                    onToggleCapture = { toggleCapture() },
                                    onSelect = { chosen ->
                                        activeSystemId = chosen
                                        invalidate()
                                    }
                                )
                            )
                        }
                        .build()
                )
                .addAction(
                    Action.Builder()
                        .setIcon(renderChevronIcon(forward = true))
                        .setOnClickListener { stepSystem(+1) }
                        .build()
                )
                .build()

            GridTemplate.Builder()
                .setTitle("$recBadge • $sysLabel • $veh")
                .setHeaderAction(Action.APP_ICON)
                .setActionStrip(actionStrip)
                .setSingleList(listBuilder.build())
                .build()
        } catch (t: Throwable) {
            val pane = Pane.Builder()
                .addRow(Row.Builder().setTitle("OBD2 Pro Link").addText("Display error: ${t.javaClass.simpleName}: ${(t.message ?: "").take(80)}").build())
                .addAction(Action.Builder().setTitle("Retry").setOnClickListener { invalidate() }.build())
                .build()
            PaneTemplate.Builder(pane)
                .setTitle("OBD2 Pro Link")
                .setHeaderAction(Action.APP_ICON)
                .build()
        }
    }
}
