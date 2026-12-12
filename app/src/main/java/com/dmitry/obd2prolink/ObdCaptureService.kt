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
        const val ACTION_SNIFF_START = "com.dmitry.obd2prolink.ACTION_SNIFF_START"
        const val ACTION_SNIFF_STOP = "com.dmitry.obd2prolink.ACTION_SNIFF_STOP"
        const val CHANNEL_ID = "obd2_capture_channel"
        const val NOTIF_ID = 4201
        const val SUMMARY_NOTIF_ID = 4202
        const val FAULT_NOTIF_ID = 4203
        // Watch mode (Claude 2026-12-04): after the timed session, stay connected and check for NEW
        // fault codes every 2 minutes; a new code resumes full logging until the end of the drive.
        const val WATCH_CHECK_INTERVAL_MS = 120_000L
        const val MAX_DRIVE_MS = 4 * 60 * 60_000L          // hard cap for a single drive
        const val IGNITION_OFF_SILENCE_MS = 60_000L        // ECU silent this long while logging = car off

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
        /** True while the Android Auto screen is open: keep streaming live values after recording ends. */
        @Volatile var carScreenVisible = false
        @Volatile var hvBmsJson = ""
        @Volatile var extraSensorsJson = "{}"
        @Volatile var diagSnapshotJson = "{}"
        @Volatile var interactivePauseUntilMs = 0L
        @Volatile var needsScannerPicker = false
        @Volatile var sniffRunning = false
        @Volatile var sniffBusMode = "11bit"
        @Volatile var sniffStatus = "Idle"
        @Volatile var sniffFrameCount = 0
        @Volatile var sniffSessionId = ""
        val sniffRecentLines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sniffPendingRows = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())

        fun addSniffMarker(label: String) {
            val clean = label.trim()
            if (clean.isEmpty()) return
            val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date())
            sniffPendingRows.add(JSONObject().apply {
                put("type", "t10_marker")
                put("ts", ts)
                put("label", clean)
            })
            synchronized(sniffRecentLines) {
                sniffRecentLines.add("[MARKER] $clean")
                while (sniffRecentLines.size > 30) sniffRecentLines.removeAt(0)
            }
        }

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
        if (intent?.action == ACTION_SNIFF_STOP) {
            stopT10SniffAndFlush()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SNIFF_START) {
            val busMode = intent.getStringExtra("bus_mode") ?: "11bit"
            val note = intent.getStringExtra("note") ?: "ICON T10 Sniff"
            startT10SniffSession(busMode, note)
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            if (sniffRunning) stopT10SniffAndFlush()
            else stopCaptureAndSelf("Stopped by user")
            return START_NOT_STICKY
        }
        if (isRunning || sniffRunning) return START_STICKY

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
            setReferenceCounted(false)   // watch/fault mode re-acquires to extend the timeout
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
        var stRef: CaptureState? = null      // kept outside try so a drive that ends in an error still uploads
        var telemetrySent = false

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
            rawReplies.put("ATDPN", detectBus(detectedVin))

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
            rawReplies.put("0140_ATH1", ble.sendCommand("0140", 2500))   // v5.8.7: full PID map for discovery flags
            rawReplies.put("0160_ATH1", ble.sendCommand("0160", 2500))
            ble.sendCommand("ATH0", 1000)

            db.upsertSession(sessionId, vehicleName, detectedVin, 0, dtcList.size)
            val replayCarKey = carKeyFromVin(detectedVin)
            val replayTmpFile = initReplayFile(replayCarKey, vehicleName, detectedVin, sessionId)

            // Initial Hyundai Hybrid HV Battery BMS snapshot (7E4 -> 220101)
            if (detectedVin.startsWith("KMH")) {
                ble.sendCommand("ATSH7E4", 1000)
                ble.sendCommand("ATCRA7EC", 1000)
                val bmsRaw = ble.sendCommand("220101", 2500)
                restoreBroadcastHeader()
                rawReplies.put("7E4_220101", bmsRaw)
                ObdDecoders.decodeHyundaiHvBms(bmsRaw)?.let { hvBmsJson = it.toString() }
            }

            val endAtMs = System.currentTimeMillis() + durationMin * 60_000L
            var lastFlushMs = System.currentTimeMillis()
            var cycle = 0
            // Per-drive state lives in one object so runCaptureLoop stays under the JVM 64 KB method limit (Claude 2026-12-01)
            val st = CaptureState()
            stRef = st
            st.baselineDtcs.addAll(dtcList)   // codes already present at start don't trigger watch mode
            val driveCapMs = System.currentTimeMillis() + MAX_DRIVE_MS

            while (currentCoroutineContext().isActive && ble.isConnected && (System.currentTimeMillis() < driveCapMs || st.activeOverrideCount > 0)) {
                val now = System.currentTimeMillis()
                if (now < interactivePauseUntilMs) {
                    delay(250L)
                    continue
                }
                if (!st.watchMode && !st.faultMode && now >= endAtMs) {
                    // Timed session done: save what we have, then drop to low-duty watch mode.
                    if (pendingRows.isNotEmpty() || !metaSent) {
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
                    st.baselineDtcs.addAll(dtcList)
                    liveSnapshotJson = "{}"   // car screen / dashboard show "--" instead of stale live values
                    st.watchMode = true
                    st.lastWatchCheckMs = now   // first check 2 min after the session ends
                }
                // Live view: recording is done but the car screen is open, so keep polling live values
                // for display without saving more rows. Watch-mode checks (new codes, ignition off) still run.
                val liveViewOnly = st.watchMode && carScreenVisible
                if (st.watchMode) {
                    if (!runWatchTick(st, vehicleName, detectedVin, sleep = !liveViewOnly)) break
                    if (!st.watchMode) continue          // a new fault code switched to full logging
                    if (!liveViewOnly) {
                        if (st.liveViewWasOn) { liveSnapshotJson = "{}"; st.liveViewWasOn = false }
                        continue
                    }
                    st.liveViewWasOn = true
                }
                refreshWakeLockIfNeeded(st, now)
                pollActiveVehicleControls(st, detectedVin, vehicleName, now)
                val remSec = ((endAtMs - now) / 1000L).coerceAtLeast(0L)
                remainingSeconds = remSec
                val remMin = remSec / 60
                val remS = remSec % 60

                val rpm = ObdDecoders.decodeRpm(ble.sendCommand("010C", 1500))
                val spd = ObdDecoders.decodeSpeedMph(ble.sendCommand("010D", 1500))
                val load = ObdDecoders.decodeLoadPct(ble.sendCommand("0104", 1500))
                val thr = ObdDecoders.decodeThrottlePct(ble.sendCommand("0111", 1500))
                val pedalD = ObdDecoders.decodePct(ble.sendCommand("0149", 1200), "49")
                val maf = if ((rpm ?: 0.0) > 400.0) pollFastMaf() else null

                // The engine computer sometimes stops answering mid-drive (seen on Hondas: a 24-min Odyssey drive
                // recorded only adapter voltage). Re-initialise the adapter instead of logging empty rows.
                if (rpm == null && spd == null && load == null) st.ecuSilentCycles++ else st.ecuSilentCycles = 0
                if (st.ecuSilentCycles >= 6 && (st.lastVolt ?: 0.0) >= 12.9 && now - st.lastReinitMs >= 60_000L) {
                    st.lastReinitMs = now
                    st.ecuSilentCycles = 0
                    updateStatus("$vehicleName stopped answering — reconnecting to the engine computer…")
                    val ok = runCatching { ble.initElm327() }.getOrDefault(false)
                    if (ok) runCatching { detectBus(detectedVin); restoreBroadcastHeader() }
                    updateStatus(if (ok) "$vehicleName reconnected — recording" else "$vehicleName still not answering — will retry in a minute")
                }

                // 2-minute automatic Diagnostic Monitor Tier (DTCs + auto-Freeze Frame on fault + I/M Readiness + Mode 06 Misfires)
                if (now - st.lastDiagPollMs >= 120_000L) {
                    st.lastDiagPollMs = now
                    pollDiagnosticTier(st, dtcList, detectedVin)
                }
                // 30-second extended module sweep (Odometer, TPMS 4-wheel, DCT/ATF temps & pressures, HV BMS + SOH, Oil Temp)
                if (now - st.last30sPollMs >= 30_000L) {
                    st.last30sPollMs = now
                    pollExtendedTier(st, detectedVin)
                }
                if (cycle % 5 == 0) pollMediumTier(st)
                if (cycle % 15 == 0) pollSlowTier(st)

                val row = buildTelemetryRow(st, rpm, spd, load, thr, maf, pedalD)
                liveSnapshotJson = row.toString()
                if (liveViewOnly) {
                    cycle++
                    continue
                }
                updateTripStats(st, row)
                st.stats.add(row)
                pendingRows.add(row)
                totalRows++
                currentTotalRows = totalRows
                cycle++

                if (st.faultMode) {
                    // Logging the rest of the drive: stop once the engine computer goes quiet (ignition off).
                    if (rpm == null && spd == null) {
                        if (st.silentSinceMs == 0L) st.silentSinceMs = now
                        else if (now - st.silentSinceMs >= IGNITION_OFF_SILENCE_MS) {
                            updateStatus("$vehicleName ignition off — fault-mode logging ended")
                            break
                        }
                    } else st.silentSinceMs = 0L
                    updateStatus(String.format(Locale.US, "Fault %s — logging %s until end of drive • %d rows", st.faultCode, vehicleName, totalRows))
                } else {
                    updateStatus(String.format(Locale.US, "Recording %s (%02d:%02d left) • %d rows", vehicleName, remMin, remS, totalRows))
                }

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
            if (totalRows >= 5) { telemetrySent = true; submitTelemetry(sessionId, st, detectedVin, vehicleName, totalRows, dtcList, rawReplies) }
            updateStatus("Completed $vehicleName ($totalRows rows) — auto-disconnected")
            if (totalRows >= 5) {
                postTripSummaryNotification(
                    vehicleName = vehicleName,
                    totalRows = totalRows,
                    dtcCount = dtcList.size,
                    maxMisfires = st.maxMisfires,
                    maxCoolantF = st.maxCoolantF,
                    minVolt = st.minVolt,
                    maxVolt = st.maxVolt,
                    avgLtft = if (st.ltftCount > 0) st.ltftSum / st.ltftCount else null,
                    maxHvDeltaMv = st.maxHvDeltaMv,
                    cloudSynced = cloudOn
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            updateStatus("Capture interrupted (${t::class.java.simpleName}: ${t.message?.take(60) ?: "unknown"})")
        } finally {
            getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putLong("last_capture_end_ms", System.currentTimeMillis()).apply()
            // v5.8.7: a drive that ended with an error or a dropped adapter (car switched off mid-request)
            // used to skip the Supabase summary. Send it here instead, even if the job is being cancelled.
            val stEnd = stRef
            if (!telemetrySent && stEnd != null && totalRows >= 5) {
                runCatching {
                    withContext(NonCancellable) {
                        withTimeoutOrNull(30_000L) { submitTelemetry(sessionId, stEnd, detectedVin, vehicleName, totalRows, dtcList, rawReplies) }
                    }
                }
            }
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

    /** Values carried between polling cycles of one capture session. */
    /** Opt-in only: one summary per drive to Supabase (see TelemetryUploader). Claude 2026-12-07. */
    private suspend fun submitTelemetry(sessionId: String, st: CaptureState, vin: String, vehicleName: String, rows: Int, dtcs: List<String>, rawReplies: JSONObject?) {
        runCatching {
            if (!TelemetryUploader.hasConsent(this)) return
            val caps = runCatching { TelemetryUploader.buildCapabilities(this, vin, rawReplies, st.mode06Seen) }.getOrNull()
            val payload = TelemetryUploader.buildPayload(
                this, sessionId, st.startedMs, (System.currentTimeMillis() - st.startedMs) / 1000, vin, vehicleName,
                st.stats, rows, dtcs, st.watchMode, st.faultMode, BuildConfig.VERSION_NAME, caps
            )
            TelemetryUploader.submit(this, payload)
        }
    }

    private class CaptureState {
        val stats = TelemetryUploader.SessionStats()   // per-drive summary for the opt-in Supabase upload
        val mode06Seen = JSONObject()                    // Mode 06 tests that answered (v5.8.7, discovery flags)
        val startedMs = System.currentTimeMillis()
        var ecuSilentCycles = 0          // consecutive cycles with no engine-computer reply
        var lastReinitMs = 0L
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
        // Watch mode / fault mode (Claude 2026-12-04)
        var watchMode = false
        var faultMode = false
        val baselineDtcs = mutableSetOf<String>()
        var lastWatchCheckMs = 0L
        var silentChecks = 0
        var silentSinceMs = 0L
        var faultCode = ""
        var lastWakeRefreshMs = 0L
        var lastOverridePulseMs = 0L
        var activeOverrideCount = 0
        var liveViewWasOn = false
    }

    /** Extends the wake lock while a drive outlasts the original session length. */
    private fun refreshWakeLockIfNeeded(st: CaptureState, now: Long) {
        if ((st.watchMode || st.faultMode) && now - st.lastWakeRefreshMs >= 60_000L) {
            st.lastWakeRefreshMs = now
            runCatching { wakeLock?.acquire(WATCH_CHECK_INTERVAL_MS + 3 * 60_000L) }
        }
    }

    /**
     * One second of watch mode. Every 2 minutes: check the car is still on and look for stored or
     * pending codes that weren't present earlier in this drive. Returns false when the drive is over.
     */
    /** Sends 2.0s keep-alive CAN frames for any user-enabled Vehicle Controls (e.g. GM V8 Hold). */
    private suspend fun pollActiveVehicleControls(st: CaptureState, vin: String, vehicleName: String, now: Long) {
        val overrides = AppConfig.getActiveOverridesForVehicle(this, vin, vehicleName)
        st.activeOverrideCount = overrides.size
        if (overrides.isEmpty()) return
        if (now - st.lastOverridePulseMs < 2000L) return
        st.lastOverridePulseMs = now
        // Parked-only controls (high idle, max fan) are sent only when the car reports 0 mph.
        // If speed can't be read, they are skipped (fail safe). Claude review 2026-12-06.
        val parkedOnly = { fid: String -> fid.contains("idle") || fid.contains("fan") }
        val needsParked = overrides.any { parkedOnly(it.first) }
        val parked = if (needsParked) {
            runCatching { ObdDecoders.decodeSpeedMph(ble.sendCommand("010D", 1200)) }.getOrNull()?.let { it < 0.5 } ?: false
        } else true
        var touchedHeader = false
        for ((fid, hdr, hex) in overrides) {
            if (parkedOnly(fid) && !parked) continue
            runCatching {
                ble.sendCommand("ATSH$hdr", 600)
                ble.sendCommand(hex, 800)
                touchedHeader = true
            }
        }
        if (touchedHeader) {
            runCatching { restoreBroadcastHeader() }
        }
    }

    private suspend fun runWatchTick(st: CaptureState, vehicleName: String, detectedVin: String, sleep: Boolean = true): Boolean {
        val now = System.currentTimeMillis()
        remainingSeconds = 0L
        refreshWakeLockIfNeeded(st, now)
        pollActiveVehicleControls(st, detectedVin, vehicleName, now)
        if (now - st.lastWatchCheckMs >= WATCH_CHECK_INTERVAL_MS) {
            st.lastWatchCheckMs = now
            val alive = ObdDecoders.decodeSpeedMph(ble.sendCommand("010D", 1500)) != null
            if (!alive) {
                st.silentChecks++
                if (st.silentChecks >= 2) {
                    updateStatus("$vehicleName ignition off — watch mode ended")
                    return false
                }
            } else {
                st.silentChecks = 0
                val cur = mutableSetOf<String>()
                cur.addAll(ObdDecoders.decodeDtcs(ble.sendCommand("03", 2000), "43"))
                cur.addAll(ObdDecoders.decodeDtcs(ble.sendCommand("07", 2000), "47"))
                val newCodes = cur - st.baselineDtcs
                if (newCodes.isNotEmpty()) {
                    st.watchMode = false
                    st.faultMode = true
                    st.faultCode = newCodes.sorted().joinToString(", ")
                    st.lastDiagPollMs = 0L          // next cycle runs the full diagnostic tier + freeze frame
                    st.silentSinceMs = 0L
                    postFaultNotification(vehicleName, st.faultCode)
                    return true
                }
            }
            val t = SimpleDateFormat("h:mm a", Locale.US).format(Date())
            updateStatus(if (st.activeOverrideCount > 0) "Active Override + Watching $vehicleName • last check $t" else "Watching $vehicleName for new fault codes • last check $t, none new")
        }
        if (sleep) delay(1000L)
        return true
    }

    private fun postFaultNotification(vehicleName: String, codes: String) {
        runCatching {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_FAULT_CODES, codes)   // opens the fault card in the app
            }
            val pi = PendingIntent.getActivity(this, 11, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            // Plain English (Claude 2026-12-07): "Cylinder 1 misfire" + how urgent, instead of the raw code.
            val list = codes.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val first = list.firstOrNull() ?: codes
            val worst = list.maxOfOrNull { FaultText.severity(it) } ?: 1
            val title = if (list.size > 1) "${FaultText.title(first)} + ${list.size - 1} more" else FaultText.title(first)
            val body = "${FaultText.verdict(worst)}. $vehicleName ($codes). Tap for what it means and likely fixes."
            val notif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(FAULT_NOTIF_ID, notif)
        }
    }

    private suspend fun pollFastMaf(): Double? =
        ObdDecoders.decodeMafGs(ble.sendCommand("0110", 1100))
            ?: ObdDecoders.decodeMaf66Gs(ble.sendCommand("0166", 1100))

    // Which CAN header format this car uses, read from the adapter's negotiated protocol (all makes).
    // ELM327 ATDPN: 6/8 = ISO 15765-4 11-bit, 7/9 = 29-bit (prefixed "A" when auto-detected).
    @Volatile private var bus29 = false

    private suspend fun detectBus(vin: String): String {
        val raw = runCatching { ble.sendCommand("ATDPN", 900) }.getOrDefault("")
        val p = raw.uppercase().replace(">", "").trim().removePrefix("A").trim().takeLast(1)
        bus29 = when (p) {
            "7", "9" -> true
            "6", "8" -> false
            else -> isHondaFamily(vin)      // adapter didn't say: Hondas/Acuras are usually 29-bit
        }
        return raw
    }

    // Back to the broadcast (functional) OBD-II header in the car's own format. Every module poll that
    // changes the header ends here, so a 29-bit car is never left on an 11-bit header (Odyssey 2026-12-09).
    private suspend fun restoreBroadcastHeader() {
        if (bus29) {
            ble.sendCommand("ATCP18", 500); ble.sendCommand("ATSHDB33F1", 700); ble.sendCommand("ATCRA", 700)
        } else {
            ble.sendCommand("ATSH7DF", 700); ble.sendCommand("ATCRA", 700)
        }
    }

    private fun isHondaFamily(vin: String): Boolean {
        val v = vin.uppercase()
        return listOf("1HG", "2HG", "3HG", "2HK", "5J6", "5J8", "5FN", "5FP", "7FA", "19X", "19U", "JHM", "JHL", "JH4", "SHH", "SHS").any { v.startsWith(it) }
    }

    // Any Honda/Acura on a 29-bit bus (was CR-V prefixes only, so a 2011 Odyssey 5FN… never got 29-bit headers).
    private fun isHonda29Bit(vin: String): Boolean = isHondaFamily(vin) && bus29

    private fun hondaEcmByte(vin: String): String {
        val v = vin.uppercase()
        // 2017-2019 CR-V 2.4L (RW5/RW6) & 4th-gen K24 (RM3/RM4) respond on 18DAF10E; 1.5T (RW1/RW2) on 18DAF110
        return if (v.startsWith("2HKRW5") || v.startsWith("5J6RW5") || v.startsWith("7FARW5") || v.startsWith("JHLRW5") ||
            v.startsWith("2HKRW6") || v.startsWith("5J6RW6") || v.startsWith("7FARW6") || v.startsWith("JHLRW6") ||
            v.startsWith("2HKRM") || v.startsWith("5J6RM") || v.startsWith("JHLRM")
        ) "0E" else "10"
    }

    private suspend fun pollDiagnosticTier(st: CaptureState, dtcList: MutableList<String>, vin: String) {
        val sd03 = ble.sendCommand("03", 2000)
        val sd07 = ble.sendCommand("07", 2000)
        val sd0a = ble.sendCommand("0A", 2000)
        val curDtcs = mutableListOf<String>()
        curDtcs.addAll(ObdDecoders.decodeDtcs(sd03, "43"))
        curDtcs.addAll(ObdDecoders.decodeDtcs(sd07, "47"))
        curDtcs.addAll(ObdDecoders.decodeDtcs(sd0a, "4A"))

        if (bus29) {
            // 29-bit CAN (most Hondas/Acuras since ~2008, some others): physical ECM address 18DA<ecm>F1
            val ecm = if (isHondaFamily(vin)) hondaEcmByte(vin) else "10"
            ble.sendCommand("ATCP18", 500); ble.sendCommand("ATSHDA${ecm}F1", 600); ble.sendCommand("ATCRA18DAF1$ecm", 600)
        } else {
            ble.sendCommand("ATSH7E0", 600); ble.sendCommand("ATCRA7E8", 600)
        }
        val imObj = ObdDecoders.decodeImReadiness(ble.sendCommand("0101", 1800))
        restoreBroadcastHeader()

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

        // Mode 06 per-cylinder misfire counters: MID A2 = cylinder 1 ... A9 = cylinder 8 (v5.8.7: was 1-4).
        // Stops after cylinder 4 once a cylinder doesn't answer, so a 4-cylinder car costs no extra time.
        val m06Obj = JSONObject()
        val m06Row = JSONObject()
        for (n in 1..8) {
            val mid = String.format(Locale.US, "%02X", 0xA1 + n)
            val r = ObdDecoders.decodeMode06Misfire(ble.sendCommand("06$mid", 1800), mid)
            if (r == null) { if (n > 4) break else continue }
            val (curM, ewmaM) = r
            m06Obj.put("cyl$n", JSONObject().apply {
                put("current", curM)
                put("ewma10", ewmaM)
            })
            m06Row.put("m06MisfireCyl${n}Cur", curM.toDouble())
            m06Row.put("m06MisfireCyl${n}Avg10", ewmaM.toDouble())
            st.mode06Seen.put("06$mid", true)
        }
        if (m06Row.length() > 0) st.stats.add(m06Row)

        val diagObj = JSONObject().apply {
            put("ts", SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()))
            put("dtcs", JSONArray(curDtcs))
            if (curDtcs.isNotEmpty()) {
                ObdDecoders.decodeMilDistanceMi(ble.sendCommand("0121", 1200))?.let { put("milDistMi", it) }
            }
            if (imObj != null) put("im", imObj)
            if (ffObj != null) put("freezeFrame", ffObj)
            if (m06Obj.length() > 0) put("mode06", m06Obj)
        }
        st.latestDiagObj = diagObj
        diagSnapshotJson = diagObj.toString()
        dtcList.clear()
        dtcList.addAll(curDtcs)
    }

    private suspend fun pollExtendedTier(st: CaptureState, detectedVin: String) {
        st.lastOdoMiles = ObdDecoders.decodeOdometerMiles(ble.sendCommand("01A6", 1200)) ?: st.lastOdoMiles
        val fleetRes = runCatching { pollFleetExtendedUds(ble, detectedVin, st.lastUdsModules) }.getOrElse { JSONObject() }
        fleetRes.optString("hvBmsJson").takeIf { it.isNotEmpty() }?.let { hvBmsJson = it }
        fleetRes.optJSONObject("hvSoh")?.let { st.lastHvSoh = it }
        fleetRes.optJSONObject("tpms")?.let { st.lastTpms = it }
        fleetRes.optJSONObject("dct")?.let { st.lastDct = it }
        fleetRes.optJSONObject("atf")?.let { st.lastAtf = it }
        if (fleetRes.has("oilTempF")) st.lastOilTempF = fleetRes.optDouble("oilTempF")
        if (fleetRes.has("odometerMi") && st.lastOdoMiles == null) st.lastOdoMiles = fleetRes.optDouble("odometerMi")
        if (fleetRes.has("ambientF") && st.lastAmbientF == null) st.lastAmbientF = fleetRes.optDouble("ambientF")
        fleetRes.optJSONObject("ibs12v")?.let { st.last12vIbs = it }
        fleetRes.optJSONObject("hvCooling")?.let { st.lastHvCooling = it }
        fleetRes.optJSONObject("chassis")?.let { st.lastChassis = it }
        fleetRes.optJSONObject("hvac")?.let { st.lastHvac = it }
        val snapExtra = JSONObject().apply {
            st.lastOdoMiles?.let { put("odometerMi", Math.round(it * 10.0) / 10.0) }
            st.lastOilTempF?.let { put("oilTempF", it) }
            st.lastTpms?.let { put("tpms", it) }
            st.lastDct?.let { put("dct", it) }
            st.lastAtf?.let { put("atf", it) }
            st.lastHvSoh?.let { put("hvSohPct", it.optDouble("hvSohPct")) }
            st.last12vIbs?.let { put("ibs12v", it) }
            st.lastHvCooling?.let { put("hvCooling", it) }
            st.lastChassis?.let { put("chassis", it) }
            st.lastHvac?.let { put("hvac", it) }
            if (st.lastUdsModules.length() > 0) put("udsModules", st.lastUdsModules)
        }
        extraSensorsJson = snapExtra.toString()
    }

    private suspend fun pollMediumTier(st: CaptureState) {
        st.lastCoolant = ObdDecoders.decodeCoolantF(ble.sendCommand("0105", 1500))
            ?: ObdDecoders.decodeCoolant67F(ble.sendCommand("0167", 1200))
            ?: st.lastCoolant
        st.lastIntake = ObdDecoders.decodeIntakeF(ble.sendCommand("010F", 1500))
            ?: ObdDecoders.decodeIntake68F(ble.sendCommand("0168", 1200))
            ?: st.lastIntake
        st.lastStft = ObdDecoders.decodeFuelTrimPct(ble.sendCommand("0106", 1500), "06") ?: st.lastStft
        st.lastLtft = ObdDecoders.decodeFuelTrimPct(ble.sendCommand("0107", 1500), "07") ?: st.lastLtft
        st.lastVolt = ObdDecoders.decodeControlVoltage(ble.sendCommand("0142", 1500))
            ?: ObdDecoders.decodeAtrv(ble.sendCommand("ATRV", 1500))
            ?: st.lastVolt
        st.lastMapKpa = ObdDecoders.decodeMapKpa(ble.sendCommand("010B", 1200)) ?: st.lastMapKpa
        st.lastTiming = ObdDecoders.decodeTimingDeg(ble.sendCommand("010E", 1200)) ?: st.lastTiming
        st.lastFuelRailPsi = ObdDecoders.decodeFuelRailPsi(ble.sendCommand("0159", 1200))
            ?: ObdDecoders.decodeFuelRailGaugePsi(ble.sendCommand("0123", 1200))
            ?: st.lastFuelRailPsi
        val o2Res = ObdDecoders.decodeO2LambdaAndMa(ble.sendCommand("0134", 1200))
        if (o2Res != null) {
            st.lastO2Lambda = o2Res.first
            st.lastO2Ma = o2Res.second
        } else {
            ObdDecoders.decodeO2Lambda24(ble.sendCommand("0124", 1200))?.let { st.lastO2Lambda = it }
        }
        st.lastActualTqPct = ObdDecoders.decodeActualTorquePct(ble.sendCommand("0162", 1200)) ?: st.lastActualTqPct
        st.lastFuelRateGs = ObdDecoders.decodeFuelRateGs(ble.sendCommand("019D", 1200)) ?: st.lastFuelRateGs
    }

    private suspend fun pollSlowTier(st: CaptureState) {
        st.lastCat1F = ObdDecoders.decodeCatTempF(ble.sendCommand("013C", 1200), "3C") ?: st.lastCat1F
        st.lastCat2F = ObdDecoders.decodeCatTempF(ble.sendCommand("013E", 1200), "3E") ?: st.lastCat2F
        st.lastEgrPct = ObdDecoders.decodePct(ble.sendCommand("012C", 1200), "2C") ?: st.lastEgrPct
        st.lastEvapPurgePct = ObdDecoders.decodePct(ble.sendCommand("012E", 1200), "2E") ?: st.lastEvapPurgePct
        st.lastEvapVaporKpa = ObdDecoders.decodeEvapVaporKpa(ble.sendCommand("0153", 1200)) ?: st.lastEvapVaporKpa
        st.lastFuelLevelPct = ObdDecoders.decodePct(ble.sendCommand("012F", 1200), "2F") ?: st.lastFuelLevelPct
        st.lastAmbientF = ObdDecoders.decodeAmbientF(ble.sendCommand("0146", 1200)) ?: st.lastAmbientF
        st.lastBaroKpa = ObdDecoders.decodeBaroKpa(ble.sendCommand("0133", 1200)) ?: st.lastBaroKpa
    }

    private fun buildTelemetryRow(
        st: CaptureState, rpm: Double?, spd: Double?, load: Double?, thr: Double?, maf: Double?, pedalD: Double?
    ): JSONObject {
        return JSONObject().apply {
            put("ts", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date()))
            if (rpm != null) put("rpm", Math.round(rpm * 10.0) / 10.0)
            if (spd != null) put("mph", Math.round(spd * 10.0) / 10.0)
            if (load != null) put("load", Math.round(load * 10.0) / 10.0)
            if (thr != null) put("throttle", Math.round(thr * 10.0) / 10.0)
            if (maf != null) put("maf", Math.round(maf * 100.0) / 100.0)
            st.lastCoolant?.let { put("coolantF", Math.round(it * 10.0) / 10.0) }
            st.lastIntake?.let { put("intakeF", Math.round(it * 10.0) / 10.0) }
            st.lastStft?.let { put("stft", Math.round(it * 10.0) / 10.0) }
            st.lastLtft?.let { put("ltft", Math.round(it * 10.0) / 10.0) }
            st.lastVolt?.let { put("volts", Math.round(it * 100.0) / 100.0) }
            if (pedalD != null) put("pedalD", Math.round(pedalD * 10.0) / 10.0)
            st.lastMapKpa?.let { put("mapKpa", Math.round(it * 10.0) / 10.0) }
            st.lastTiming?.let { put("timingDeg", Math.round(it * 10.0) / 10.0) }
            st.lastFuelRailPsi?.let { put("fuelRailPsi", Math.round(it * 10.0) / 10.0) }
            st.lastO2Lambda?.let { put("o2Lambda", Math.round(it * 1000.0) / 1000.0) }
            st.lastO2Ma?.let { put("o2CurrentMa", Math.round(it * 100.0) / 100.0) }
            st.lastCat1F?.let { put("catTemp1F", Math.round(it * 10.0) / 10.0) }
            st.lastCat2F?.let { put("catTemp2F", Math.round(it * 10.0) / 10.0) }
            st.lastEgrPct?.let { put("egrPct", Math.round(it * 10.0) / 10.0) }
            st.lastEvapPurgePct?.let { put("evapPurgePct", Math.round(it * 10.0) / 10.0) }
            st.lastEvapVaporKpa?.let { put("evapVaporKpa", Math.round(it * 100.0) / 100.0) }
            st.lastFuelLevelPct?.let { put("fuelLevelPct", Math.round(it * 10.0) / 10.0) }
            st.lastAmbientF?.let { put("ambientF", Math.round(it * 10.0) / 10.0) }
            st.lastBaroKpa?.let { put("baroKpa", Math.round(it * 10.0) / 10.0) }
            st.lastActualTqPct?.let { put("actualTqPct", Math.round(it * 10.0) / 10.0) }
            st.lastFuelRateGs?.let { put("fuelRateGs", Math.round(it * 100.0) / 100.0) }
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
            st.lastOdoMiles?.let { put("odometerMi", Math.round(it * 10.0) / 10.0) }
            st.lastOilTempF?.let { put("oilTempF", it) }
            st.lastHvSoh?.let { put("hvSohPct", it.optDouble("hvSohPct")) }
            st.lastTpms?.let { tp ->
                tp.keys().forEach { k -> put(k, tp.get(k)) }
            }
            st.lastDct?.let { dc ->
                dc.keys().forEach { k -> put(k, dc.get(k)) }
            }
            st.lastAtf?.let { af ->
                af.keys().forEach { k ->
                    if (k != "cmd" && k != "rawHex" && k != "summary") put(k, af.get(k))
                }
            }
            st.last12vIbs?.let { ibs -> ibs.keys().forEach { k -> put(k, ibs.get(k)) } }
            st.lastHvCooling?.let { hc -> hc.keys().forEach { k -> put(k, hc.get(k)) } }
            st.lastChassis?.let { ch -> ch.keys().forEach { k -> put(k, ch.get(k)) } }
            st.lastHvac?.let { hv -> hv.keys().forEach { k -> put(k, hv.get(k)) } }
            if (st.lastUdsModules.length() > 0) {
                val udsSummary = JSONObject()
                st.lastUdsModules.keys().forEach { k ->
                    st.lastUdsModules.optJSONObject(k)?.let { m ->
                        udsSummary.put(k, m.optString("summary", m.optString("rawHex")))
                    }
                }
                put("uds", udsSummary)
            }
            st.latestDiagObj?.optJSONObject("im")?.let { im ->
                put("imReady", im.optInt("readyCount"))
                put("imTotal", im.optInt("supportedCount"))
                put("milOn", im.optBoolean("milOn"))
            }
            st.latestDiagObj?.optJSONObject("mode06")?.let { m6 ->
                var totCur = 0
                m6.keys().forEach { ck -> totCur += m6.optJSONObject(ck)?.optInt("current", 0) ?: 0 }
                put("misfireCurTotal", totCur)
            }
        }
    }

    private fun updateTripStats(st: CaptureState, row: JSONObject) {
        st.lastCoolant?.let { c -> if (st.maxCoolantF == null || c > st.maxCoolantF!!) st.maxCoolantF = c }
        st.lastVolt?.let { v ->
            if (st.minVolt == null || v < st.minVolt!!) st.minVolt = v
            if (st.maxVolt == null || v > st.maxVolt!!) st.maxVolt = v
        }
        st.lastLtft?.let { l -> st.ltftSum += l; st.ltftCount++ }
        if (row.has("hvCellDeltaMv")) {
            val d = row.optLong("hvCellDeltaMv", 0L)
            if (d > st.maxHvDeltaMv) st.maxHvDeltaMv = d
        }
        if (row.has("misfireCurTotal")) {
            val mf = row.optInt("misfireCurTotal", 0)
            if (mf > st.maxMisfires) st.maxMisfires = mf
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
            isHonda29Bit(vin) -> pollHondaUds(ble, vin, udsOut, res)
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

        restoreBroadcastHeader()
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

        restoreBroadcastHeader()
    }

    private suspend fun pollMercedesUds(ble: VgateBleClient, udsOut: JSONObject, res: JSONObject) {
        ble.sendCommand("ATSH7E0", 700); ble.sendCommand("ATCRA7E8", 700)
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

        restoreBroadcastHeader()
    }

    private suspend fun pollHondaUds(ble: VgateBleClient, vin: String, udsOut: JSONObject, res: JSONObject) {
        val prefix = carKeyFromVin(vin)
        ble.sendCommand("ATCP18", 500)

        // ECM (18DA0EF1 on 2.4L / 18DA10F1 on 1.5T): Generator, A/C Clutch, VTEC, Odometer, Knock/VTC, Misfires
        val ecm = hondaEcmByte(vin)
        ble.sendCommand("ATSHDA${ecm}F1", 700); ble.sendCommand("ATCRA18DAF1$ecm", 700)
        ObdDecoders.decodeHondaCrvUds("222610", ble.sendCommand("222610", 1600))?.let { udsOut.put("${prefix}_222610", it) }
        ObdDecoders.decodeHondaCrvUds("222612", ble.sendCommand("222612", 1600))?.let { udsOut.put("${prefix}_222612", it) }
        ObdDecoders.decodeHondaCrvUds("222660", ble.sendCommand("222660", 1600))?.let {
            udsOut.put("${prefix}_222660", it)
            if (it.has("odometerMi")) res.put("odometerMi", it.optDouble("odometerMi"))
        }
        ObdDecoders.decodeHondaCrvUds("222662", ble.sendCommand("222662", 1600))?.let { udsOut.put("${prefix}_222662", it) }
        ObdDecoders.decodeHondaCrvUds("222663", ble.sendCommand("222663", 1600))?.let { udsOut.put("${prefix}_222663", it) }

        // TCM / CVT (18DA1EF1 / 18DAF11E): CVT Fluid Temp & Gear
        ble.sendCommand("ATSHDA1EF1", 700); ble.sendCommand("ATCRA18DAF11E", 700)
        val cvtTemp = ObdDecoders.decodeHondaCrvUds("223083", ble.sendCommand("223083", 1600))
        val cvtGear = ObdDecoders.decodeHondaCrvUds("223086", ble.sendCommand("223086", 1600))
        if (cvtTemp != null || cvtGear != null) {
            val atfObj = JSONObject()
            cvtTemp?.let {
                udsOut.put("${prefix}_223083", it)
                if (it.has("atfTempF")) atfObj.put("atfTempF", it.optDouble("atfTempF"))
            }
            cvtGear?.let {
                udsOut.put("${prefix}_223086", it)
                if (it.has("engagedGear")) atfObj.put("engagedGear", it.optString("engagedGear"))
                if (it.has("shifterPos")) atfObj.put("shifterPos", it.optString("shifterPos"))
            }
            if (atfObj.length() > 0) res.put("atf", atfObj)
        }

        // VSA / ABS (18DA28F1 / 18DAF128): Brake Hydraulic Pressure
        ble.sendCommand("ATSHDA28F1", 700); ble.sendCommand("ATCRA18DAF128", 700)
        ObdDecoders.decodeHondaCrvUds("224005", ble.sendCommand("224005", 1600))?.let { udsOut.put("${prefix}_224005", it) }

        // Gauge Cluster (18DA60F1 / 18DAF160): Cluster Odometer (mi), Outside Air Temp, Fuel Level (L)
        ble.sendCommand("ATSHDA60F1", 700); ble.sendCommand("ATCRA18DAF160", 700)
        ObdDecoders.decodeHondaCrvUds("227022", ble.sendCommand("227022", 1600))?.let {
            udsOut.put("${prefix}_227022", it)
            if (it.has("odometerMi")) res.put("odometerMi", it.optDouble("odometerMi"))
        }
        ObdDecoders.decodeHondaCrvUds("227028", ble.sendCommand("227028", 1600))?.let {
            udsOut.put("${prefix}_227028", it)
            if (it.has("ambientF")) res.put("ambientF", it.optDouble("ambientF"))
        }
        ObdDecoders.decodeHondaCrvUds("227029", ble.sendCommand("227029", 1600))?.let { udsOut.put("${prefix}_227029", it) }

        // Restore 29-bit functional OBD-II broadcast header
        ble.sendCommand("ATCP18", 500); ble.sendCommand("ATSHDB33F1", 700); ble.sendCommand("ATCRA", 700)
    }


    private fun carKeyFromVin(vin: String): String {
        val v = vin.uppercase()
        return when {
            v.startsWith("KMH") -> "elantra"
            v.startsWith("4S3") || v.startsWith("JF") -> "legacy"
            v.startsWith("WDD") || v.startsWith("WDB") -> "e350"
            v.startsWith("2HKRW") || v.startsWith("5J6RW") || v.startsWith("7FARW") || v.startsWith("JHLRW") -> "crv2017"
            v.startsWith("2HK") || v.startsWith("5J6") || v.startsWith("7FA") || v.startsWith("1HG") || v.startsWith("JHM") || v.startsWith("JHL") -> "crv"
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

    private var sniffJob: Job? = null

    private fun startT10SniffSession(busMode: String, note: String) {
        if (isRunning) {
            captureJob?.cancel()
            isRunning = false
        }
        sniffJob?.cancel()
        sniffRunning = true
        sniffBusMode = busMode
        sniffFrameCount = 0
        sniffRecentLines.clear()
        sniffPendingRows.clear()
        val sessionId = "T10SNIFF_" + SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date())
        sniffSessionId = sessionId
        sniffStatus = "Connecting to Vgate (passive $busMode)..."
        startForegroundCompat("ICON T10 Passive Sniffer ($busMode)")

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OBD2ProLink::SniffLock").apply {
            acquire(30 * 60_000L)
        }

        sniffJob = scope.launch {
            runT10SniffLoop(sessionId, busMode, note)
        }
    }

    private suspend fun runT10SniffLoop(sessionId: String, busMode: String, note: String) {
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        try {
            if (!ble.isConnected) {
                if (!ble.scanAndConnect(7000L)) {
                    sniffStatus = "Vgate not found — plug into Y-splitter and retry"
                    sniffRunning = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return
                }
            }
            isBleConnected = true
            sniffStatus = "Configuring passive CAN filter ($busMode)..."
            ble.onPassiveLine = null
            ble.sendCommand("ATZ", 1600)
            delay(900)
            ble.sendCommand("ATE0", 1000)
            ble.sendCommand("ATL0", 1000)
            ble.sendCommand("ATS1", 1000)
            ble.sendCommand("ATH1", 1000)
            ble.sendCommand("ATCAF0", 1000)
            ble.sendCommand("ATAL", 1000)

            if (busMode == "29bit") {
                ble.sendCommand("ATSP7", 1200)
                ble.sendCommand("ATCF18DA0000", 1000)
                ble.sendCommand("ATCMFFFF0000", 1000)
            } else {
                ble.sendCommand("ATSP6", 1200)
                ble.sendCommand("ATCF700", 1000)
                ble.sendCommand("ATCM700", 1000)
            }

            sniffPendingRows.add(JSONObject().apply {
                put("type", "t10_sniff_meta")
                put("ts", isoFmt.format(Date()))
                put("busMode", busMode)
                put("note", note)
                put("filter", if (busMode == "29bit") "18DA0000/FFFF0000" else "700/700")
            })

            var needsRestart = false
            ble.onPassiveLine = { rawLine ->
                val up = rawLine.uppercase()
                if (up.contains("BUFFER FULL") || up.contains("STOPPED")) {
                    needsRestart = true
                } else if (!up.startsWith("AT") && !up.startsWith("OK") && !up.startsWith("SEARCHING") && up.length >= 5) {
                    sniffFrameCount += 1
                    sniffPendingRows.add(JSONObject().apply {
                        put("type", "t10_frame")
                        put("ts", isoFmt.format(Date()))
                        put("raw", rawLine)
                    })
                    synchronized(sniffRecentLines) {
                        sniffRecentLines.add(rawLine)
                        while (sniffRecentLines.size > 30) sniffRecentLines.removeAt(0)
                    }
                }
            }

            sniffStatus = "Listening passively ($busMode) — operate ICON T10 now"
            ble.writeRawNoWait("ATMA")

            var lastFlushMs = System.currentTimeMillis()
            while (currentCoroutineContext().isActive && sniffRunning) {
                delay(400)
                if (needsRestart && sniffRunning) {
                    needsRestart = false
                    delay(150)
                    ble.writeRawNoWait("ATMA")
                }
                val now = System.currentTimeMillis()
                if (now - lastFlushMs >= 8000L && sniffPendingRows.size >= 10) {
                    flushSniffBatch(sessionId, note)
                    lastFlushMs = now
                }
            }
        } catch (t: Throwable) {
            sniffStatus = "Sniffer error: ${t.message ?: t::class.java.simpleName}"
        }
    }

    private suspend fun flushSniffBatch(sessionId: String, note: String) {
        val batch = mutableListOf<JSONObject>()
        synchronized(sniffPendingRows) {
            if (sniffPendingRows.isEmpty()) return
            batch.addAll(sniffPendingRows)
            sniffPendingRows.clear()
        }
        val arr = JSONArray()
        for (r in batch) arr.put(r)
        val payload = JSONObject().apply {
            put("sessionId", sessionId)
            put("vehicle", "ICON_T10_Sniff_${sniffBusMode}")
            put("vin", "T10SNIFF")
            put("note", note)
            put("rows", arr)
        }.toString()
        db.enqueueBatch(sessionId, payload, batch.size)
        if (AppConfig.isCloudSyncEnabled(this)) {
            DriveSyncManager.flushQueue(this, db)
        }
    }

    private fun stopT10SniffAndFlush() {
        sniffRunning = false
        sniffStatus = "Stopping & uploading captured frames..."
        scope.launch {
            runCatching {
                ble.onPassiveLine = null
                ble.writeRawNoWait("")
                delay(250)
                ble.sendCommand("ATCAF1", 800)
                ble.sendCommand("ATCM000", 800)
                ble.sendCommand("ATH0", 800)
                ble.sendCommand("ATSP0", 800)
            }
            sniffJob?.cancel()
            flushSniffBatch(sniffSessionId, "Final flush")
            sniffStatus = "Saved $sniffFrameCount frames to Google Drive"
            ble.disconnect()
            isBleConnected = false
            wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
            wakeLock = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

}
