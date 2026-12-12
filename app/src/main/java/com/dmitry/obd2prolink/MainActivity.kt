package com.dmitry.obd2prolink

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.ContentValues
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Base64
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var db: ObdLocalDb
    private lateinit var webView: WebView
    private var billing: BillingManager? = null

    @Volatile private var lastDriveHealthOk = false
    @Volatile private var lastDriveHealthDetail = "Checking..."

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.count { it }
        Toast.makeText(this, "Granted $granted/${results.size} permissions", Toast.LENGTH_SHORT).show()
        if (hasBluetoothPermissions()) runCatching { BluetoothTriggerReceiver.syncBleWakeup(this) }
        if (pendingStartAfterPerms) {
            pendingStartAfterPerms = false
            if (hasBluetoothPermissions()) startCaptureService()
            else Toast.makeText(this, "Nearby devices permission is needed to connect to IOS-Vlink", Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val EXTRA_FAULT_CODES = "fault_codes"
    }

    /** Codes from a tapped fault notification, handed to the page's fault card. Claude 2026-12-07. */
    @Volatile private var pendingFaultCodes: String? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val codes = intent.getStringExtra(EXTRA_FAULT_CODES) ?: return
        val safe = org.json.JSONObject.quote(codes)
        webView.evaluateJavascript("window.uxShowFaultCodes && window.uxShowFaultCodes($safe);", null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingFaultCodes = intent?.getStringExtra(EXTRA_FAULT_CODES)
        setContentView(R.layout.activity_main)
        db = ObdLocalDb(this)

        // Fix Android 15 / Galaxy S25 edge-to-edge status & navigation bar padding
        val root = findViewById<FrameLayout>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        webView = findViewById(R.id.webView)
        webView.setBackgroundColor(Color.parseColor("#0A0F1D"))
        // UI source (2026-11-29): the old obd2-pro-link GitHub Pages site was deleted, so the app no
        // longer depends on any website. It shows the newest UI it has (downloaded copy or the one
        // bundled in the APK) and quietly checks this repo for a newer index.html in the background.
        // Serve the UI from a private https address inside the app (never goes to the network), so the
        // page gets a normal secure origin: localStorage works and startup code runs as it did on Pages.
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url ?: return null
                if (u.host == UI_HOST && u.path == UI_PATH) {
                    val bytes = currentUiHtml().toByteArray(Charsets.UTF_8)
                    return WebResourceResponse("text/html", "UTF-8", java.io.ByteArrayInputStream(bytes))
                }
                return null
            }

            // Links that leave the app (repair videos, parts searches, mailto) open in the phone's
            // browser or mail app instead of replacing the app's own screen. Claude 2026-12-07.
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                if (u.host == UI_HOST) return false
                if (u.scheme !in setOf("http", "https", "mailto", "tel")) return true
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                return true
            }
        }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        webView.addJavascriptInterface(AndroidObdBridge(), "AndroidObd")
        loadUi()
        refreshUiInBackground()
        if (!hasBluetoothPermissions()) requestRequiredPermissions() else runCatching { BluetoothTriggerReceiver.syncBleWakeup(this) }

        cleanupDownloadedUpdateApk()
        checkDriveHealthAndFlush()
    }

    private fun cleanupDownloadedUpdateApk() {
        uiScope.launch(Dispatchers.IO) {
            runCatching {
                val prefs = getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE)
                val uriStr = prefs.getString("pending_apk_uri", null)
                val savedAt = prefs.getLong("pending_apk_ts", 0L)
                val savedVer = prefs.getLong("pending_apk_ver", -1L)
                // Delete the cached installer if app was updated OR file is older than 5 minutes (install completed/cancelled)
                if (!uriStr.isNullOrBlank() && (appVersionCode() > savedVer || System.currentTimeMillis() - savedAt > 5 * 60_000L)) {
                    contentResolver.delete(Uri.parse(uriStr), null, null)
                    prefs.edit().remove("pending_apk_uri").remove("pending_apk_ts").remove("pending_apk_ver").apply()
                }
            }
        }
    }

    @Volatile private var pendingStartAfterPerms = false

    private fun hasBluetoothPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
                ContextCompat.checkSelfPermission(this, it) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startCaptureService(targetAddress: String? = null) {
        val intent = Intent(this, ObdCaptureService::class.java).apply {
            action = ObdCaptureService.ACTION_START
            putExtra("trigger_device", "Manual")
            if (!targetAddress.isNullOrBlank()) putExtra("target_address", targetAddress)
        }
        runCatching { ContextCompat.startForegroundService(this, intent) }
            .onFailure { Toast.makeText(this, "Couldn't start capture: ${it.message}", Toast.LENGTH_LONG).show() }
    }

    private fun requestRequiredPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) runCatching { permLauncher.launch(perms.toTypedArray()) }
    }

    private fun openBatteryUnrestrictedSettings() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            runCatching { startActivity(intent) }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } else {
            Toast.makeText(this, "Battery is already Unrestricted!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkDriveHealthAndFlush() {
        // Supabase queue (opt-in sharing): send anything left over from earlier drives whenever the app opens.
        uiScope.launch { runCatching { TelemetryUploader.flush(this@MainActivity) } }
        if (!AppConfig.isCloudSyncEnabled(this)) {
            lastDriveHealthOk = true
            lastDriveHealthDetail = "Local Only (Cloud Sync Off)"
            return
        }
        uiScope.launch {
            val health = DriveSyncManager.checkHealth(this@MainActivity)
            lastDriveHealthOk = health.ok
            lastDriveHealthDetail = health.detail
            if (health.ok) {
                val (flushed, _) = DriveSyncManager.flushQueue(this@MainActivity, db)
                if (flushed > 0 && db.countPendingBatches().first == 0) {
                    db.wipeSyncedLocalLogs()
                }
            }
        }
    }

    // ---- Self-updating web UI (no GitHub Pages needed) ----
    private val remoteUiUrl =
        "https://raw.githubusercontent.com/dsolovyo-debug/obd2-pro-link-android/main/app/src/main/assets/index.html"
    private val UI_HOST = "appassets.androidplatform.net"   // reserved by Android for in-app content
    private val UI_PATH = "/ui/index.html"

    private fun cachedUiFile(): java.io.File = java.io.File(filesDir, "ui/index.html")

    /** Play (release) builds only ever run the screen code that shipped inside the reviewed app bundle.
     *  Pulling index.html from GitHub at run time is kept for debug/sideload builds only. Claude 2026-12-07. */
    private val remoteUiAllowed: Boolean get() = BuildConfig.DEBUG

    private fun appVersionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) { 0L }

    private fun looksLikeUi(html: String): Boolean =
        html.length > 20000 && html.contains("</html>", ignoreCase = true)

    /** Newest usable UI: the downloaded copy if it was saved by this APK version, else the bundled asset. */
    private fun currentUiHtml(): String {
        val f = cachedUiFile()
        val stamp = java.io.File(filesDir, "ui/version.txt")
        if (!remoteUiAllowed) {
            runCatching { f.delete(); stamp.delete() }   // drop any copy an older build downloaded
            return assets.open("index.html").bufferedReader().use { it.readText() }
        }
        try {
            if (f.exists() && stamp.exists() && stamp.readText().trim() == appVersionCode().toString()) {
                val html = f.readText()
                if (looksLikeUi(html)) return html
            }
        } catch (_: Exception) { }
        return assets.open("index.html").bufferedReader().use { it.readText() }
    }

    private fun loadUi() {
        webView.loadUrl("https://$UI_HOST$UI_PATH")
    }

    private val latestApkUrl =
        "https://github.com/dsolovyo-debug/obd2-pro-link-android/releases/download/latest/app-debug.apk"

    private fun refreshUiInBackground(forceReloadOnUpdate: Boolean = false) {
        if (!remoteUiAllowed) return
        uiScope.launch {
            val fresh = withContext(Dispatchers.IO) {
                try {
                    val conn = java.net.URL(remoteUiUrl + "?t=" + (System.currentTimeMillis() / 60000L))
                        .openConnection() as java.net.HttpURLConnection
                    conn.connectTimeout = 8000
                    conn.readTimeout = 15000
                    conn.useCaches = false
                    try {
                        if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
                    } finally { conn.disconnect() }
                } catch (e: Exception) { null }
            } ?: return@launch
            if (!looksLikeUi(fresh) || fresh == currentUiHtml()) return@launch
            withContext(Dispatchers.IO) {
                try {
                    val f = cachedUiFile()
                    f.parentFile?.mkdirs()
                    val tmp = java.io.File(f.parentFile, "index.html.tmp")
                    tmp.writeText(fresh)
                    tmp.renameTo(f)
                    java.io.File(filesDir, "ui/version.txt").writeText(appVersionCode().toString())
                } catch (_: Exception) { }
            }
            if (forceReloadOnUpdate) {
                Toast.makeText(this@MainActivity, "Dashboard UI synced — reloading...", Toast.LENGTH_SHORT).show()
                loadUi()
            } else {
                Toast.makeText(this@MainActivity, "Dashboard updated - reopen the app to use it", Toast.LENGTH_SHORT).show()
            }
        }
    }

    inner class AndroidObdBridge {
        @JavascriptInterface
        fun isNative(): Boolean = true

        /** Fault codes from the notification that opened the app (cleared once read). */
        @JavascriptInterface
        fun takePendingFaultCodes(): String { val c = pendingFaultCodes ?: ""; pendingFaultCodes = null; return c }

        // ---- Google Play Billing (results arrive via window.__onBilling(event, json)) ----
        private fun billingManager(): BillingManager {
            billing?.let { return it }
            return BillingManager(this@MainActivity) { event, json ->
                runOnUiThread {
                    val safeEvent = org.json.JSONObject.quote(event)
                    val safeJson = org.json.JSONObject.quote(json)
                    webView.evaluateJavascript(
                        "window.__onBilling && window.__onBilling($safeEvent, JSON.parse($safeJson));", null)
                }
            }.also { billing = it }
        }

        @JavascriptInterface
        fun billingQueryProducts() { billingManager().queryProducts() }

        @JavascriptInterface
        fun billingBuy(productId: String, basePlanId: String, installId: String) {
            billingManager().buy(productId, basePlanId.ifBlank { null }, installId)
        }

        @JavascriptInterface
        fun billingRestore() { billingManager().restore() }

        /** Version + CI build date/time for the About popup. */
        @JavascriptInterface
        fun getAppVersion(): String = org.json.JSONObject()
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("buildDate", BuildConfig.BUILD_DATE)
            .put("buildTime", BuildConfig.BUILD_TIME)
            .toString()

        @JavascriptInterface
        fun startCapture() {
            runOnUiThread {
                if (!hasBluetoothPermissions()) {
                    // After a reinstall Android resets permissions; starting the service without them fails silently.
                    pendingStartAfterPerms = true
                    requestRequiredPermissions()
                    Toast.makeText(this@MainActivity, "Allow Nearby devices, then capture starts", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                startCaptureService()
            }
        }

        @JavascriptInterface
        fun stopCapture() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, ObdCaptureService::class.java).apply {
                    action = ObdCaptureService.ACTION_STOP
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun requestPermissions() {
            runOnUiThread { requestRequiredPermissions() }
        }

        @JavascriptInterface
        fun openBatteryUnrestricted() {
            runOnUiThread { openBatteryUnrestrictedSettings() }
        }

        @JavascriptInterface
        fun flushNow() {
            checkDriveHealthAndFlush()
        }

        @JavascriptInterface
        fun startCaptureWithAddress(address: String) {
            runOnUiThread {
                ObdCaptureService.needsScannerPicker = false
                if (!hasBluetoothPermissions()) {
                    pendingStartAfterPerms = true
                    requestRequiredPermissions()
                    return@runOnUiThread
                }
                startCaptureService(address)
            }
        }

        @JavascriptInterface
        fun clearScannerPickerFlag() {
            ObdCaptureService.needsScannerPicker = false
        }

        @JavascriptInterface
        fun openBluetoothSettings() {
            runOnUiThread {
                runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                    .onFailure { Toast.makeText(this@MainActivity, "Could not open Bluetooth settings", Toast.LENGTH_SHORT).show() }
            }
        }

        @JavascriptInterface
        fun scanBleDevices(callbackId: String) {
            if (!hasBluetoothPermissions()) {
                runOnUiThread { requestRequiredPermissions() }
                return
            }
            uiScope.launch(Dispatchers.IO) {
                val arr = runCatching { VgateBleClient(this@MainActivity).scanNearbyBleDevices(4500L) }
                    .getOrElse { JSONArray() }
                val safeJson = JSONObject.quote(arr.toString())
                val safeId = JSONObject.quote(callbackId)
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript("window.__onAndroidBleScan($safeId, $safeJson);", null)
                }
            }
        }

        @JavascriptInterface
        fun openApkUpdate() {
            // Google Play build (release, not debuggable): Play policy forbids self-updating via APK
            // downloads, so send the user to the Play listing instead. Sideloaded debug APK keeps the updater.
            val isDebuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            if (!isDebuggable) {
                runOnUiThread {
                    refreshUiInBackground(forceReloadOnUpdate = true)
                    val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName"))
                    runCatching { startActivity(market) }.onFailure {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW,
                                Uri.parse("https://play.google.com/store/apps/details?id=$packageName")))
                        }
                    }
                }
                return
            }
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Downloading latest APK (old installer auto-cleaned)...", Toast.LENGTH_LONG).show()
                refreshUiInBackground(forceReloadOnUpdate = true)
            }
            uiScope.launch(Dispatchers.IO) {
                try {
                    val prefs = getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE)
                    // Delete any prior OBD2ProLink-update.apk we downloaded so Downloads never piles up
                    prefs.getString("pending_apk_uri", null)?.let { oldUri ->
                        runCatching { contentResolver.delete(Uri.parse(oldUri), null, null) }
                    }

                    val conn = java.net.URL(latestApkUrl).openConnection() as java.net.HttpURLConnection
                    conn.instanceFollowRedirects = true
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000
                    val bytes = try {
                        if (conn.responseCode in 200..299) conn.inputStream.readBytes()
                        else throw Exception("HTTP ${conn.responseCode}")
                    } finally { conn.disconnect() }

                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "OBD2ProLink-update.apk")
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: throw Exception("Could not create download file")
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }

                    prefs.edit()
                        .putString("pending_apk_uri", uri.toString())
                        .putLong("pending_apk_ts", System.currentTimeMillis())
                        .putLong("pending_apk_ver", appVersionCode())
                        .apply()

                    withContext(Dispatchers.Main) {
                        val canDirectInstall = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()
                        if (canDirectInstall) {
                            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/vnd.android.package-archive")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching { startActivity(installIntent) }.onFailure {
                                startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                            }
                        } else {
                            Toast.makeText(
                                this@MainActivity,
                                "Saved OBD2ProLink-update.apk — tap it to Update (auto-deleted next launch)",
                                Toast.LENGTH_LONG
                            ).show()
                            runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Direct download failed, opening browser...", Toast.LENGTH_SHORT).show()
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(latestApkUrl))) }
                    }
                }
            }
        }

        @JavascriptInterface
        fun getLastReplayJson(carKey: String): String {
            val safeKey = carKey.lowercase().replace(Regex("[^a-z0-9_]"), "")
            val f = java.io.File(java.io.File(filesDir, "replays"), "last_${safeKey}.jsonl")
            if (!f.exists()) return "{}"
            return runCatching {
                val lines = f.readLines().filter { it.isNotBlank() }
                if (lines.size < 2) return "{}"
                val meta = JSONObject(lines.first())
                val dataLines = lines.drop(1)
                // Keep up to 450 evenly-spaced frames across the full recording so even 1MB+ drives play smoothly
                val maxFrames = 450
                val step = if (dataLines.size > maxFrames) dataLines.size.toDouble() / maxFrames else 1.0
                val frames = JSONArray()
                var idx = 0.0
                while (idx < dataLines.size) {
                    runCatching { frames.put(JSONObject(dataLines[idx.toInt()])) }
                    idx += step
                }
                JSONObject().apply {
                    put("meta", meta)
                    put("totalRecordedRows", dataLines.size)
                    put("frames", frames)
                }.toString()
            }.getOrElse { "{}" }
        }

        @JavascriptInterface
        fun getCarAutoParams(): String = AppConfig.getCarAutoParams(this@MainActivity).joinToString(",")

        @JavascriptInterface
        fun setCarAutoParams(csv: String) {
            AppConfig.setCarAutoParams(this@MainActivity, csv)
        }

        @JavascriptInterface
        fun getCarAutoParamsForCar(carKey: String): String =
            AppConfig.getCarAutoParams(this@MainActivity, carKey).joinToString(",")

        @JavascriptInterface
        fun setCarAutoParamsForCar(carKey: String, csv: String) {
            AppConfig.setCarAutoParams(this@MainActivity, csv, carKey)
        }

        /** Opt-in anonymous data sharing to Supabase (TelemetryUploader). */
        @JavascriptInterface
        fun setTelemetryConsent(yes: Boolean) { TelemetryUploader.setConsent(this@MainActivity, yes) }

        @JavascriptInterface
        fun hasTelemetryConsent(): Boolean = TelemetryUploader.hasConsent(this@MainActivity)

        /** Module scan results from the app screen, kept per car for the next drive's capability report (v5.8.7). */
        @JavascriptInterface
        fun setModuleScan(vin: String, json: String) {
            val v = vin.trim().uppercase()
            if (v.length < 11 || json.length > 60_000) return
            runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
            getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE).edit().putString("module_scan_$v", json).apply()
        }

        /**
         * A drive recorded with the app open on screen (not the background service): the page sends its
         * per-signal summary and the same opt-in uploader sends it (v5.8.7; these drives never uploaded before).
         */
        @JavascriptInterface
        fun submitScreenDrive(json: String) {
            if (!TelemetryUploader.hasConsent(this@MainActivity) || json.length > 200_000) return
            val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
            val rows = o.optInt("sampleCount", 0)
            if (rows < 5) return
            val vin = o.optString("vin", "")
            val dtcs = mutableListOf<String>()
            o.optJSONArray("dtcs")?.let { a -> for (i in 0 until a.length()) dtcs.add(a.optString(i)) }
            val stats = o.optJSONObject("stats") ?: org.json.JSONObject()
            val raw = o.optJSONObject("rawReplies")
            uiScope.launch {
                runCatching {
                    val caps = TelemetryUploader.buildCapabilities(this@MainActivity, vin, raw, o.optJSONObject("mode06"))
                    val payload = TelemetryUploader.buildPayloadFromStats(
                        this@MainActivity, "screen_" + o.optString("sessionId", System.currentTimeMillis().toString()).take(60),
                        o.optLong("startedMs", System.currentTimeMillis()), o.optLong("durationS", 0L), vin,
                        o.optString("vehicleName", ""), stats, o.optDouble("odometerMi", Double.NaN).takeIf { !it.isNaN() },
                        rows, dtcs, false, false, BuildConfig.VERSION_NAME, caps
                    )
                    TelemetryUploader.submit(this@MainActivity, payload)
                }
            }
        }

        @JavascriptInterface
        fun getTelemetryStatus(): String = runCatching { TelemetryUploader.status(this@MainActivity) }.getOrDefault("{}")

        /** Same install id the server knows this phone by (reports, purchases, AI limits). */
        @JavascriptInterface
        fun getInstallId(): String = TelemetryUploader.installId(this@MainActivity)

        /** Keep the id the page already used (AI limits, purchases) if this phone has none yet. */
        @JavascriptInterface
        fun adoptInstallId(id: String) {
            val p = getSharedPreferences(AppConfig.PREFS_NAME, MODE_PRIVATE)
            if (!p.contains("install_id") && Regex("^[0-9a-fA-F-]{36}$").matches(id)) p.edit().putString("install_id", id.lowercase()).apply()
        }

        @JavascriptInterface
        fun setCloudSyncEnabled(enabled: Boolean) {
            AppConfig.setCloudSyncEnabled(this@MainActivity, enabled)
            checkDriveHealthAndFlush()
        }

        @JavascriptInterface
        fun saveNativeSettings(autoStart: Boolean, durationMin: Int, keywords: String, driveUrl: String) {
            AppConfig.setAutoStartEnabled(this@MainActivity, autoStart)
            BluetoothTriggerReceiver.syncBleWakeup(this@MainActivity)
            AppConfig.setDurationMinutes(this@MainActivity, durationMin)
            AppConfig.setCarKeywords(this@MainActivity, keywords)
            AppConfig.setDriveUrl(this@MainActivity, driveUrl)
            checkDriveHealthAndFlush()
        }

        @JavascriptInterface
        fun sendCommand(cmd: String, callbackId: String) {
            uiScope.launch(Dispatchers.IO) {
                val reply = ObdCaptureService.sendLiveCommand(cmd)
                val safeReply = JSONObject.quote(reply)
                val safeId = JSONObject.quote(callbackId)
                withContext(Dispatchers.Main) {
                    webView.evaluateJavascript("window.__onAndroidCmdReply($safeId, $safeReply);", null)
                }
            }
        }


        @JavascriptInterface
        fun savePdfBase64(fileName: String, base64Data: String) {
            uiScope.launch(Dispatchers.IO) {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    val resolver = contentResolver
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@MainActivity, "Saved PDF to Downloads: $fileName", Toast.LENGTH_LONG).show()
                            val openIntent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, "application/pdf")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { startActivity(openIntent) }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "PDF save failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }


        @JavascriptInterface
        fun emailPdfBase64(fileName: String, base64Data: String, subject: String, body: String) {
            uiScope.launch(Dispatchers.IO) {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    val resolver = contentResolver
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                    }
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { it.write(bytes) }
                        withContext(Dispatchers.Main) {
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/pdf"
                                putExtra(Intent.EXTRA_SUBJECT, subject)
                                putExtra(Intent.EXTRA_TEXT, body)
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            val chooser = Intent.createChooser(sendIntent, "Email Health Report PDF")
                            runCatching { startActivity(chooser) }.onFailure {
                                Toast.makeText(this@MainActivity, "No email app found (PDF saved to Downloads)", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Email PDF failed: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }


        @JavascriptInterface
        fun startT10Sniff(busMode: String, note: String) {
            runOnUiThread {
                if (!hasBluetoothPermissions()) {
                    requestRequiredPermissions()
                    return@runOnUiThread
                }
                val intent = Intent(this@MainActivity, ObdCaptureService::class.java).apply {
                    action = ObdCaptureService.ACTION_SNIFF_START
                    putExtra("bus_mode", if (busMode == "29bit") "29bit" else "11bit")
                    putExtra("note", note.ifBlank { "ICON T10 Sniff" })
                }
                runCatching { ContextCompat.startForegroundService(this@MainActivity, intent) }
            }
        }

        @JavascriptInterface
        fun addT10SniffMarker(label: String) {
            ObdCaptureService.addSniffMarker(label)
        }

        @JavascriptInterface
        fun stopT10Sniff() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, ObdCaptureService::class.java).apply {
                    action = ObdCaptureService.ACTION_SNIFF_STOP
                }
                runCatching { startService(intent) }
            }
        }

        @JavascriptInterface
        fun getVehicleControlsJson(vinOrKey: String): String {
            return AppConfig.getVehicleControlsJson(this@MainActivity, vinOrKey)
        }

        @JavascriptInterface
        fun setVehicleControlsJson(vinOrKey: String, json: String) {
            AppConfig.setVehicleControlsJson(this@MainActivity, vinOrKey, json)
        }

        @JavascriptInterface
        fun getT10SniffStateJson(): String {
            val lines = JSONArray()
            synchronized(ObdCaptureService.sniffRecentLines) {
                for (l in ObdCaptureService.sniffRecentLines) lines.put(l)
            }
            return JSONObject().apply {
                put("running", ObdCaptureService.sniffRunning)
                put("busMode", ObdCaptureService.sniffBusMode)
                put("status", ObdCaptureService.sniffStatus)
                put("frameCount", ObdCaptureService.sniffFrameCount)
                put("recentLines", lines)
            }.toString()
        }

        @JavascriptInterface
        fun getStateJson(): String {
            val (qBatches, qRows) = db.countPendingBatches()
            val sessionsArr = JSONArray()
            db.getRecentSessions(8).forEach { s ->
                sessionsArr.put(JSONObject().apply {
                    put("sessionId", s.sessionId)
                    put("vehicleName", s.vehicleName)
                    put("vin", s.vin)
                    put("rowCount", s.rowCount)
                    put("syncedRows", s.syncedRows)
                    put("dtcCount", s.dtcCount)
                })
            }
            val liveObj = runCatching { JSONObject(ObdCaptureService.liveSnapshotJson) }.getOrElse { JSONObject() }
            return JSONObject().apply {
                put("running", ObdCaptureService.isRunning)
                put("connected", ObdCaptureService.isBleConnected)
                put("needsScannerPicker", ObdCaptureService.needsScannerPicker)
                put("statusText", ObdCaptureService.statusText)
                put("vehicleName", ObdCaptureService.currentVehicle)
                put("vin", ObdCaptureService.currentVin)
                put("remainingSec", ObdCaptureService.remainingSeconds)
                put("totalRows", ObdCaptureService.currentTotalRows)
                put("live", liveObj)
                if (ObdCaptureService.hvBmsJson.isNotEmpty()) {
                    runCatching { put("hvBms", JSONObject(ObdCaptureService.hvBmsJson)) }
                }
                if (ObdCaptureService.extraSensorsJson.isNotEmpty()) {
                    runCatching { put("extraSensors", JSONObject(ObdCaptureService.extraSensorsJson)) }
                }
                if (ObdCaptureService.diagSnapshotJson.isNotEmpty()) {
                    runCatching { put("diag", JSONObject(ObdCaptureService.diagSnapshotJson)) }
                }
                put("bufferedBatches", qBatches)
                put("bufferedRows", qRows)
                put("driveHealth", JSONObject().apply {
                    put("ok", lastDriveHealthOk)
                    put("detail", lastDriveHealthDetail)
                })
                put("sessions", sessionsArr)
                put("settings", JSONObject().apply {
                    put("autoStart", AppConfig.isAutoStartEnabled(this@MainActivity))
                    put("cloudSync", AppConfig.isCloudSyncEnabled(this@MainActivity))
                    put("durationMin", AppConfig.getDurationMinutes(this@MainActivity))
                    put("keywords", AppConfig.getCarKeywords(this@MainActivity).joinToString(","))
                    put("driveUrl", AppConfig.getDriveUrl(this@MainActivity))
                    put("carAutoParams", AppConfig.getCarAutoParams(this@MainActivity).joinToString(","))
                })
            }.toString()
        }
    }

    override fun onDestroy() {
        billing?.end()
        uiScope.cancel()
        super.onDestroy()
    }
}
