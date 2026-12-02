package com.dmitry.obd2prolink

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.io.File
import java.util.*

class ObdCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.dmitry.obd2prolink.ACTION_START"
        const val ACTION_STOP = "com.dmitry.obd2prolink.ACTION_STOP"
        const val CHANNEL_ID = "obd2_capture_channel"
        const val NOTIF_ID = 4201
        const val SUMMARY_NOTIF_ID = 4202

        @Volatile var activeInstance: ObdCaptureService? = null
        @Volatile var isRunning = false
        @Volatile var isBleConnected = false
        @Volatile var statusText = "Standby (Waiting for Car Bluetooth)"
        @Volatile var currentSessionId = ""
        @Volatile var currentVehicle = "Fleet Vehicle"
        @Volatile var currentVin = ""
        @Volatile var remainingSeconds = 0L
        @Volatile var currentTotalRows = 0
        @Volatile var liveSnapshotJson = "{}"
        @Volatile var hvBmsJson = ""
        @Volatile var extraSensorsJson = "{}"
        @Volatile var diagSnapshotJson = "{}"
        @Volatile var interactivePauseUntilMs = 0L
        @Volatile var needsScannerPicker = false

        suspend fun sendLiveCommand(cmd: String): String {
            val inst = activeInstance ?: return "NOT CONNECTED"
            if (!inst.ble.isConnected) return "NOT CONNECTED"
            // Cleanly pause background polling while an interactive Topology/UDS scan runs
            interactivePauseUntilMs = System.currentTimeMillis() + 6000L
            return inst.ble.sendCommand(cmd, 2500L)
        }
    }

    private val errHandler = CoroutineExceptionHandler { _, t -> statusText = "Capture recovered from error: ${t.message ?: t::class.java.simpleName}" }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errHandler)
    private var captureJob: Job? = null
    private var syncJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var db: ObdLocalDb
    internal lateinit var ble: VgateBleClient

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        db = ObdLocalDb(this)
        ble = VgateBleClient(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCaptureAndSelf("Stopped by user")
            return START_NOT_STICKY
        }
        if (isRunning) return START_STICKY

        isRunning = true
        isBleConnected = false
        currentTotalRows = 0
        val durationMin = AppConfig.getDurationMinutes(this)
        remainingSeconds = durationMin * 60L
        val triggerName = intent?.getStringExtra("trigger_device") ?: "Manual"
        val targetAddress = intent?.getStringExtra("target_address")
        needsScannerPicker = false
        startForegroundCompat("Connecting to IOS-Vlink ($triggerName)...")

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OBD2ProLink::CaptureLock").apply {
            acquire((durationMin + 2) * 60_000L)
        }

        syncJob?.cancel()
        syncJob = scope.launch {
            while (currentCoroutineContext().isActive && isRunning) {
                delay(10_000L)
                if (AppConfig.isCloudSyncEnabled(this@ObdCaptureService)) {
                    val (flushed, _) = DriveSyncManager.flushQueue(this@ObdCaptureService, db)
                    if (flushed > 0 && db.countPendingBatches().first == 0) {
                        db.wipeSyncedLocalLogs()
                    }
                }
            }
        }
        captureJob = scope.launch {
            runCaptureLoop(durationMin, triggerName, targetAddress)
        }
        return START_STICKY
    }

    private suspend fun runCaptureLoop(durationMin: Int, triggerName: String, targetAddress: String? = null) {
        val sessionId = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        currentSessionId = sessionId
        var vehicleName = "Fleet Vehicle"
        var detectedVin = ""
        var totalRows = 0
        val pendingRows = mutableListOf<JSONObject>()
        val dtcList = mutableListOf<String>()
        val rawReplies = JSONObject()
        var metaSent = false

        try {
            updateStatus("Scanning for IOS-Vlink ($triggerName)...")
            if (triggerName != "Manual") delay(4000)

            var connected = false
            val maxAttempts = if (!targetAddress.isNullOrBlank()) 2 else 2
            for (attempt in 1..maxAttempts) {
                if (!currentCoroutineContext().isActive) break
                val label = if (!targetAddress.isNullOrBlank()) targetAddress else "OBD2 scanner"
                updateStatus("Connecting to $label (attempt $attempt/$maxAttempts)...")
                if (ble.scanAndConnect(6500L, targetAddress)) {
                    connected = true
                    break
                }
                delay(1500)
            }

            if (!connected) {
                if (triggerName == "Manual") needsScannerPicker = true
                updateStatus("No known scanner found — tap to pick a new Bluetooth scanner")
                return
            }
            isBleConnected = true

            updateStatus("Initializing ELM327 on CAN 500k...")
            if (!ble.initElm327()) {
                updateStatus("ELM327 init failed (no ECU reply)")
                return
            }

            // Auto-VIN
            val vinRaw = ble.sendCommand("0902", 3000)
            detectedVin = ObdDecoders.decodeVin(vinRaw).orEmpty()
            vehicleName = AppConfig.identifyFleetVehicle(detectedVin)
            currentVin = detectedVin
            currentVehicle = vehicleName
            rawReplies.put("0902", vinRaw)

            // Initial DTC sweep
            val d03 = ble.sendCommand("03", 2500)
            val d07 = ble.sendCommand("07", 2500)
            val d0a = ble.sendCommand("0A", 2500)
            rawReplies.put("03", d03)
            rawReplies.put("07", d07)
            rawReplies.put("0A", d0a)
            dtcList.addAll(ObdDecoders.decodeDtcs(d03, "43"))
            dtcList.addAll(ObdDecoders.decodeDtcs(d07, "47"))
            dtcList.addAll(ObdDecoders.decodeDtcs(d0a, "4A"))

            // Multi-ECU 0100 discovery snapshot
            ble.sendCommand("ATH1", 1000)
            rawReplies.put("0100_ATH1", ble.sendCommand("0100", 2500))
            rawReplies.put("0120_ATH1", ble.sendCommand("0120", 2500))
            ble.sendCommand("ATH0", 1000)

            db.upsertSession(sessionId, vehicleName, detectedVin, 0, dtcList.size)
            val replayCarKey = carKeyFromVin(detectedVin)
            val replayTmpFile = initReplayFile(replayCarKey, vehicleName, detectedVin, sessionId)

            // Initial Hyundai Hybrid HV Battery BMS snapshot (7E4 -> 220101)
            if (detectedVin.startsWith("KMH")) {
                ble.sendCommand("ATSH7E4", 1000)
                ble.sendCommand("ATCRA7EC", 1000)
                val bmsRaw = ble.sendCommand("220101", 2500)
                ble.sendCommand("ATSH7DF", 1000)
                ble.sendCommand("ATCRA", 1000)
                rawReplies.put("7E4_220101", bmsRaw)
                ObdDecoders.decodeHyundaiHvBms(bmsRaw)?.let { hvBmsJson = it.toString() }
            }

            val endAtMs = System.currentTimeMillis() + durationMin * 60_000L
            var lastFlushMs = System.currentTimeMillis()
            var cycle = 0
            var lastCoolant: Double? = null
            var lastIntake: Double? = null
            var lastStft: Double? = null
            var lastLtft: Double? = null
            var lastVolt: Double? = null
            var lastMapKpa: Double? = null
            var lastTiming: Double? = null
            var lastFuelRailPsi: Double? = null
            var lastO2Lambda: Double? = null
            var lastO2Ma: Double? = null
            var lastCat1F: Double? = null
            var lastCat2F: Double? = null
            var lastEgrPct: Double? = null
            var lastEvapPurgePct: Double? = null
            var lastEvapVaporKpa: Double? = null
            var lastFuelLevelPct: Double? = null
            var lastAmbientF: Double? = null
            var lastBaroKpa: Double? = null
            var lastActualTqPct: Double? = null
            var lastFuelRateGs: Double? = null
            var lastOdoMiles: Double? = null
            var lastOilTempF: Double? = null
            var lastTpms: JSONObject? = null
            var lastDct: JSONObject? = null
            var lastAtf: JSONObject? = null
            var lastHvSoh: JSONObject? = null
            var last12vIbs: JSONObject? = null
            var lastHvCooling: JSONObject? = null
            var lastChassis: JSONObject? = null
            var lastHvac: JSONObject? = null
            var lastUdsModules = JSONObject()
            var last30sPollMs = 0L
            var lastDiagPollMs = 0L
            var latestDiagObj: JSONObject? = null
            var maxCoolantF: Double? = null
            var minVolt: Double? = null
            var maxVolt: Double? = null
            var ltftSum = 0.0
            var ltftCount = 0
            var maxHvDeltaMv = 0L
            var maxMisfires = 0

            while (currentCoroutineContext().isActive && ble.isConnected && System.currentTimeMillis() < endAtMs) {
                val now = System.currentTimeMillis()
                if (now < interactivePauseUntilMs) {
                    delay(250L)
                    continue
                }
                val remSec = ((endAtMs - now) / 1000L).coerceAtLeast(0L)
                remainingSeconds = remSec
                val remMin = remSec / 60
                val remS = remSec % 60

                val rpm = ObdDecoders.decodeRpm(ble.sendCommand("010C", 1500))
                val spd = ObdDecoders.decodeSpeedMph(ble.sendCommand("010D", 1500))
                val load = ObdDecoders.decodeLoadPct(ble.sendCommand("0104", 1500))
                val thr = ObdDecoders.decodeThrottlePct(ble.sendCommand("0111", 1500))
                val pedalD = ObdDecoders.decodePct(ble.sendCommand("0149", 1200), "49")
                val maf = if ((rpm ?: 0.0) > 400.0) ObdDecoders.decodeMafGs(ble.sendCommand("0110", 1500)) else null


                // 2-minute automatic Diagnostic Monitor Tier (DTCs + auto-Freeze Frame on fault + I/M Readiness + Mode 06 Misfires)
                if (now - lastDiagPollMs >= 120_000L) {
                    lastDiagPollMs = now
                    val sd03 = ble.sendCommand("03", 2000)
                    val sd07 = ble.sendCommand("07", 2000)
                    val sd0a = ble.sendCommand("0A", 2000)
                    val curDtcs = mutableListOf<String>()
                    curDtcs.addAll(ObdDecoders.decodeDtcs(sd03, "43"))
                    curDtcs.addAll(ObdDecoders.decodeDtcs(sd07, "47"))
                    curDtcs.addAll(ObdDecoders.decodeDtcs(sd0a, "4A"))

                    ble.sendCommand("ATSH7E0", 600); ble.sendCommand("ATCRA7E8", 600)
                    val imObj = ObdDecoders.decodeImReadiness(ble.sendCommand("0101", 1800))
                    ble.sendCommand("ATSH7DF", 600); ble.sendCommand("ATCRA", 600)

                    // Auto-capture Freeze Frame (Mode 02) ONLY when a fault code is present
                    var ffObj: JSONObject? = null
                    if (curDtcs.isNotEmpty()) {
                        ffObj = JSONObject().apply {
                            put("dtc", ble.sendCommand("0202", 1500))
                            put("rpm", ble.sendCommand("020C", 1500))
                            put("mph", ble.sendCommand("020D", 1500))
                            put("load", ble.sendCommand("0204", 1500))
                            put("coolant", ble.sendCommand("0205", 1500))
                            put("stft", ble.sendCommand("0206", 1500))
                            put("ltft", ble.sendCommand("0207", 1500))
                            put("map", ble.sendCommand("020B", 1500))
                        }
                    }

                    // Mode 06 Per-Cylinder Misfire Counters (Cyl 1-4: 06A2-06A5)
                    val m06Obj = JSONObject()
                    for ((cyl, mid) in listOf(Pair("cyl1", "A2"), Pair("cyl2", "A3"), Pair("cyl3", "A4"), Pair("cyl4", "A5"))) {
                        ObdDecoders.decodeMode06Misfire(ble.sendCommand("06$mid", 1800), mid)?.let { (curM, ewmaM) ->
                            m06Obj.put(cyl, JSONObject().apply {
                                put("current", curM)
                                put("ewma10", ewmaM)
                            })
                        }
                    }

                    latestDiagObj = JSONObject().apply {
                        put("ts", SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()))
                        put("dtcs", JSONArray(curDtcs))
                        if (imObj != null) put("im", imObj)
                        if (ffObj != null) put("freezeFrame", ffObj)
                        if (m06Obj.length() > 0) put("mode06", m06Obj)
                    }
                    diagSnapshotJson = latestDiagObj.toString()
                    dtcList.clear()
                    dtcList.addAll(curDtcs)
                }

                // 30-second extended module sweep (Odometer, TPMS 4-wheel, DCT/ATF temps & pressures, HV BMS + SOH, Oil Temp)
                if (now - last30sPollMs >= 30_000L) {
                    last30sPollMs = now
                    lastOdoMiles = ObdDecoders.decodeOdometerMiles(ble.sendCommand("01A6", 1200)) ?: lastOdoMiles
                    val fleetRes = runCatching { pollFleetExtendedUds(ble, detectedVin, lastUdsModules) }.getOrElse { JSONObject() }
                    fleetRes.optString("hvBmsJson").takeIf { it.isNotEmpty() }?.let { hvBmsJson = it }
                    fleetRes.optJSONObject("hvSoh")?.let { lastHvSoh = it }
                    fleetRes.optJSONObject("tpms")?.let { lastTpms = it }
                    fleetRes.optJSONObject("dct")?.let { lastDct = it }
                    fleetRes.optJSONObject("atf")?.let { lastAtf = it }
                    if (fleetRes.has("oilTempF")) lastOilTempF = fleetRes.optDouble("oilTempF")
                    fleetRes.optJSONObject("ibs12v")?.let { last12vIbs = it }
                    fleetRes.optJSONObject("hvCooling")?.let { lastHvCooling = it }
                    fleetRes.optJSONObject("chassis")?.let { lastChassis = it }
                    fleetRes.optJSONObject("hvac")?.let { lastHvac = it }
                    val snapExtra = JSONObject().apply {
                        lastOdoMiles?.let { put("odometerMi", Math.round(it * 10.0) / 10.0) }
                        lastOilTempF?.let { put("oilTempF", it) }
                        lastTpms?.let { put("tpms", it) }
                        lastDct?.let { put("dct", it) }
                        lastAtf?.let { put("atf", it) }
                        lastHvSoh?.let { put("hvSohPct", it.optDouble("hvSohPct")) }
                        last12vIbs?.let { put("ibs12v", it) }
                        lastHvCooling?.let { put("hvCooling", it) }
                        lastChassis?.let { put("chassis", it) }
                        lastHvac?.let { put("hvac", it) }
                        if (lastUdsModules.length() > 0) put("udsModules", lastUdsModules)
                    }
                    extraSensorsJson = snapExtra.toString()
                }
                if (cycle % 5 == 0) {
                    lastCoolant = ObdDecoders.decodeCoolantF(ble.sendCommand("0105", 1500)) ?: lastCoolant
                    lastIntake = ObdDecoders.decodeIntakeF(ble.sendCommand("010F", 1500)) ?: lastIntake
                    lastStft = ObdDecoders.decodeFuelTrimPct(ble.sendCommand("0106", 1500), "06") ?: lastStft
                    lastLtft = ObdDecoders.decodeFuelTrimPct(ble.sendCommand("0107", 1500), "07") ?: lastLtft
                    lastVolt = ObdDecoders.decodeControlVoltage(ble.sendCommand("0142", 1500))
                        ?: ObdDecoders.decodeAtrv(ble.sendCommand("ATRV", 1500))
                        ?: lastVolt
                    lastMapKpa = ObdDecoders.decodeMapKpa(ble.sendCommand("010B", 1200)) ?: lastMapKpa
                    lastTiming = ObdDecoders.decodeTimingDeg(ble.sendCommand("010E", 1200)) ?: lastTiming
                    lastFuelRailPsi = ObdDecoders.decodeFuelRailPsi(ble.sendCommand("0159", 1200)) ?: lastFuelRailPsi
                    ObdDecoders.decodeO2LambdaAndMa(ble.sendCommand("0134", 1200))?.let {
                        lastO2Lambda = it.first
                        lastO2Ma = it.second
                    }
                    lastActualTqPct = ObdDecoders.decodeActualTorquePct(ble.sendCommand("0162", 1200)) ?: lastActualTqPct
                    lastFuelRateGs = ObdDecoders.decodeFuelRateGs(ble.sendCommand("019D", 1200)) ?: lastFuelRateGs
                }
                if (cycle % 15 == 0) {
                    lastCat1F = ObdDecoders.decodeCatTempF(ble.sendCommand("013C", 1200), "3C") ?: lastCat1F
                    lastCat2F = ObdDecoders.decodeCatTempF(ble.sendCommand("013E", 1200), "3E") ?: lastCat2F
                    lastEgrPct = ObdDecoders.decodePct(ble.sendCommand("012C", 1200), "2C") ?: lastEgrPct
                    lastEvapPurgePct = ObdDecoders.decodePct(ble.sendCommand("012E", 1200), "2E") ?: lastEvapPurgePct
                    lastEvapVaporKpa = ObdDecoders.decodeEvapVaporKpa(ble.sendCommand("0153", 1200)) ?: lastEvapVaporKpa
                    lastFuelLevelPct = ObdDecoders.decodePct(ble.sendCommand("012F", 1200), "2F") ?: lastFuelLevelPct
                    lastAmbientF = ObdDecoders.decodeAmbientF(ble.sendCommand("0146", 1200)) ?: lastAmbientF
                    lastBaroKpa = ObdDecoders.decodeBaroKpa(ble.sendCommand("0133", 1200)) ?: lastBaroKpa
                }

                val row = JSONObject().apply {
                    put("ts", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.format(Date()))
                    if (rpm != null) put("rpm", Math.round(rpm * 10.0) / 10.0)
                    if (spd != null) put("mph", Math.round(spd * 10.0) / 10.0)
                    if (load != null) put("load", Math.round(load * 10.0) / 10.0)
                    if (thr != null) put("throttle", Math.round(thr * 10.0) / 10.0)
                    if (maf != null) put("maf", Math.round(maf * 100.0) / 100.0)
                    lastCoolant?.let { put("coolantF", Math.round(it * 10.0) / 10.0) }
                    lastIntake?.let { put("intakeF", Math.round(it * 10.0) / 10.0) }
                    lastStft?.let { put("stft", Math.round(it * 10.0) / 10.0) }
                    lastLtft?.let { put("ltft", Math.round(it * 10.0) / 10.0) }
                    lastVolt?.let { put("volts", Math.round(it * 100.0) / 100.0) }
                    if (pedalD != null) put("pedalD", Math.round(pedalD * 10.0) / 10.0)
                    lastMapKpa?.let { put("mapKpa", Math.round(it * 10.0) / 10.0) }
                    lastTiming?.let { put("timingDeg", Math.round(it * 10.0) / 10.0) }
                    lastFuelRailPsi?.let { put("fuelRailPsi", Math.round(it * 10.0) / 10.0) }
                    lastO2Lambda?.let { put("o2Lambda", Math.round(it * 1000.0) / 1000.0) }
                    lastO2Ma?.let { put("o2CurrentMa", Math.round(it * 100.0) / 100.0) }
                    lastCat1F?.let { put("catTemp1F", Math.round(it * 10.0) / 10.0) }
                    lastCat2F?.let { put("catTemp2F", Math.round(it * 10.0) / 10.0) }
                    lastEgrPct?.let { put("egrPct", Math.round(it * 10.0) / 10.0) }
                    lastEvapPurgePct?.let { put("evapPurgePct", Math.round(it * 10.0) / 10.0) }
                    lastEvapVaporKpa?.let { put("evapVaporKpa", Math.round(it * 100.0) / 100.0) }
                    lastFuelLevelPct?.let { put("fuelLevelPct", Math.round(it * 10.0) / 10.0) }
                    lastAmbientF?.let { put("ambientF", Math.round(it * 10.0) / 10.0) }
                    lastBaroKpa?.let { put("baroKpa", Math.round(it * 10.0) / 10.0) }
                    lastActualTqPct?.let { put("actualTqPct", Math.round(it * 10.0) / 10.0) }
                    lastFuelRateGs?.let { put("fuelRateGs", Math.round(it * 100.0) / 100.0) }
                    if (hvBmsJson.isNotEmpty()) {
                        runCatching {
                            val hb = JSONObject(hvBmsJson)
                            put("hvSoc", hb.optDouble("socPct"))
                            put("hvPackV", hb.optDouble("packV"))
                            put("hvPackA", hb.optDouble("currentA"))
                            put("hvCellDeltaMv", hb.optLong("cellDeltaMv"))
                            if (hb.has("driveMotorRpm")) put("driveMotorRpm", hb.optInt("driveMotorRpm"))
                            if (hb.has("isolationKohm")) put("isolationKohm", hb.optInt("isolationKohm"))
                            if (hb.has("inverterCapV")) put("inverterCapV", hb.optInt("inverterCapV"))
                            if (hb.has("hvFanHz")) put("hvFanHz", hb.optInt("hvFanHz"))
                            if (hb.has("lifetimeChargeKwh")) put("lifetimeChargeKwh", hb.optDouble("lifetimeChargeKwh"))
                            if (hb.has("lifetimeDischargeKwh")) put("lifetimeDischargeKwh", hb.optDouble("lifetimeDischargeKwh"))
                        }
                    }
                    lastOdoMiles?.let { put("odometerMi", Math.round(it * 10.0) / 10.0) }
                    lastOilTempF?.let { put("oilTempF", it) }
                    lastHvSoh?.let { put("hvSohPct", it.optDouble("hvSohPct")) }
                    lastTpms?.let { tp ->
                        tp.keys().forEach { k -> put(k, tp.get(k)) }
                    }
                    lastDct?.let { dc ->
                        dc.keys().forEach { k -> put(k, dc.get(k)) }
                    }
                    lastAtf?.let { af ->
                        af.keys().forEach { k ->
                            if (k != "cmd" && k != "rawHex" && k != "summary") put(k, af.get(k))
                        }
                    }
                    last12vIbs?.let { ibs -> ibs.keys().forEach { k -> put(k, ibs.get(k)) } }
                    lastHvCooling?.let { hc -> hc.keys().forEach { k -> put(k, hc.get(k)) } }
                    lastChassis?.let { ch -> ch.keys().forEach { k -> put(k, ch.get(k)) } }
                    lastHvac?.let { hv -> hv.keys().forEach { k -> put(k, hv.get(k)) } }
                    if (lastUdsModules.length() > 0) {
                        val udsSummary = JSONObject()
                        lastUdsModules.keys().forEach { k ->
                            lastUdsModules.optJSONObject(k)?.let { m ->
                                udsSummary.put(k, m.optString("summary", m.optString("rawHex")))
                            }
                        }
                        put("uds", udsSummary)
                    }
                    latestDiagObj?.optJSONObject("im")?.let { im ->
                        put("imReady", im.optInt("readyCount"))
                        put("imTotal", im.optInt("supportedCount"))
                        put("milOn", im.optBoolean("milOn"))
                    }
                    latestDiagObj?.optJSONObject("mode06")?.let { m6 ->
                        var totCur = 0
                        m6.keys().forEach { ck -> totCur += m6.optJSONObject(ck)?.optInt("current", 0) ?: 0 }
                        put("misfireCurTotal", totCur)
                    }
                }
                liveSnapshotJson = row.toString()
                lastCoolant?.let { c -> if (maxCoolantF == null || c > maxCoolantF!!) maxCoolantF = c }
                lastVolt?.let { v ->
                    if (minVolt == null || v < minVolt!!) minVolt = v
                    if (maxVolt == null || v > maxVolt!!) maxVolt = v
                }
                lastLtft?.let { l -> ltftSum += l; ltftCount++ }
                if (row.has("hvCellDeltaMv")) {
                    val d = row.optLong("hvCellDeltaMv", 0L)
                    if (d > maxHvDeltaMv) maxHvDeltaMv = d
                }
                if (row.has("misfireCurTotal")) {
                    val mf = row.optInt("misfireCurTotal", 0)
                    if (mf > maxMisfires) maxMisfires = mf
                }
                pendingRows.add(row)
                totalRows++
                currentTotalRows = totalRows
                cycle++

                updateStatus(String.format(Locale.US, "Recording %s (%02d:%02d left) • %d rows", vehicleName, remMin, remS, totalRows))

                if (System.currentTimeMillis() - lastFlushMs >= 10_000L && pendingRows.isNotEmpty()) {
                    persistAndSyncBatch(
                        sessionId, vehicleName, detectedVin, triggerName,
                        pendingRows, !metaSent, if (!metaSent) dtcList else emptyList(),
                        if (!metaSent) rawReplies else null, totalRows, dtcList.size
                    )
                    appendReplayRows(replayTmpFile, pendingRows)
                    commitReplayFile(replayTmpFile, replayCarKey, totalRows)
                    metaSent = true
                    pendingRows.clear()
                    lastFlushMs = System.currentTimeMillis()
                }
            }

            if (pendingRows.isNotEmpty() || !metaSent) {
                persistAndSyncBatch(
                    sessionId, vehicleName, detectedVin, triggerName,
                    pendingRows, !metaSent, if (!metaSent) dtcList else emptyList(),
                    if (!metaSent) rawReplies else null, totalRows, dtcList.size
                )
                appendReplayRows(replayTmpFile, pendingRows)
                commitReplayFile(replayTmpFile, replayCarKey, totalRows)
                pendingRows.clear()
            }

            runCatching { ble.sendCommand("ATPC", 800) }
            val cloudOn = AppConfig.isCloudSyncEnabled(this)
            if (cloudOn) {
                DriveSyncManager.flushQueue(this, db)
                if (db.countPendingBatches().first == 0) {
                    db.wipeSyncedLocalLogs()
                }
            }
            updateStatus("Completed $vehicleName ($totalRows rows) — auto-disconnected")
            if (totalRows >= 5) {
                postTripSummaryNotification(
                    vehicleName = vehicleName,
                    totalRows = totalRows,
                    dtcCount = dtcList.size,
                    maxMisfires = maxMisfires,
                    maxCoolantF = maxCoolantF,
                    minVolt = minVolt,
                    maxVolt = maxVolt,
                    avgLtft = if (ltftCount > 0) ltftSum / ltftCount else null,
                    maxHvDeltaMv = maxHvDeltaMv,
                    cloudSynced = cloudOn
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            updateStatus("Capture interrupted (${t::class.java.simpleName}: ${t.message?.take(60) ?: "unknown"})")
        } finally {
            getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putLong("last_capture_end_ms", System.currentTimeMillis()).apply()
            ble.disconnect()
            isBleConnected = false
            currentVin = ""
            currentVehicle = ""
            hvBmsJson = ""
            releaseWakeLock()
            isRunning = false
            stopForeground(STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }


    private suspend fun pollFleetExtendedUds(
        ble: VgateBleClient,
        vin: String,
        udsOut: JSONObject
    ): JSONObject {
        val res = JSONObject()
        when {
            vin.startsWith("KMH") -> pollHyundaiUds(ble, udsOut, res)
            vin.startsWith("4S3") || vin.startsWith("JF") -> pollSubaruUds(ble, udsOut, res)
            vin.startsWith("WDD") || vin.startsWith("WDB") -> pollMercedesUds(ble, udsOut, res)
            vin.startsWith("2HK") || vin.startsWith("5J6") || vin.startsWith("1HG") || vin.startsWith("JHM") -> pollHondaUds(ble, udsOut)
        }
        return res
    }

    private suspend fun pollHyundaiUds(ble: VgateBleClient, udsOut: JSONObject, res: JSONObject) {
        ble.sendCommand("ATSH7E4", 700); ble.sendCommand("ATCRA7EC", 700)
        ObdDecoders.decodeHyundaiHvBms(ble.sendCommand("220101", 2000))?.let { res.put("hvBmsJson", it.toString()) }
        ObdDecoders.decodeHyundaiHvSoh(ble.sendCommand("220105", 1800))?.let { res.put("hvSoh", it) }
        ObdDecoders.decodeHyundaiHvCooling(ble.sendCommand("220106", 1600))?.let { res.put("hvCooling", it) }

        ble.sendCommand("ATSH7A0", 700); ble.sendCommand("ATCRA7A8", 700)
        ObdDecoders.decodeHyundaiTpms(ble.sendCommand("22C00B", 2000))?.let { res.put("tpms", it) }

        ble.sendCommand("ATSH7E1", 700); ble.sendCommand("ATCRA7E9", 700)
        ObdDecoders.decodeHyundaiDct(ble.sendCommand("2201A5", 2000))?.let { res.put("dct", it) }
        ObdDecoders.decodeHyundaiAtf(ble.sendCommand("2201A0", 1800))?.let { res.put("atf", it) }

        ble.sendCommand("ATSH7E0", 700); ble.sendCommand("ATCRA7E8", 700)
        ObdDecoders.decodeHyundaiOilTempF(ble.sendCommand("22E001", 1800))?.let { res.put("oilTempF", it) }
        ObdDecoders.decodeHyundai12vIbs(ble.sendCommand("22ED27", 1800))?.let { res.put("ibs12v", it) }

        ble.sendCommand("ATSH770", 700); ble.sendCommand("ATCRA778", 700)
        ObdDecoders.decodeFleetUdsModule("elantra", "22BC03", ble.sendCommand("22BC03", 1600))?.let { udsOut.put("elantra_22BC03", it) }
        ObdDecoders.decodeFleetUdsModule("elantra", "22BC04", ble.sendCommand("22BC04", 1600))?.let { udsOut.put("elantra_22BC04", it) }

        ble.sendCommand("ATSH7D1", 700); ble.sendCommand("ATCRA7D9", 700)
        ObdDecoders.decodeHyundaiChassis(ble.sendCommand("220104", 1600))?.let { res.put("chassis", it) }

        ble.sendCommand("ATSH7B3", 700); ble.sendCommand("ATCRA7BB", 700)
        ObdDecoders.decodeHyundaiHvac(ble.sendCommand("220101", 1500))?.let { res.put("hvac", it) }

        // Read-only Drive Mode & Lane Centering discovery probes (HPCM 7E2, Cluster 7C6, ADAS 7D0)
        ble.sendCommand("ATSH7E2", 600); ble.sendCommand("ATCRA7EA", 600)
        ObdDecoders.decodeFleetUdsModule("elantra", "22E001", ble.sendCommand("22E001", 1400))?.let { udsOut.put("hpcm_22E001", it) }
        ObdDecoders.decodeFleetUdsModule("elantra", "220101", ble.sendCommand("220101", 1400))?.let { udsOut.put("hpcm_220101", it) }

        ble.sendCommand("ATSH7C6", 600); ble.sendCommand("ATCRA7CE", 600)
        ObdDecoders.decodeFleetUdsModule("elantra", "22B001", ble.sendCommand("22B001", 1400))?.let { udsOut.put("clu_22B001", it) }
        ObdDecoders.decodeFleetUdsModule("elantra", "22B002", ble.sendCommand("22B002", 1400))?.let { udsOut.put("clu_22B002", it) }

        ble.sendCommand("ATSH7D0", 600); ble.sendCommand("ATCRA7D8", 600)
        ObdDecoders.decodeFleetUdsModule("elantra", "220101", ble.sendCommand("220101", 1400))?.let { udsOut.put("adas_220101", it) }

        ble.sendCommand("ATSH7DF", 700); ble.sendCommand("ATCRA", 700)
    }

    private suspend fun pollSubaruUds(ble: VgateBleClient, udsOut: JSONObject, res: JSONObject) {
        ble.sendCommand("ATSH7A2", 700); ble.sendCommand("ATCRA7AA", 700)
        ObdDecoders.decodeFleetUdsModule("legacy", "220005", ble.sendCommand("220005", 1600))?.let { udsOut.put("legacy_220005", it) }
        ObdDecoders.decodeFleetUdsModule("legacy", "220023", ble.sendCommand("220023", 1600))?.let { udsOut.put("legacy_220023", it) }
        ObdDecoders.decodeFleetUdsModule("legacy", "2210A1", ble.sendCommand("2210A1", 1600))?.let { udsOut.put("legacy_2210A1", it) }

        ble.sendCommand("ATSH753", 700); ble.sendCommand("ATCRA75B", 700)
        ObdDecoders.decodeFleetUdsModule("legacy", "221022", ble.sendCommand("221022", 1800))?.let {
            udsOut.put("legacy_221022", it)
            if (it.has("tpmsFlPsi")) res.put("tpms", it)
        }

        ble.sendCommand("ATSH746", 700); ble.sendCommand("ATCRA74E", 700)
        ObdDecoders.decodeFleetUdsModule("legacy", "221032", ble.sendCommand("221032", 1600))?.let { udsOut.put("legacy_221032", it) }

        ble.sendCommand("ATSH7E1", 700); ble.sendCommand("ATCRA7E9", 700)
        ObdDecoders.decodeFleetUdsModule("legacy", "221107", ble.sendCommand("221107", 1600))?.let { udsOut.put("legacy_221107", it) }

        ble.sendCommand("ATSH7DF", 700); ble.sendCommand("ATCRA", 700)
    }

    private suspend fun pollMercedesUds(ble: VgateBleClient, udsOut: JSONObject, res: JSONObject) {
        ble.sendCommand("ATSH7E0", 700); ble.sendCommand("ATCRA7E8", 700)
        ObdDecoders.decodeFleetUdsModule("e350", "222017", ble.sendCommand("222017", 1600))?.let { udsOut.put("e350_222017", it) }
        ObdDecoders.decodeFleetUdsModule("e350", "222071", ble.sendCommand("222071", 1600))?.let { udsOut.put("e350_222071", it) }
        ObdDecoders.decodeFleetUdsModule("e350", "222095", ble.sendCommand("222095", 1600))?.let {
            udsOut.put("e350_222095", it)
            if (it.has("oilTempF")) res.put("oilTempF", it.optDouble("oilTempF"))
        }

        ble.sendCommand("ATSH7E1", 700); ble.sendCommand("ATCRA7E9", 700)
        ObdDecoders.decodeFleetUdsModule("e350", "220230", ble.sendCommand("220230", 1600))?.let {
            udsOut.put("e350_220230", it)
            if (it.has("atfTempF")) res.put("atf", it)
        }
        ObdDecoders.decodeFleetUdsModule("e350", "2130", ble.sendCommand("2130", 1600))?.let { udsOut.put("e350_2130", it) }

        ble.sendCommand("ATSH7E5", 700); ble.sendCommand("ATCRA7ED", 700)
        ObdDecoders.decodeFleetUdsModule("e350", "222005", ble.sendCommand("222005", 1600))?.let { udsOut.put("e350_222005", it) }

        ble.sendCommand("ATSH7DF", 700); ble.sendCommand("ATCRA", 700)
    }

    private suspend fun pollHondaUds(ble: VgateBleClient, udsOut: JSONObject) {
        ble.sendCommand("ATSH7E1", 700); ble.sendCommand("ATCRA7E9", 700)
        ObdDecoders.decodeFleetUdsModule("crv", "220100", ble.sendCommand("220100", 1600))?.let { udsOut.put("crv_220100", it) }

        ble.sendCommand("ATSH7E7", 700); ble.sendCommand("ATCRA7EF", 700)
        ObdDecoders.decodeFleetUdsModule("crv", "220100", ble.sendCommand("220100", 1600))?.let { udsOut.put("crv_abs_220100", it) }

        ble.sendCommand("ATSH7DF", 700); ble.sendCommand("ATCRA", 700)
    }


    private fun carKeyFromVin(vin: String): String {
        val v = vin.uppercase()
        return when {
            v.startsWith("KMH") -> "elantra"
            v.startsWith("4S3") || v.startsWith("JF") -> "legacy"
            v.startsWith("WDD") || v.startsWith("WDB") -> "e350"
            v.startsWith("2HK") || v.startsWith("5J6") || v.startsWith("1HG") || v.startsWith("JHM") -> "crv"
            else -> "generic"
        }
    }

    private fun initReplayFile(carKey: String, vehicleName: String, vin: String, sessionId: String): File? {
        return runCatching {
            val dir = File(filesDir, "replays").apply { mkdirs() }
            val tmp = File(dir, "last_${carKey}.jsonl.tmp")
            val meta = JSONObject().apply {
                put("type", "meta")
                put("carKey", carKey)
                put("vehicleName", vehicleName)
                put("vin", vin)
                put("sessionId", sessionId)
                put("recordedAt", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date()))
            }
            tmp.writeText(meta.toString() + "\n")
            tmp
        }.getOrNull()
    }

    private fun appendReplayRows(tmpFile: File?, rows: List<JSONObject>) {
        if (tmpFile == null || rows.isEmpty()) return
        runCatching {
            val sb = StringBuilder()
            for (r in rows) sb.append(r.toString()).append('\n')
            tmpFile.appendText(sb.toString())
        }
    }

    private fun commitReplayFile(tmpFile: File?, carKey: String, totalRows: Int) {
        if (tmpFile == null || !tmpFile.exists() || totalRows < 3) return
        runCatching {
            val dst = File(File(filesDir, "replays"), "last_${carKey}.jsonl")
            tmpFile.copyTo(dst, overwrite = true)
        }
    }

    private suspend fun persistAndSyncBatch(
        sessionId: String,
        vehicleName: String,
        vin: String,
        triggerName: String,
        rows: List<JSONObject>,
        includeMeta: Boolean,
        dtcs: List<String>,
        rawReplies: JSONObject?,
        totalRows: Int,
        totalDtcs: Int
    ) {
        val payload = JSONObject().apply {
            put("sessionId", sessionId)
            put("vehicle", if (vin.isNotEmpty()) "${vin}_${vehicleName}" else vehicleName)
            put("vin", vin)
            put("rows", JSONArray(rows))
            if (includeMeta) {
                put("meta", JSONObject().apply {
                    put("device", "IOS-Vlink (Android APK)")
                    put("trigger", triggerName)
                    put("vin", vin)
                    put("vehicleName", vehicleName)
                })
            }
            if (dtcs.isNotEmpty()) put("dtcs", JSONArray(dtcs))
            if (rawReplies != null && rawReplies.length() > 0) put("rawReplies", rawReplies)
        }
        db.upsertSession(sessionId, vehicleName, vin, totalRows, totalDtcs)
        db.enqueueBatch(sessionId, payload.toString(), rows.size)
        // Upload happens asynchronously on syncJob so BLE polling never stalls on cell latency!
    }

    private fun stopCaptureAndSelf(reason: String) {
        updateStatus(reason)
        syncJob?.cancel()
        captureJob?.cancel()
        ble.disconnect()
        isBleConnected = false
        releaseWakeLock()
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateStatus(text: String) {
        statusText = text
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun postTripSummaryNotification(
        vehicleName: String,
        totalRows: Int,
        dtcCount: Int,
        maxMisfires: Int,
        maxCoolantF: Double?,
        minVolt: Double?,
        maxVolt: Double?,
        avgLtft: Double?,
        maxHvDeltaMv: Long,
        cloudSynced: Boolean
    ) {
        runCatching {
            val verdict = when {
                dtcCount > 0 || (maxCoolantF != null && maxCoolantF > 222.0) -> "Attention"
                maxMisfires >= 25 || (avgLtft != null && kotlin.math.abs(avgLtft) > 8.0) || (minVolt != null && minVolt < 12.1) || maxHvDeltaMv > 40L -> "Watch"
                else -> "Healthy"
            }
            val parts = mutableListOf<String>()
            parts.add("$dtcCount Faults")
            parts.add("$maxMisfires Misfires")
            maxCoolantF?.let { parts.add(String.format(Locale.US, "Coolant %.0f°F", it)) }
            if (minVolt != null && maxVolt != null) parts.add(String.format(Locale.US, "%.1f–%.1fV", minVolt, maxVolt))
            avgLtft?.let { parts.add(String.format(Locale.US, "LTFT %+.1f%%", it)) }
            if (maxHvDeltaMv > 0L) parts.add("HV Δ${maxHvDeltaMv}mV")
            parts.add(if (cloudSynced) "$totalRows rows synced" else "$totalRows rows (local)")

            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(this, 10, openIntent, PendingIntent.FLAG_IMMUTABLE)
            val body = parts.joinToString(" • ")
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setContentTitle("$vehicleName — $verdict")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(SUMMARY_NOTIF_ID, notif)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, ObdCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("OBD2 Pro Link")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(isRunning)
            .setSilent(true)
            .build()
    }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            "OBD2 Background Capture",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Vgate iCar Pro BLE logging active while the screen is off"
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(ch)
    }

    override fun onDestroy() {
        if (activeInstance == this) activeInstance = null
        syncJob?.cancel()
        captureJob?.cancel()
        scope.cancel()
        ble.disconnect()
        isBleConnected = false
        releaseWakeLock()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
