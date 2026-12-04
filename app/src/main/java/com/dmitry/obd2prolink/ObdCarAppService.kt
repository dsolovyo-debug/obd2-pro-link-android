package com.dmitry.obd2prolink

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.validation.HostValidator
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import java.util.Locale

class ObdCarAppService : CarAppService() {
    // Debug APK: allow any host (Desktop Head Unit / testing). Play build: only Google's approved
    // Android Auto hosts may bind, so other apps on the phone can't read live vehicle data (Claude).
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
    private var pageIndex = 0 // 0 = Custom Live, 1 = Health & Faults, 2 = Temps & Power

    private val refreshTick = object : Runnable {
        override fun run() {
            invalidate()
            handler.postDelayed(this, 2000L)
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                handler.removeCallbacks(refreshTick)
                handler.postDelayed(refreshTick, 2000L)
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

    private fun buildParamRow(
        key: String,
        live: JSONObject,
        hv: JSONObject,
        extra: JSONObject,
        diag: JSONObject
    ): Row {
        return when (key) {
            "rpm_speed" -> {
                val rpm = fmtInt(optD(live, "rpm"))
                val mph = fmtInt(optD(live, "mph"))
                val load = fmtInt(optD(live, "load"))
                Row.Builder().setTitle("Engine & Speed").addText("$rpm RPM  •  $mph mph  •  Load $load%").build()
            }
            "coolant" -> {
                val clt = fmtInt(optD(live, "coolantF"))
                val iat = fmtInt(optD(live, "intakeF"))
                Row.Builder().setTitle("Coolant & Intake").addText("Coolant ${clt}°F  •  Intake ${iat}°F").build()
            }
            "oil_temp" -> {
                val oil = fmtInt(optD(extra, "oilTempF"))
                val clt = fmtInt(optD(live, "coolantF"))
                Row.Builder().setTitle("Oil & Coolant Temp").addText("Oil ${oil}°F  •  Coolant ${clt}°F").build()
            }
            "volts" -> {
                val v = fmt2(optD(live, "volts"))
                val status = optD(live, "volts")?.let { if (it < 12.1) "Low" else if (it > 15.0) "High" else "Normal" } ?: "Standby"
                Row.Builder().setTitle("12V Battery System").addText("${v} V  ($status)").build()
            }
            "fuel_trims" -> {
                val stft = optD(live, "stft")?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                val ltft = optD(live, "ltft")?.let { String.format(Locale.US, "%+.1f%%", it) } ?: "--"
                Row.Builder().setTitle("Fuel Trims").addText("STFT $stft  •  LTFT $ltft").build()
            }
            "hv_bms" -> {
                val soc = fmt1(optD(hv, "socPct"))
                val pv = fmt1(optD(hv, "packV"))
                val pa = optD(hv, "currentA")?.let { String.format(Locale.US, "%+.1f A", it) } ?: "--"
                Row.Builder().setTitle("Hybrid HV Pack").addText("SOC $soc%  •  ${pv}V  •  $pa").build()
            }
            "hv_delta" -> {
                val dmv = fmtInt(optD(hv, "cellDeltaMv"))
                val soh = fmt1(optD(extra, "hvSohPct"))
                Row.Builder().setTitle("HV Balance & Health").addText("Cell Δ ${dmv} mV  •  SOH $soh%").build()
            }
            "tpms" -> {
                val tpms = extra.optJSONObject("tpms") ?: JSONObject()
                val fl = fmtInt(optD(tpms, "tpmsFlPsi"))
                val fr = fmtInt(optD(tpms, "tpmsFrPsi"))
                val rl = fmtInt(optD(tpms, "tpmsRlPsi"))
                val rr = fmtInt(optD(tpms, "tpmsRrPsi"))
                Row.Builder().setTitle("Tire Pressures (PSI)").addText("FL $fl  •  FR $fr  •  RL $rl  •  RR $rr").build()
            }
            "maf_load" -> {
                val maf = fmt1(optD(live, "maf"))
                val load = fmtInt(optD(live, "load"))
                Row.Builder().setTitle("Airflow & Load").addText("MAF $maf g/s  •  Load $load%").build()
            }
            "throttle_timing" -> {
                val rpmVal = optD(live, "rpm")
                val thrStr = if (rpmVal != null && rpmVal == 0.0 && hv.length() > 0) "0% (EV)" else "${fmtInt(optD(live, "throttle"))}%"
                val ign = fmt1(optD(live, "timingDeg"))
                Row.Builder().setTitle("Throttle & Timing").addText("Throttle $thrStr  •  Timing ${ign}°").build()
            }
            "odometer" -> {
                val odo = optD(extra, "odometerMi")?.let { String.format(Locale.US, "%,.0f mi", it) } ?: "--"
                Row.Builder().setTitle("Odometer").addText(odo).build()
            }
            else -> {
                val dtcs = diag.optJSONArray("dtcs")
                val cnt = dtcs?.length() ?: 0
                val im = diag.optJSONObject("im")
                val imTxt = if (im != null) "${im.optInt("readyCount", 0)}/${im.optInt("supportedCount", 0)} I/M" else "I/M --"
                val codeTxt = if (cnt > 0) (0 until minOf(cnt, 3)).joinToString(", ") { dtcs?.optString(it) ?: "" } else "All Clear"
                Row.Builder().setTitle("Faults & Readiness").addText("$cnt DTC ($codeTxt)  •  $imTxt").build()
            }
        }
    }

    override fun onGetTemplate(): Template {
        val live = runCatching { JSONObject(ObdCaptureService.liveSnapshotJson) }.getOrElse { JSONObject() }
        val hv = runCatching { JSONObject(ObdCaptureService.hvBmsJson) }.getOrElse { JSONObject() }
        val extra = runCatching { JSONObject(ObdCaptureService.extraSensorsJson) }.getOrElse { JSONObject() }
        val diag = runCatching { JSONObject(ObdCaptureService.diagSnapshotJson) }.getOrElse { JSONObject() }

        val running = ObdCaptureService.isRunning
        val connected = ObdCaptureService.isBleConnected
        val veh = ObdCaptureService.currentVehicle.ifBlank { "OBD2 Pro Link" }
        val isHybrid = hv.length() > 0 || veh.contains("Hybrid", ignoreCase = true)

        val paneBuilder = Pane.Builder()

        if (!running && live.length() == 0) {
            paneBuilder.addRow(
                Row.Builder()
                    .setTitle("Scanner Standby")
                    .addText("Tap Start Capture below to connect to your OBD2 adapter.")
                    .build()
            )
            paneBuilder.addRow(
                Row.Builder()
                    .setTitle("Vehicle Profile")
                    .addText(veh)
                    .build()
            )
            paneBuilder.addRow(
                Row.Builder()
                    .setTitle("Customize Parameters")
                    .addText("Pick your 4 live metrics in Fleet -> Tool Settings on your phone.")
                    .build()
            )
        } else {
            val keys: List<String> = when (pageIndex) {
                0 -> {
                    val saved = AppConfig.getCarAutoParams(carContext)
                    if (saved.isNotEmpty() && saved.first() != "auto") saved.take(4)
                    else if (isHybrid) listOf("hv_bms", "coolant", "volts", "rpm_speed")
                    else listOf("coolant", "fuel_trims", "volts", "rpm_speed")
                }
                1 -> listOf("faults", "volts", "fuel_trims", "tpms")
                else -> if (isHybrid) listOf("hv_bms", "hv_delta", "oil_temp", "throttle_timing")
                        else listOf("oil_temp", "maf_load", "throttle_timing", "odometer")
            }
            keys.take(4).forEach { k ->
                paneBuilder.addRow(buildParamRow(k, live, hv, extra, diag))
            }
        }

        val capLabel = if (running) (if (connected) "Stop Capture" else "Stop Scan") else "Start Capture"
        paneBuilder.addAction(
            Action.Builder()
                .setTitle(capLabel)
                .setOnClickListener { toggleCapture() }
                .build()
        )
        val nextLbl = when (pageIndex) {
            0 -> "Health Page"
            1 -> "Deep Page"
            else -> "Live Page"
        }
        paneBuilder.addAction(
            Action.Builder()
                .setTitle(nextLbl)
                .setOnClickListener {
                    pageIndex = (pageIndex + 1) % 3
                    invalidate()
                }
                .build()
        )

        val pageName = when (pageIndex) {
            0 -> "Live"
            1 -> "Health"
            else -> "Deep"
        }
        val title = "$veh • $pageName"

        return PaneTemplate.Builder(paneBuilder.build())
            .setTitle(title)
            .setHeaderAction(Action.APP_ICON)
            .build()
    }
}
