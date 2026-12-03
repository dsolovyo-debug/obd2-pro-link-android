package com.dmitry.obd2prolink

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat

class BluetoothTriggerReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_BLE_BEACON_FOUND = "com.dmitry.obd2prolink.ACTION_BLE_BEACON_FOUND"
        private const val BLE_SCAN_REQ_CODE = 4205
        private const val BLE_COOLDOWN_MS = 25 * 60_000L

        private fun buildScanPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, BluetoothTriggerReceiver::class.java).apply {
                action = ACTION_BLE_BEACON_FOUND
            }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            return PendingIntent.getBroadcast(context, BLE_SCAN_REQ_CODE, intent, flags)
        }

        private fun hasScanPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
            }
        }

        @SuppressLint("MissingPermission")
        fun syncBleWakeup(context: Context) {
            runCatching {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
                if (!hasScanPermission(context)) return
                val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
                val adapter = runCatching { bm.adapter }.getOrNull() ?: return
                if (!runCatching { adapter.isEnabled }.getOrDefault(false)) return
                val scanner = runCatching { adapter.bluetoothLeScanner }.getOrNull() ?: return
            val pi = buildScanPendingIntent(context)

            if (!AppConfig.isAutoStartEnabled(context)) {
                runCatching { scanner.stopScan(pi) }
                return
            }

            val filters = mutableListOf<ScanFilter>()
            runCatching {
                filters.add(
                    ScanFilter.Builder()
                        .setServiceUuid(ParcelUuid.fromString(AppConfig.VGATE_SERVICE_UUID))
                        .build()
                )
            }
            filters.add(ScanFilter.Builder().setDeviceName(AppConfig.VGATE_DEVICE_HINT).build())
            filters.add(ScanFilter.Builder().setDeviceName("V-LINK").build())
            AppConfig.getSavedScannerAddresses(context).forEach { mac ->
                runCatching {
                    filters.add(ScanFilter.Builder().setDeviceAddress(mac).build())
                }
            }

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
                .build()

                runCatching { scanner.stopScan(pi) }
                runCatching { scanner.startScan(filters, settings, pi) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        if (!AppConfig.isAutoStartEnabled(context)) return
        if (ObdCaptureService.isRunning) return

        when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                val name = runCatching { device?.name }.getOrNull()?.uppercase() ?: return
                val keywords = AppConfig.getCarKeywords(context)

                if (keywords.any { kw -> name.contains(kw) }) {
                    val svcIntent = Intent(context, ObdCaptureService::class.java).apply {
                        action = ObdCaptureService.ACTION_START
                        putExtra("trigger_device", name)
                    }
                    runCatching { ContextCompat.startForegroundService(context, svcIntent) }
                }
            }

            ACTION_BLE_BEACON_FOUND -> {
                // Enforce 25-minute cooldown after a finished drive so a still-awake parked fob doesn't re-trigger
                val prefs = context.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
                val lastEnd = prefs.getLong("last_capture_end_ms", 0L)
                if (System.currentTimeMillis() - lastEnd < BLE_COOLDOWN_MS) return

                val results: ArrayList<ScanResult>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
                }
                val first = results?.firstOrNull() ?: return
                val dev = first.device ?: return
                val mac = dev.address
                val label = (runCatching { dev.name }.getOrNull() ?: first.scanRecord?.deviceName ?: "VLink BLE").trim()

                val svcIntent = Intent(context, ObdCaptureService::class.java).apply {
                    action = ObdCaptureService.ACTION_START
                    putExtra("trigger_device", "BLE:$label")
                    if (!mac.isNullOrBlank()) putExtra("target_address", mac)
                }
                runCatching { ContextCompat.startForegroundService(context, svcIntent) }
            }
        }
    }
}
