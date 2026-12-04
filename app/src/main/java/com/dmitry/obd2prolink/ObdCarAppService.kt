package com.dmitry.obd2prolink

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarIcon
import androidx.car.app.model.GridItem
import androidx.car.app.model.GridTemplate
import androidx.car.app.model.ItemList
import androidx.car.app.model.Tab
import androidx.car.app.model.TabContents
import androidx.car.app.model.TabTemplate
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
    override fun onCreateScreen(intent: Intent): Screen = ObdCarDashboardScreen(carContext)
}

class ObdCarDashboardScreen(carContext: CarContext) : Screen(carContext) {

    private val handler = Handler(Looper.getMainLooper())
    private var activeTabId = TAB_LIVE

    companion object {
        private const val TAB_LIVE = "tab_live"
        private const val TAB_HEALTH = "tab_health"
        private const val TAB_DEEP = "tab_deep"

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

    private val refreshTick = object : Runnable {
        override fun run() {
            if (ObdCaptureService.isRunning) {
                invalidate()
            }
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
            v.startsWith("2HKRW") || v.startsWith("5J6RW") || v.startsWith("7FARW") || v.startsWith("JHLRW") || n.contains("2017") -> "crv2017"
            v.startsWith("2HK") || v.startsWith("5J6") || v.startsWith("JHL") || n.contains("cr-v") || n.contains("crv") -> "crv"
            else -> "default"
        }
    }

    private fun renderGaugeTileBitmap(valueText: String, badgeSub: String, ringColor: Int): Bitmap {
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0F172A.toInt()
            style = Paint.Style.FILL
        }
        c.drawRoundRect(RectF(8f, 8f, size - 8f, size - 8f), 44f, 44f, bgPaint)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1E293B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 14f
        }
        val ringRect = RectF(26f, 26f, size - 26f, size - 26f)
        c.drawOval(ringRect, trackPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ringColor
            style = Paint.Style.STROKE
            strokeWidth = 14f
            strokeCap = Paint.Cap.ROUND
        }
        c.drawArc(ringRect, -225f, 270f, false, ringPaint)

        val textSizePx = when {
            valueText.length <= 4 -> 62f
            valueText.length <= 6 -> 48f
            else -> 38f
        }
        val valPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = textSizePx
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(valueText, size / 2f, size / 2f + 10f, valPaint)

        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ringColor
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(badgeSub.take(10), size / 2f, size - 44f, subPaint)

        return bmp
    }

    private fun renderTabIconBitmap(glyph: String): CarIcon {
        val size = 64
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        c.drawCircle(size / 2f, size / 2f, 26f, ring)
        val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        c.drawText(glyph, size / 2f, size / 2f + 10f, txt)
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    private fun buildMetric(
        key: String,
        live: JSONObject,
        hv: JSONObject,
        extra: JSONObject,
        diag: JSONObject
    ): GaugeMetric {
        return when (key) {
            "rpm_speed" -> {
                val rpm = optD(live, "rpm")
                val mph = optD(live, "mph")
                val load = optD(live, "load")
                val col = when {
                    rpm == null -> COL_IDLE
                    rpm == 0.0 && hv.length() > 0 -> COL_OK
                    rpm > 5200 -> COL_WATCH
                    else -> COL_CYAN
                }
                val big = if (rpm != null && rpm == 0.0 && hv.length() > 0) "EV" else fmtInt(rpm)
                GaugeMetric("Engine", big, "RPM", "${fmtInt(mph)} mph • Load ${fmtInt(load)}%", col)
            }
            "coolant" -> {
                val clt = optD(live, "coolantF")
                val iat = optD(live, "intakeF")
                val col = when {
                    clt == null -> COL_IDLE
                    clt >= 225 -> COL_ALERT
                    clt >= 212 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Coolant", "${fmtInt(clt)}°", "TEMP F", "Intake ${fmtInt(iat)}°F", col)
            }
            "oil_temp" -> {
                val oil = optD(extra, "oilTempF")
                val clt = optD(live, "coolantF")
                val col = when {
                    oil == null -> COL_IDLE
                    oil >= 250 -> COL_ALERT
                    oil >= 230 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Oil Temp", "${fmtInt(oil)}°", "OIL F", "Coolant ${fmtInt(clt)}°F", col)
            }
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
                    v >= 13.4 -> "Charging"
                    v >= 12.2 -> "Resting OK"
                    else -> "Low 12V"
                }
                GaugeMetric("12V Battery", "${fmt1(v)}V", "12V SYS", "${fmt2(v)}V • $st", col)
            }
            "fuel_trims" -> {
                val ltft = optD(live, "ltft")
                val stft = optD(live, "stft")
                val absLtft = ltft?.let { kotlin.math.abs(it) }
                val col = when {
                    absLtft == null -> COL_IDLE
                    absLtft >= 15.0 -> COL_ALERT
                    absLtft > 8.0 -> COL_WATCH
                    else -> COL_OK
                }
                val big = ltft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                val stStr = stft?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                GaugeMetric("Fuel Trim", big, "LTFT", "STFT $stStr", col)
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
            "hv_delta" -> {
                val dmv = optD(hv, "cellDeltaMv")
                val soh = optD(extra, "hvSohPct")
                val col = when {
                    dmv == null -> COL_IDLE
                    dmv >= 60 -> COL_ALERT
                    dmv > 40 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("HV Balance", "${fmtInt(dmv)}", "CELL mV", "SOH ${fmtInt(soh)}%", col)
            }
            "tpms" -> {
                val tpms = extra.optJSONObject("tpms") ?: JSONObject()
                val vals = listOf("tpmsFlPsi", "tpmsFrPsi", "tpmsRlPsi", "tpmsRrPsi")
                    .mapNotNull { optD(tpms, it) }
                    .filter { it > 5.0 }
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
                GaugeMetric("Tires (Min)", "${fmtInt(minP)}", "PSI", detail, col)
            }
            "maf_load" -> {
                val maf = optD(live, "maf")
                val load = optD(live, "load")
                val col = if (maf == null) COL_IDLE else COL_CYAN
                GaugeMetric("Airflow", fmt1(maf), "MAF g/s", "Load ${fmtInt(load)}%", col)
            }
            "throttle_timing" -> {
                val rpmVal = optD(live, "rpm")
                val thr = optD(live, "throttle")
                val ign = optD(live, "timingDeg")
                val isEv = rpmVal != null && rpmVal == 0.0 && hv.length() > 0
                val big = if (isEv) "EV" else "${fmtInt(thr)}%"
                val col = if (thr == null) COL_IDLE else if (isEv) COL_OK else COL_CYAN
                GaugeMetric("Throttle", big, "THR %", "Timing ${fmt1(ign)}°", col)
            }
            "odometer" -> {
                val odo = optD(extra, "odometerMi")
                val big = odo?.let { String.format(Locale.US, "%.1fk", it / 1000.0) } ?: "--"
                val detail = odo?.let { String.format(Locale.US, "%,.0f mi", it) } ?: "Waiting..."
                GaugeMetric("Odometer", big, "MILES", detail, if (odo == null) COL_IDLE else COL_CYAN)
            }
            "im_readiness" -> {
                val im = diag.optJSONObject("im")
                val ready = im?.optInt("readyCount", -1) ?: -1
                val total = im?.optInt("supportedCount", -1) ?: -1
                val col = when {
                    ready < 0 || total <= 0 -> COL_IDLE
                    ready == total -> COL_OK
                    else -> COL_WATCH
                }
                val big = if (ready >= 0 && total > 0) "$ready/$total" else "--"
                GaugeMetric("Smog I/M", big, "READY", if (ready == total && total > 0) "All Ready" else "Monitors", col)
            }
            "misfires" -> {
                val m6 = diag.optJSONObject("mode06")
                var total = -1
                if (m6 != null) {
                    total = 0
                    val keys = m6.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        total += m6.optJSONObject(k)?.optInt("current", 0) ?: 0
                    }
                }
                val col = when {
                    total < 0 -> COL_IDLE
                    total >= 25 -> COL_WATCH
                    else -> COL_OK
                }
                GaugeMetric("Misfires", if (total < 0) "--" else "$total", "MODE 06", if (total in 0..24) "Normal" else "Watch (25+)", col)
            }
            else -> { // "faults"
                val dtcs = diag.optJSONArray("dtcs")
                val cnt = dtcs?.length() ?: 0
                val col = if (diag.length() == 0 && !ObdCaptureService.isRunning) COL_IDLE else if (cnt > 0) COL_ALERT else COL_OK
                val codeTxt = if (cnt > 0 && dtcs != null) (0 until minOf(cnt, 2)).joinToString(", ") { dtcs.optString(it) } else "All Clear"
                GaugeMetric("Faults", "$cnt", "DTC", codeTxt, col)
            }
        }
    }

    private fun buildGridForTab(
        tabId: String,
        carKey: String,
        isHybrid: Boolean,
        live: JSONObject,
        hv: JSONObject,
        extra: JSONObject,
        diag: JSONObject,
        standalone: Boolean
    ): GridTemplate {
        val keys: List<String> = when (tabId) {
            TAB_LIVE -> {
                val saved = AppConfig.getCarAutoParams(carContext, carKey)
                if (saved.isNotEmpty() && saved.first() != "auto") saved.take(6)
                else if (isHybrid) listOf("hv_bms", "hv_delta", "coolant", "oil_temp", "volts", "rpm_speed")
                else listOf("coolant", "oil_temp", "fuel_trims", "volts", "tpms", "rpm_speed")
            }
            TAB_HEALTH -> listOf("faults", "im_readiness", "misfires", "volts", "fuel_trims", "tpms")
            else -> {
                if (isHybrid) listOf("hv_bms", "hv_delta", "oil_temp", "throttle_timing", "maf_load", "odometer")
                else listOf("oil_temp", "maf_load", "throttle_timing", "coolant", "odometer", "tpms")
            }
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
        val connected = ObdCaptureService.isBleConnected
        val capLabel = if (running) (if (connected) "Stop" else "Scanning") else "Start"
        val stripBuilder = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(capLabel)
                    .setOnClickListener { toggleCapture() }
                    .build()
            )

        if (standalone) {
            val nextTab = when (activeTabId) {
                TAB_LIVE -> TAB_HEALTH
                TAB_HEALTH -> TAB_DEEP
                else -> TAB_LIVE
            }
            val nextLabel = when (nextTab) {
                TAB_HEALTH -> "Health"
                TAB_DEEP -> "Deep"
                else -> "Live"
            }
            stripBuilder.addAction(
                Action.Builder()
                    .setTitle(nextLabel)
                    .setOnClickListener {
                        activeTabId = nextTab
                        invalidate()
                    }
                    .build()
            )
        }

        val gridBuilder = GridTemplate.Builder()
            .setSingleList(listBuilder.build())
            .setActionStrip(stripBuilder.build())

        if (standalone) {
            val veh = ObdCaptureService.currentVehicle.ifBlank { "OBD2 Pro Link" }
            val tabLbl = when (tabId) {
                TAB_HEALTH -> "Health"
                TAB_DEEP -> "Deep"
                else -> "Live"
            }
            gridBuilder.setTitle("$veh • $tabLbl")
            gridBuilder.setHeaderAction(Action.APP_ICON)
        }

        return gridBuilder.build()
    }

    override fun onGetTemplate(): Template {
        val live = runCatching { JSONObject(ObdCaptureService.liveSnapshotJson) }.getOrElse { JSONObject() }
        val hv = runCatching { JSONObject(ObdCaptureService.hvBmsJson) }.getOrElse { JSONObject() }
        val extra = runCatching { JSONObject(ObdCaptureService.extraSensorsJson) }.getOrElse { JSONObject() }
        val diag = runCatching { JSONObject(ObdCaptureService.diagSnapshotJson) }.getOrElse { JSONObject() }

        val veh = ObdCaptureService.currentVehicle.ifBlank { "OBD2 Pro Link" }
        val carKey = detectCarKey(ObdCaptureService.currentVin, veh)
        val isHybrid = hv.length() > 0 || veh.contains("Hybrid", ignoreCase = true)

        if (carContext.carAppApiLevel < 6) {
            return buildGridForTab(activeTabId, carKey, isHybrid, live, hv, extra, diag, standalone = true)
        }

        val embeddedGrid = buildGridForTab(activeTabId, carKey, isHybrid, live, hv, extra, diag, standalone = false)

        return TabTemplate.Builder(object : TabTemplate.TabCallback {
            override fun onTabSelected(tabContentId: String) {
                activeTabId = tabContentId
                invalidate()
            }
        })
            .setHeaderAction(Action.APP_ICON)
            .addTab(
                Tab.Builder()
                    .setTitle("Live")
                    .setIcon(renderTabIconBitmap("L"))
                    .setContentId(TAB_LIVE)
                    .build()
            )
            .addTab(
                Tab.Builder()
                    .setTitle("Health")
                    .setIcon(renderTabIconBitmap("H"))
                    .setContentId(TAB_HEALTH)
                    .build()
            )
            .addTab(
                Tab.Builder()
                    .setTitle("Deep")
                    .setIcon(renderTabIconBitmap("D"))
                    .setContentId(TAB_DEEP)
                    .build()
            )
            .setActiveTabContentId(activeTabId)
            .setTabContents(TabContents.Builder(embeddedGrid).build())
            .build()
    }
}
