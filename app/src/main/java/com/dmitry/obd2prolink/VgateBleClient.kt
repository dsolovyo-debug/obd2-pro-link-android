package com.dmitry.obd2prolink

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

@SuppressLint("MissingPermission")
class VgateBleClient(private val context: Context) {

    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = btManager.adapter

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null
    private val cmdMutex = Mutex()
    private val rxBuffer = StringBuilder()
    private var pendingDeferred: CompletableDeferred<String>? = null
    private var readyDeferred: CompletableDeferred<Boolean>? = null
    @Volatile var onPassiveLine: ((String) -> Unit)? = null

    val isConnected: Boolean get() = gatt != null && writeChar != null

    suspend fun scanAndConnect(timeoutMs: Long = 8000L, targetAddress: String? = null): Boolean {
        val btAdapter = adapter ?: return false
        if (!runCatching { btAdapter.isEnabled }.getOrDefault(false)) return false

        if (!targetAddress.isNullOrBlank()) {
            val cleanMac = targetAddress.trim().uppercase()
            val directDev = runCatching { btAdapter.getRemoteDevice(cleanMac) }.getOrNull()
            if (directDev != null && connectGatt(directDev, 12000L)) {
                AppConfig.addSavedScannerAddress(context, cleanMac)
                return true
            }
            return false
        }

        // 1. Live-scan nearby BLE scanners first (handles multiple cars / multiple fobs without sticking to an out-of-range bonded fob)
        val savedMacs = AppConfig.getSavedScannerAddresses(context)
        val scanned = scanForBestKnownScanner(btAdapter, savedMacs, timeoutMs)
        if (scanned != null) {
            if (connectGatt(scanned, 12000L)) {
                AppConfig.addSavedScannerAddress(context, scanned.address)
                return true
            }
        }

        // 2. Fallback to bonded Vgate / IOS-Vlink device if advertising was quiet
        val bonded = runCatching { btAdapter.bondedDevices }.getOrNull()?.firstOrNull { dev ->
            val n = dev.name.orEmpty()
            dev.address.uppercase() in savedMacs || isObdScannerName(n)
        }
        if (bonded != null && connectGatt(bonded, 10000L)) {
            AppConfig.addSavedScannerAddress(context, bonded.address)
            return true
        }
        return false
    }

    suspend fun scanNearbyBleDevices(timeoutMs: Long = 5000L): JSONArray {
        val btAdapter = adapter ?: return JSONArray()
        if (!runCatching { btAdapter.isEnabled }.getOrDefault(false)) return JSONArray()
        val scanner = runCatching { btAdapter.bluetoothLeScanner }.getOrNull() ?: return JSONArray()
        val foundMap = LinkedHashMap<String, Triple<String, Int, Boolean>>()
        val savedMacs = AppConfig.getSavedScannerAddresses(context)

        // Pre-include bonded OBD devices so they show even if sleeping
        runCatching { btAdapter.bondedDevices }.getOrNull()?.forEach { dev ->
            val n = dev.name.orEmpty()
            if (isObdScannerName(n) || dev.address.uppercase() in savedMacs) {
                foundMap[dev.address.uppercase()] = Triple(n.ifEmpty { dev.address }, -60, true)
            }
        }

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = (dev.name ?: result.scanRecord?.deviceName ?: "").trim()
                val mac = dev.address?.uppercase() ?: return
                val isObd = isObdScannerName(name) || mac in savedMacs
                if (name.isEmpty() && !isObd) return
                val prev = foundMap[mac]
                if (prev == null || result.rssi > prev.second) {
                    foundMap[mac] = Triple(name.ifEmpty { mac }, result.rssi, isObd)
                }
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, cb) }
        try {
            delay(timeoutMs)
        } finally {
            runCatching { scanner.stopScan(cb) }
        }

        val sorted = foundMap.entries.sortedWith(
            compareByDescending<Map.Entry<String, Triple<String, Int, Boolean>>> { it.value.third }
                .thenByDescending { it.value.second }
        )
        val arr = JSONArray()
        for ((mac, info) in sorted.take(20)) {
            arr.put(JSONObject().apply {
                put("address", mac)
                put("name", info.first)
                put("rssi", info.second)
                put("isObd", info.third)
                put("saved", mac in savedMacs)
            })
        }
        return arr
    }

    private fun isObdScannerName(name: String): Boolean {
        if (name.isBlank()) return false
        val u = name.uppercase()
        return u.contains(AppConfig.VGATE_DEVICE_HINT.uppercase()) ||
            u.contains("V-LINK") ||
            u.contains("VGATE") ||
            u.contains("OBD") ||
            u.contains("ELM327") ||
            u.contains("VEEPEAK") ||
            u.contains("CARISTA") ||
            u.contains("BAFX") ||
            u.contains("OBDLINK")
    }

    private suspend fun scanForBestKnownScanner(
        btAdapter: BluetoothAdapter,
        savedMacs: Set<String>,
        timeoutMs: Long
    ): BluetoothDevice? {
        val scanner = btAdapter.bluetoothLeScanner ?: return null
        val found = CompletableDeferred<BluetoothDevice?>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = dev.name ?: result.scanRecord?.deviceName ?: ""
                val mac = dev.address?.uppercase().orEmpty()
                if (mac in savedMacs || isObdScannerName(name)) {
                    if (!found.isCompleted) found.complete(dev)
                }
            }
            override fun onScanFailed(errorCode: Int) {
                if (!found.isCompleted) found.complete(null)
            }
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        runCatching { scanner.startScan(null, settings, cb) }
        return try {
            withTimeoutOrNull(timeoutMs) { found.await() }
        } finally {
            runCatching { scanner.stopScan(cb) }
        }
    }

    private suspend fun connectGatt(device: BluetoothDevice, timeoutMs: Long): Boolean {
        disconnect()
        readyDeferred = CompletableDeferred()
        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    runCatching { g.discoverServices() }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    writeChar = null
                    notifyChar = null
                    readyDeferred?.complete(false)
                    pendingDeferred?.complete("")
                }
            }

            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    readyDeferred?.complete(false)
                    return
                }
                // 1. Primary: Vgate iCar Pro UUIDs
                val vgateSvc = g.getService(UUID.fromString(AppConfig.VGATE_SERVICE_UUID))
                val vgateCh = vgateSvc?.getCharacteristic(UUID.fromString(AppConfig.VGATE_CHAR_UUID))
                if (vgateCh != null) {
                    writeChar = vgateCh
                    notifyChar = vgateCh
                } else {
                    // 2. Fallback: standard BLE OBD2 UUIDs (FFF0 / FFE0 / generic notify+write)
                    val fff0 = g.getService(UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb"))
                    val ffe0 = g.getService(UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"))
                    when {
                        fff0 != null -> {
                            notifyChar = fff0.getCharacteristic(UUID.fromString("0000fff1-0000-1000-8000-00805f9b34fb"))
                            writeChar = fff0.getCharacteristic(UUID.fromString("0000fff2-0000-1000-8000-00805f9b34fb")) ?: notifyChar
                        }
                        ffe0 != null -> {
                            val ch = ffe0.getCharacteristic(UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"))
                            writeChar = ch
                            notifyChar = ch
                        }
                        else -> {
                            for (svc in g.services) {
                                val u = svc.uuid.toString().lowercase()
                                if (u.startsWith("00001800") || u.startsWith("00001801") || u.startsWith("0000180a")) continue
                                val w = svc.characteristics.firstOrNull {
                                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                                }
                                val n = svc.characteristics.firstOrNull {
                                    (it.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                                }
                                if (w != null && n != null) {
                                    writeChar = w
                                    notifyChar = n
                                    break
                                }
                            }
                        }
                    }
                }

                val nCh = notifyChar
                if (writeChar == null || nCh == null) {
                    readyDeferred?.complete(false)
                    return
                }
                g.setCharacteristicNotification(nCh, true)
                val cccd = nCh.getDescriptor(UUID.fromString(AppConfig.CCCD_UUID))
                if (cccd != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                } else {
                    readyDeferred?.complete(true)
                }
            }

            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                readyDeferred?.complete(status == BluetoothGatt.GATT_SUCCESS)
            }

            override fun onCharacteristicChanged(
                g: BluetoothGatt,
                c: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleIncoming(value)
            }

            @Suppress("DEPRECATION")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                c.value?.let { handleIncoming(it) }
            }
        }
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        val ok = withTimeoutOrNull(timeoutMs) { readyDeferred?.await() } == true
        if (!ok) disconnect()
        return ok
    }

    private fun handleIncoming(bytes: ByteArray) {
        val text = String(bytes, Charsets.UTF_8)
        val passiveCb = onPassiveLine
        if (passiveCb != null) {
            synchronized(rxBuffer) {
                rxBuffer.append(text)
                var nl = rxBuffer.indexOfAny(charArrayOf('\r', '\n'))
                while (nl >= 0) {
                    val line = rxBuffer.substring(0, nl).replace(">", "").trim()
                    rxBuffer.delete(0, nl + 1)
                    if (line.isNotEmpty()) runCatching { passiveCb(line) }
                    nl = rxBuffer.indexOfAny(charArrayOf('\r', '\n'))
                }
            }
            return
        }
        synchronized(rxBuffer) {
            rxBuffer.append(text)
            if (rxBuffer.contains(">")) {
                val full = rxBuffer.toString().replace(">", "").trim()
                rxBuffer.clear()
                pendingDeferred?.complete(full)
            }
        }
    }

    suspend fun writeRawNoWait(cmd: String) {
        val g = gatt ?: return
        val ch = writeChar ?: return
        val payload = (cmd + "\r").toByteArray(Charsets.UTF_8)
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { g.writeCharacteristic(ch, payload, writeType) }
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = payload
            @Suppress("DEPRECATION")
            runCatching { g.writeCharacteristic(ch) }
        }
    }

    suspend fun sendCommand(cmd: String, timeoutMs: Long = 2200L): String = cmdMutex.withLock {
        val g = gatt ?: return ""
        val ch = writeChar ?: return ""
        synchronized(rxBuffer) { rxBuffer.clear() }
        val def = CompletableDeferred<String>()
        pendingDeferred = def

        val payload = (cmd.trim() + "\r").toByteArray(Charsets.UTF_8)
        delay(25)
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { g.writeCharacteristic(ch, payload, writeType) }
        } else {
            @Suppress("DEPRECATION")
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            ch.value = payload
            @Suppress("DEPRECATION")
            runCatching { g.writeCharacteristic(ch) }
        }

        val reply = withTimeoutOrNull(timeoutMs) { def.await() }
        pendingDeferred = null
        reply ?: synchronized(rxBuffer) {
            val partial = rxBuffer.toString().trim()
            rxBuffer.clear()
            partial
        }
    }

    suspend fun initElm327(): Boolean {
        sendCommand("ATZ", 1800)
        delay(1100)
        sendCommand("ATE0", 1200)
        sendCommand("ATL0", 1200)
        sendCommand("ATS0", 1200)
        sendCommand("ATH0", 1200)
        sendCommand("ATSP6", 1500)
        val check = sendCommand("0100", 2500)
        if (!check.uppercase().contains("4100")) {
            sendCommand("ATSP0", 1500)
            val fallback = sendCommand("0100", 3500)
            return fallback.uppercase().contains("4100")
        }
        return true
    }

    fun disconnect() {
        onPassiveLine = null
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        writeChar = null
        notifyChar = null
        pendingDeferred?.complete("")
        pendingDeferred = null
    }
}
