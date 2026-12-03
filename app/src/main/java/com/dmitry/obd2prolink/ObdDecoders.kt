package com.dmitry.obd2prolink

import org.json.JSONObject
import java.util.Locale

object ObdDecoders {

    fun cleanHex(raw: String): String =
        raw.uppercase().replace(Regex("[^0-9A-F]"), "")

    fun reassembleIsoTpHex(raw: String): String {
        val up = raw.uppercase()
        if (Regex("\\b0:").containsMatchIn(up)) {
            val parts = Regex("[0-9A-F]:([0-9A-F]+)").findAll(up).map { it.groupValues[1] }.toList()
            if (parts.isNotEmpty()) return parts.joinToString("")
        }
        val tokens = up.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isNotEmpty() && tokens.all { it.length >= 7 && Regex("^7[0-9A-F]{2}[12][0-9A-F]").containsMatchIn(it) }) {
            return tokens.joinToString("") { t -> if (t[3] == '1') t.substring(7) else t.substring(5) }
        }
        if (tokens.isNotEmpty() && tokens.all { it.length >= 12 && Regex("^18DAF1[0-9A-F]{2}[12][0-9A-F]").containsMatchIn(it) }) {
            return tokens.joinToString("") { t -> if (t[8] == '1') t.substring(12) else t.substring(10) }
        }
        return cleanHex(up)
    }

    fun findPidBytes(raw: String, modeHex: String, pidHex: String, needed: Int): List<Int>? {
        val hex = cleanHex(raw)
        val needle = (modeHex + pidHex).uppercase()
        val idx = hex.indexOf(needle)
        if (idx < 0) return null
        val start = idx + needle.length
        if (start + needed * 2 > hex.length) return null
        return (0 until needed).map { i ->
            hex.substring(start + i * 2, start + i * 2 + 2).toInt(16)
        }
    }

    fun decodeRpm(raw: String): Double? =
        findPidBytes(raw, "41", "0C", 2)?.let { ((it[0] * 256) + it[1]) / 4.0 }

    fun decodeSpeedMph(raw: String): Double? =
        findPidBytes(raw, "41", "0D", 1)?.let { it[0] * 0.621371 }

    fun decodeCoolantF(raw: String): Double? =
        findPidBytes(raw, "41", "05", 1)?.let { ((it[0] - 40) * 9.0 / 5.0) + 32.0 }

    fun decodeIntakeF(raw: String): Double? =
        findPidBytes(raw, "41", "0F", 1)?.let { ((it[0] - 40) * 9.0 / 5.0) + 32.0 }

    fun decodeLoadPct(raw: String): Double? =
        findPidBytes(raw, "41", "04", 1)?.let { (it[0] * 100.0) / 255.0 }

    fun decodeThrottlePct(raw: String): Double? =
        findPidBytes(raw, "41", "11", 1)?.let { (it[0] * 100.0) / 255.0 }

    fun decodeMafGs(raw: String): Double? =
        findPidBytes(raw, "41", "10", 2)?.let { ((it[0] * 256) + it[1]) / 100.0 }

    fun decodeFuelTrimPct(raw: String, pidHex: String): Double? =
        findPidBytes(raw, "41", pidHex, 1)?.let { ((it[0] - 128) * 100.0) / 128.0 }

    fun decodeControlVoltage(raw: String): Double? = findPidBytes(raw, "41", "42", 2)?.let { val v = ((it[0] shl 8) or it[1]) / 1000.0; if (v in 6.0..18.0) v else null }


    fun decodeMapKpa(raw: String): Double? =
        findPidBytes(raw, "41", "0B", 1)?.let { it[0].toDouble() }

    fun decodeTimingDeg(raw: String): Double? =
        findPidBytes(raw, "41", "0E", 1)?.let { (it[0] / 2.0) - 64.0 }

    fun decodeFuelRailPsi(raw: String): Double? =
        findPidBytes(raw, "41", "59", 2)?.let { ((it[0] * 256) + it[1]) * 10.0 * 0.145038 }

    fun decodeO2LambdaAndMa(raw: String): Pair<Double, Double>? =
        findPidBytes(raw, "41", "34", 4)?.let {
            val lam = ((it[0] * 256) + it[1]) * 2.0 / 65536.0
            val ma = (((it[2] * 256) + it[3]) / 256.0) - 128.0
            Pair(lam, ma)
        }

    fun decodeCatTempF(raw: String, pidHex: String): Double? =
        findPidBytes(raw, "41", pidHex, 2)?.let { ((((it[0] * 256) + it[1]) / 10.0) - 40.0) * 9.0 / 5.0 + 32.0 }

    fun decodePct(raw: String, pidHex: String): Double? =
        findPidBytes(raw, "41", pidHex, 1)?.let { (it[0] * 100.0) / 255.0 }

    fun decodeAmbientF(raw: String): Double? =
        findPidBytes(raw, "41", "46", 1)?.let { ((it[0] - 40) * 9.0 / 5.0) + 32.0 }

    fun decodeBaroKpa(raw: String): Double? =
        findPidBytes(raw, "41", "33", 1)?.let { it[0].toDouble() }

    fun decodeEvapVaporKpa(raw: String): Double? =
        findPidBytes(raw, "41", "53", 2)?.let { ((it[0] * 256) + it[1]) / 200.0 }

    fun decodeActualTorquePct(raw: String): Double? =
        findPidBytes(raw, "41", "62", 1)?.let { (it[0] - 125).toDouble() }

    fun decodeFuelRateGs(raw: String): Double? =
        findPidBytes(raw, "41", "9D", 2)?.let { ((it[0] * 256) + it[1]) * 0.02 }

    fun decodeAtrv(raw: String): Double? {
        val m = Regex("(\\d+\\.\\d+)\\s*V", RegexOption.IGNORE_CASE).find(raw)
        return m?.groupValues?.get(1)?.toDoubleOrNull()
    }

    fun decodeVin(raw: String): String? {
        val hex = reassembleIsoTpHex(raw)
        val idx = hex.indexOf("490201")
        if (idx < 0) return null
        val payload = hex.substring(idx + 6)
        val sb = StringBuilder()
        var i = 0
        while (i + 2 <= payload.length && sb.length < 17) {
            val b = payload.substring(i, i + 2).toIntOrNull(16) ?: break
            if (b in 48..57 || b in 65..90) {
                sb.append(b.toChar())
            }
            i += 2
        }
        val vin = sb.toString()
        return if (vin.length >= 11) vin else null
    }

    fun decodeDtcs(raw: String, modeReplyHex: String): List<String> {
        if (raw.isBlank() || raw.contains("NO DATA", ignoreCase = true)) return emptyList()
        val prefix = modeReplyHex.uppercase()
        val out = mutableListOf<String>()
        val prefixes = charArrayOf('P', 'C', 'B', 'U')
        val frames = raw.uppercase().split(Regex("[\\r\\n\\s]+")).filter { it.isNotEmpty() }
        for (frame in frames) {
            val clean = cleanHex(frame)
            val idx = clean.indexOf(prefix)
            if (idx < 0) continue
            val payload = clean.substring(idx + prefix.length)
            if (payload.length < 2) continue
            val count = payload.substring(0, 2).toIntOrNull(16) ?: 0
            if (count == 0) continue
            val data = payload.substring(2)
            var i = 0
            while (i + 4 <= data.length) {
                val chunk = data.substring(i, i + 4)
                i += 4
                if (chunk == "0000") continue
                val first = chunk.substring(0, 1).toIntOrNull(16) ?: continue
                val letter = prefixes[(first shr 2) and 0x03]
                val d1 = first and 0x03
                val code = "$letter$d1${chunk.substring(1)}"
                if (!out.contains(code)) out.add(code)
            }
        }
        return out
    }

    fun decodeHyundaiHvBms(raw: String): JSONObject? {
        val hex = reassembleIsoTpHex(raw)
        val idx = hex.indexOf("620101")
        if (idx < 0) return null
        val p = hex.substring(idx + 6)
        if (p.length < 54) return null
        val b = IntArray(p.length / 2) { i -> p.substring(i * 2, i * 2 + 2).toInt(16) }
        if (b.size < 27) return null
        val socPct = b[4] / 2.0
        var rawCurr = (b[10] shl 8) or b[11]
        if (rawCurr >= 32768) rawCurr -= 65536
        val currentA = rawCurr / 10.0
        val packV = ((b[12] shl 8) or b[13]) / 10.0
        val tMaxC = if (b[14] < 128) b[14] else b[14] - 256
        val tMinC = if (b[15] < 128) b[15] else b[15] - 256
        val cellMaxV = b[23] * 0.02
        val cellMinV = b[25] * 0.02
        return JSONObject().apply {
            put("socPct", Math.round(socPct * 10.0) / 10.0)
            put("packV", Math.round(packV * 10.0) / 10.0)
            put("currentA", Math.round(currentA * 10.0) / 10.0)
            put("cellMaxV", Math.round(cellMaxV * 100.0) / 100.0)
            put("cellMinV", Math.round(cellMinV * 100.0) / 100.0)
            put("cellDeltaMv", Math.round((cellMaxV - cellMinV) * 1000.0))
            put("tempMaxC", tMaxC)
            put("tempMinC", tMinC)
            if (b.size > 26) {
                put("cellMaxId", b[24])
                put("cellMinId", b[26])
            }
            if (b.size > 29) {
                put("hvFanStatus", b[27])
                put("hvFanHz", b[28])
                if (b[29] > 0) put("hvAuxV", Math.round((b[29] / 10.0) * 10.0) / 10.0)
            }
            if (b.size >= 46) {
                val chgKwh = ((b[38].toLong() shl 24) or (b[39].toLong() shl 16) or (b[40].toLong() shl 8) or b[41].toLong()) / 10.0
                val disKwh = ((b[42].toLong() shl 24) or (b[43].toLong() shl 16) or (b[44].toLong() shl 8) or b[45].toLong()) / 10.0
                put("lifetimeChargeKwh", Math.round(chgKwh * 10.0) / 10.0)
                put("lifetimeDischargeKwh", Math.round(disKwh * 10.0) / 10.0)
            }
            if (b.size >= 55) {
                val invV = (b[51] shl 8) or b[52]
                if (invV in 1..6500) put("inverterCapV", invV)
                var mRpm = (b[53] shl 8) or b[54]
                if (mRpm >= 32768) mRpm -= 65536
                put("driveMotorRpm", mRpm)
            }
            if (b.size >= 59) {
                val iso = (b[57] shl 8) or b[58]
                if (iso in 1..65534) put("isolationKohm", iso)
            }
        }
    }

    fun decodeOdometerMiles(raw: String): Double? =
        findPidBytes(raw, "41", "A6", 4)?.let {
            val km = ((it[0].toLong() shl 24) or (it[1].toLong() shl 16) or (it[2].toLong() shl 8) or it[3].toLong()) / 10.0
            km * 0.621371
        }

    private fun extractPayloadBytes(raw: String, respPrefix: String): IntArray? {
        val hex = reassembleIsoTpHex(raw)
        val idx = hex.indexOf(respPrefix.uppercase())
        if (idx < 0) return null
        val p = hex.substring(idx + respPrefix.length)
        if (p.length < 4) return null
        return IntArray(p.length / 2) { i -> p.substring(i * 2, i * 2 + 2).toInt(16) }
    }

    // 7A0 -> 22C00B: 4-wheel TPMS pressures (psi) & temps (F)
    fun decodeHyundaiTpms(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "62C00B") ?: return null
        if (b.size < 21) return null
        val out = JSONObject()
        val wheels = listOf(
            Triple("Fl", 4, 5),
            Triple("Fr", 9, 10),
            Triple("Rl", 14, 15),
            Triple("Rr", 19, 20)
        )
        var any = false
        for ((tag, pIdx, tIdx) in wheels) {
            val psi = b[pIdx] / 5.0
            val tempC = b[tIdx] - 50
            if (psi > 0.0 && psi <= 51.0) {
                out.put("tpms${tag}Psi", Math.round(psi * 10.0) / 10.0)
                any = true
            }
            if (tempC > -50 && tempC <= 100) {
                out.put("tpms${tag}F", Math.round((tempC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
                any = true
            }
        }
        return if (any) out else null
    }

    // 7E1 -> 2201A5 (6-speed DCT temps & clutch/line pressures)
    fun decodeHyundaiDct(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "6201A5") ?: return null
        if (b.size < 8) return null
        val out = JSONObject()
        val t1C = b[6] - 40
        val t2C = b[7] - 40
        if (t1C in -40..215) out.put("dctTemp1F", Math.round((t1C * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        if (t2C in -40..215) out.put("dctTemp2F", Math.round((t2C * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        out.put("dctOddGear", b[4])
        out.put("dctEvenGear", b[5])
        if (b.size >= 30) {
            val c1 = ((b[24] shl 8) or b[25]) * 19.53 / 10000.0
            val c2 = ((b[26] shl 8) or b[27]) * 19.53 / 10000.0
            val ln = ((b[28] shl 8) or b[29]) * 19.53 / 10000.0
            if (c1 <= 127.0) out.put("dctClutch1Bar", Math.round(c1 * 100.0) / 100.0)
            if (c2 <= 127.0) out.put("dctClutch2Bar", Math.round(c2 * 100.0) / 100.0)
            if (ln <= 127.0) out.put("dctLineBar", Math.round(ln * 100.0) / 100.0)
        }
        return out
    }

    // 7E1 -> 2201A0 (ATF temp & current gear fallback)
    fun decodeHyundaiAtf(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "6201A0") ?: return null
        if (b.size < 22) return null
        val out = JSONObject()
        val atfC = b[13] - 40
        if (atfC in -40..215) out.put("atfTempF", Math.round((atfC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        out.put("gearSelector", b[20])
        out.put("currentGear", b[21])
        if (b.size >= 23) out.put("commandedGear", b[22])
        if (b.size >= 25) out.put("brakePedal", b[24] > 0)
        return out
    }

    // 7E4 -> 220105 (HV Battery State of Health %)
    fun decodeHyundaiHvSoh(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "620105") ?: return null
        if (b.size < 27) return null
        val soh = ((b[25] shl 8) or b[26]) / 10.0
        if (soh <= 0.0 || soh > 105.0) return null
        return JSONObject().apply {
            put("hvSohPct", Math.round(soh * 10.0) / 10.0)
        }
    }

    // 7E0 -> 22E001 (Engine Oil Temperature F)
    fun decodeHyundaiOilTempF(raw: String): Double? {
        val b = extractPayloadBytes(raw, "62E001") ?: return null
        if (b.size < 35) return null
        val oilC = (b[34] * 3.0 / 4.0) - 48.0
        return if (oilC in -40.0..150.0) Math.round((oilC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0 else null
    }

    // Mode 01 PID 01: MIL status, DTC count, and I/M readiness monitor summary
    fun decodeImReadiness(raw: String): JSONObject? {
        val b = findPidBytes(raw, "41", "01", 4) ?: return null
        val milOn = (b[0] and 0x80) != 0
        val dtcCount = b[0] and 0x7F
        val monitors = listOf(
            Triple("Misfire", (b[1] and 0x01) != 0, (b[1] and 0x10) == 0),
            Triple("Fuel System", (b[1] and 0x02) != 0, (b[1] and 0x20) == 0),
            Triple("Components", (b[1] and 0x04) != 0, (b[1] and 0x40) == 0),
            Triple("Catalyst", (b[2] and 0x01) != 0, (b[3] and 0x01) == 0),
            Triple("EVAP", (b[2] and 0x04) != 0, (b[3] and 0x04) == 0),
            Triple("O2 Sensor", (b[2] and 0x20) != 0, (b[3] and 0x20) == 0),
            Triple("O2 Heater", (b[2] and 0x40) != 0, (b[3] and 0x40) == 0),
            Triple("EGR / VVT", (b[2] and 0x80) != 0, (b[3] and 0x80) == 0)
        )
        var supported = 0
        var ready = 0
        val monObj = JSONObject()
        for ((name, sup, rdy) in monitors) {
            if (sup) {
                supported++
                if (rdy) ready++
                monObj.put(name, if (rdy) "READY" else "INC")
            }
        }
        return JSONObject().apply {
            put("milOn", milOn)
            put("dtcCount", dtcCount)
            put("readyCount", ready)
            put("supportedCount", supported)
            put("monitors", monObj)
        }
    }

    // Mode 06 MID A2-A5: per-cylinder current + 10-drive EWMA misfire counts
    fun decodeMode06Misfire(raw: String, midHex: String): Pair<Int, Int>? {
        val hex = reassembleIsoTpHex(raw)
        val mid = midHex.uppercase()
        val curIdx = hex.indexOf("${mid}0C24")
        val ewmaIdx = hex.indexOf("${mid}0B24")
        if (curIdx < 0 && ewmaIdx < 0) return null
        val cur = if (curIdx >= 0 && curIdx + 10 <= hex.length) hex.substring(curIdx + 6, curIdx + 10).toIntOrNull(16) ?: 0 else 0
        val ewma = if (ewmaIdx >= 0 && ewmaIdx + 10 <= hex.length) hex.substring(ewmaIdx + 6, ewmaIdx + 10).toIntOrNull(16) ?: 0 else 0
        return Pair(cur, ewma)
    }

    // Cleanly extracts positive UDS response hex payload (returns null on NO DATA / 7F NRC / ERROR)
    fun extractUdsPayloadHex(raw: String, positivePrefix: String): String? {
        val up = raw.uppercase()
        if (up.contains("NO DATA") || up.contains("ERROR") || up.contains("UNABLE") || up.contains("STOPPED")) return null
        val hex = reassembleIsoTpHex(raw)
        if (hex.isEmpty() || hex.startsWith("7F")) return null
        val idx = hex.indexOf(positivePrefix.uppercase())
        if (idx < 0) return null
        val payload = hex.substring(idx + positivePrefix.length)
        return if (payload.length >= 2) payload else null
    }

    // Formats a generic decoded summary string + raw hex for 4-car UDS logging
    fun decodeFleetUdsModule(carKey: String, cmd: String, raw: String): JSONObject? {
        val cleanCmd = cmd.uppercase().trim()
        val posPrefix = when {
            cleanCmd.startsWith("22") && cleanCmd.length >= 6 -> "62" + cleanCmd.substring(2, 6)
            cleanCmd.startsWith("21") && cleanCmd.length >= 4 -> "61" + cleanCmd.substring(2, 4)
            else -> return null
        }
        val payloadHex = extractUdsPayloadHex(raw, posPrefix) ?: return null
        val bytes = payloadHex.chunked(2).mapNotNull { it.toIntOrNull(16) }
        if (bytes.isEmpty()) return null

        val out = JSONObject()
        out.put("cmd", cleanCmd)
        out.put("rawHex", payloadHex.take(64))

        // Car-specific decoded fields where formulas are verified
        when ("$carKey:$cleanCmd") {
            "elantra:22BC03" -> {
                if (bytes.size >= 8) {
                    val b4 = bytes[4]; val b5 = bytes[5]; val b7 = bytes[7]
                    val trunk = (b4 and 0x80) != 0
                    val fl = (b4 and 0x20) != 0; val fr = (b4 and 0x10) != 0
                    val handbrake = (b4 and 0x08) != 0
                    val rr = (b4 and 0x04) != 0; val rl = (b4 and 0x01) != 0
                    val passBelt = (b5 and 0x04) != 0; val drvBelt = (b5 and 0x02) != 0
                    val defog = (b7 and 0x02) != 0
                    val flags = mutableListOf<String>()
                    if (drvBelt) flags.add("DrvBelt"); if (passBelt) flags.add("PassBelt")
                    if (handbrake) flags.add("Handbrake"); if (defog) flags.add("Defog")
                    if (fl || fr || rl || rr || trunk) flags.add("Door/TrunkOpen")
                    out.put("driverSeatbelt", drvBelt); out.put("passSeatbelt", passBelt)
                    out.put("handbrake", handbrake); out.put("defogger", defog)
                    out.put("summary", if (flags.isEmpty()) "All Closed/Normal" else flags.joinToString(", "))
                }
            }
            "elantra:22BC04" -> {
                if (bytes.size >= 7) {
                    val b4 = bytes[4]; val b6 = bytes[6]
                    val rev = (b4 and 0x10) != 0
                    val locked = ((b4 and 0x08) != 0) || ((b4 and 0x04) != 0)
                    val rearBelts = ((b6 and 0x08) != 0) || ((b6 and 0x04) != 0) || ((b6 and 0x02) != 0)
                    out.put("reverseGear", rev); out.put("doorsLocked", locked); out.put("rearSeatbelts", rearBelts)
                    val tags = mutableListOf<String>()
                    if (rev) tags.add("Reverse"); if (locked) tags.add("Locked"); if (rearBelts) tags.add("RearBelts")
                    out.put("summary", if (tags.isEmpty()) "Unlocked/Fwd" else tags.joinToString(", "))
                }
            }
            "elantra:220100" -> {
                out.put("summary", String.format(Locale.US, "ABS/ESC Live (%d bytes)", bytes.size))
            }
            "legacy:220005" -> {
                val c = bytes[0] - 40
                if (c in -40..215) {
                    val f = Math.round((c * 9.0 / 5.0 + 32.0) * 10.0) / 10.0
                    out.put("coolantExtF", f)
                    out.put("summary", "${f}°F")
                }
            }
            "legacy:220023" -> {
                if (bytes.size >= 2) {
                    val kpa = ((bytes[0] shl 8) or bytes[1]) * 10.0
                    val psi = Math.round(kpa * 0.145038 * 10.0) / 10.0
                    out.put("fuelRailExtPsi", psi)
                    out.put("summary", "${psi} psi")
                }
            }
            "legacy:2210A1" -> {
                val v = Math.round((bytes[0] * 0.02) * 100.0) / 100.0
                out.put("mafVolts", v)
                out.put("summary", "${v} V")
            }
            "legacy:221022" -> {
                if (bytes.size >= 4) {
                    val fl = Math.round(bytes[0] * 0.2 * 10.0) / 10.0
                    val fr = Math.round(bytes[1] * 0.2 * 10.0) / 10.0
                    val rl = Math.round(bytes[2] * 0.2 * 10.0) / 10.0
                    val rr = Math.round(bytes[3] * 0.2 * 10.0) / 10.0
                    out.put("tpmsFlPsi", fl); out.put("tpmsFrPsi", fr)
                    out.put("tpmsRlPsi", rl); out.put("tpmsRrPsi", rr)
                    out.put("summary", "FL $fl / FR $fr / RL $rl / RR $rr psi")
                }
            }
            "legacy:221032" -> {
                if (bytes.size >= 2) {
                    val rawVal = (bytes[0] shl 8) or bytes[1]
                    val signed = if (rawVal >= 32768) rawVal - 65536 else rawVal
                    val deg = Math.round(signed * 0.1 * 10.0) / 10.0
                    out.put("steeringDeg", deg)
                    out.put("summary", "${deg}°")
                }
            }
            "e350:222017" -> {
                if (bytes.size >= 2) {
                    val raw16 = (bytes[0] shl 8) or bytes[1]
                    val f = Math.round(((raw16 * 27.0 / 32.0) + 32.0) * 10.0) / 10.0
                    if (f in -40.0..350.0) {
                        out.put("radiatorTempF", f)
                        out.put("summary", "${f}°F")
                    }
                }
            }
            "e350:222071" -> {
                if (bytes.size >= 2) {
                    val kpa = ((bytes[0] shl 8) or bytes[1]) * 0.4998701
                    val psi = Math.round(kpa * 0.145038 * 10.0) / 10.0
                    if (psi in 0.0..5000.0) {
                        out.put("fuelRailExtPsi", psi)
                        out.put("summary", "${psi} psi")
                    }
                }
            }
            "e350:222095" -> {
                val f = Math.round(((bytes[0] * 27.0 / 20.0) - 54.0) * 10.0) / 10.0
                if (f in -40.0..320.0) {
                    out.put("oilTempF", f)
                    out.put("summary", "${f}°F")
                }
            }
            "e350:220230" -> {
                if (bytes.size >= 12) {
                    val f = Math.round(((bytes[11] * 9.0 / 5.0) - 58.0) * 10.0) / 10.0
                    if (f in -40.0..350.0) {
                        out.put("atfTempF", f)
                        out.put("summary", "${f}°F")
                    }
                }
            }
            "e350:222005" -> {
                val v = Math.round((bytes[0] * 25.9 / 255.0) * 100.0) / 100.0
                if (v in 5.0..18.0) {
                    out.put("auxBattV", v)
                    out.put("summary", "${v} V")
                }
            }
        }
        if (!out.has("summary")) {
            out.put("summary", "OK (${bytes.size}B): ${payloadHex.take(16)}")
        }
        return out
    }

    // 7E0 -> 22ED27 (12V Intelligent Battery Sensor: SOH%, SOC%, Temp, Current, Aging/Drain flags)
    fun decodeHyundai12vIbs(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "62ED27") ?: return null
        if (b.size < 11) return null
        val out = JSONObject()
        val soc = b[9]
        val soh = b[10]
        if (soc in 1..100) out.put("batt12vSocPct", soc)
        if (soh in 1..100) out.put("batt12vSohPct", soh)
        val volt = Math.round(((b[7] * 12.75 / 255.0) + 6.0) * 100.0) / 100.0
        if (volt in 6.5..18.0) out.put("batt12vIbsV", volt)
        val tempC = (b[8] / 2.0) - 40.0
        if (tempC in -40.0..85.0) out.put("batt12vTempF", Math.round((tempC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        if (b.size >= 34) {
            var rawI = (b[32] shl 8) or b[33]
            if (rawI >= 32768) rawI -= 65536
            out.put("batt12vCurrentA", Math.round((rawI / 10.0) * 10.0) / 10.0)
        } else {
            out.put("batt12vCurrentA", Math.round((b[6] / 10.0) * 10.0) / 10.0)
        }
        if (b.size >= 23) {
            out.put("batt12vCapacityAh", b[20])
            out.put("batt12vDrainFlag", (b[22] and 0x08) != 0)
            out.put("batt12vAgingFlag", (b[22] and 0x02) != 0)
        }
        return if (out.length() > 0) out else null
    }

    // 7E4 -> 220106 (HV Cooling Input Temp, Fan Duty %, AC Compressor RPM, Power Relay Temp)
    fun decodeHyundaiHvCooling(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "620106") ?: return null
        if (b.size < 13) return null
        val out = JSONObject()
        val inC = if (b[4] < 128) b[4] else b[4] - 256
        if (inC in -40..120) out.put("hvCoolInletF", Math.round((inC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        if (b[8] in 0..100) out.put("hvFanDutyPct", b[8])
        out.put("acCompRpm", b[12] * 20)
        if (b.size >= 21) {
            val praC = (if (b[20] < 128) b[20] else b[20] - 256) * 2
            if (praC in -40..150) out.put("hvRelayTempF", Math.round((praC * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        }
        return out
    }

    // 7D1 -> 220104 (4-Wheel Speeds MPH, Steering Wheel Angle deg, Brake Pressure %)
    fun decodeHyundaiChassis(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "620104") ?: return null
        if (b.size < 15) return null
        val out = JSONObject()
        out.put("wheelFlMph", Math.round(b[11] * 0.621371 * 10.0) / 10.0)
        out.put("wheelFrMph", Math.round(b[12] * 0.621371 * 10.0) / 10.0)
        out.put("wheelRrMph", Math.round(b[13] * 0.621371 * 10.0) / 10.0)
        out.put("wheelRlMph", Math.round(b[14] * 0.621371 * 10.0) / 10.0)
        if (b.size >= 27) {
            var rawSt = (b[25] shl 8) or b[26]
            if (rawSt >= 32768) rawSt -= 65536
            val deg = Math.round((rawSt / 10.0) * 10.0) / 10.0
            if (deg in -900.0..900.0) out.put("steeringDeg", deg)
        }
        if (b.size >= 34) {
            var rawBrk = (b[32] shl 8) or b[33]
            if (rawBrk >= 32768) rawBrk -= 65536
            val pct = Math.round((rawBrk / 86.7) * 10.0) / 10.0
            if (pct in 0.0..120.0) out.put("brakePressPct", pct)
        }
        return out
    }

    // 7B3 -> 220101 (Cabin HVAC Vent Temperatures F)
    fun decodeHyundaiHvac(raw: String): JSONObject? {
        val b = extractPayloadBytes(raw, "620101") ?: return null
        if (b.size < 10) return null
        val out = JSONObject()
        val v1C = (b[8] / 2.0) - 40.0
        val v2C = (b[9] / 2.0) - 40.0
        if (v1C in -30.0..85.0) out.put("hvacVentF", Math.round((v1C * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        if (v2C in -30.0..85.0) out.put("hvacLegsF", Math.round((v2C * 9.0 / 5.0 + 32.0) * 10.0) / 10.0)
        return if (out.length() > 0) out else null
    }

    fun decodeFuelRailGaugePsi(raw: String): Double? =
        findPidBytes(raw, "41", "23", 2)?.let { ((it[0] * 256) + it[1]) * 10.0 * 0.145038 }

    fun decodeO2Lambda24(raw: String): Double? =
        findPidBytes(raw, "41", "24", 2)?.let { ((it[0] * 256) + it[1]) * 2.0 / 65536.0 }

    private fun extractBits(bytes: IntArray, bix: Int, length: Int, signed: Boolean = false): Int? {
        if (bix < 0 || length <= 0 || (bix + length) > bytes.size * 8) return null
        var v = 0
        for (k in 0 until length) {
            val pos = bix + k
            val bit = (bytes[pos / 8] shr (7 - (pos % 8))) and 1
            v = (v shl 1) or bit
        }
        if (signed && (v and (1 shl (length - 1))) != 0) {
            v -= (1 shl length)
        }
        return v
    }

    // Verified 2017+ Honda CR-V (5th gen RW1/RW2/RW5/RW6) & 29-bit Honda CAN UDS decoders (OBDb)
    fun decodeHondaCrvUds(cmd: String, raw: String): JSONObject? {
        val c = cmd.uppercase()
        if (!c.startsWith("22") || c.length != 6) return null
        val respPrefix = "62" + c.substring(2)
        val b = extractPayloadBytes(raw, respPrefix) ?: return null
        val o = JSONObject()
        o.put("cmd", c)
        o.put("byteCount", b.size)
        when (c) {
            "222610" -> {
                val gen = extractBits(b, 184, 8)?.let { Math.round((it * 100.0 / 255.0) * 10.0) / 10.0 }
                val ac = extractBits(b, 262, 1)
                if (gen != null) o.put("generatorPct", gen)
                if (ac != null) o.put("acClutchOn", ac == 1)
                o.put("summary", "Alt ${gen ?: "--"}% • A/C ${if (ac == 1) "ON" else "OFF"}")
            }
            "222612" -> {
                val psw = extractBits(b, 174, 1)
                val sol = extractBits(b, 175, 1)
                if (psw != null) o.put("vtecPressureSw", psw == 1)
                if (sol != null) o.put("vtecSolenoid", sol == 1)
                o.put("summary", "VTEC Sol ${if (sol == 1) "ON" else "OFF"} • PSW ${if (psw == 1) "ON" else "OFF"}")
            }
            "222660" -> {
                val odoKm = extractBits(b, 344, 24)
                val runS = extractBits(b, 368, 16)
                if (odoKm != null && odoKm in 1..2000000) {
                    val odoMi = Math.round(odoKm * 0.621371 * 10.0) / 10.0
                    o.put("odometerKm", odoKm)
                    o.put("odometerMi", odoMi)
                }
                if (runS != null) o.put("runtimeSec", runS)
                o.put("summary", "Odo ${o.optDouble("odometerMi", -1.0).let { if (it > 0) "$it mi" else "--" }} • Run ${runS ?: "--"}s")
            }
            "222662" -> {
                val kc = extractBits(b, 80, 8)?.let { Math.round((it * 2.0 / 255.0) * 100.0) / 100.0 }
                val vtc = extractBits(b, 224, 8)?.let { Math.round((it * 100.0 / 255.0) * 10.0) / 10.0 }
                if (kc != null) o.put("knockControl", kc)
                if (vtc != null) o.put("vtcDutyPct", vtc)
                o.put("summary", "Knock ${kc ?: "--"} • VTC ${vtc ?: "--"}%")
            }
            "222663" -> {
                val m1 = extractBits(b, 272, 16) ?: 0
                val m2 = extractBits(b, 288, 16) ?: 0
                val m3 = extractBits(b, 304, 16) ?: 0
                val m4 = extractBits(b, 320, 16) ?: 0
                val tot = m1 + m2 + m3 + m4
                o.put("cyl1", m1); o.put("cyl2", m2); o.put("cyl3", m3); o.put("cyl4", m4); o.put("total", tot)
                o.put("summary", "Misfires C1:$m1 C2:$m2 C3:$m3 C4:$m4 (Tot $tot)")
            }
            "223083" -> {
                val tC = extractBits(b, 112, 8)?.let { it - 40 }
                if (tC != null && tC in -35..200) {
                    val tF = Math.round(((tC * 9.0 / 5.0) + 32.0) * 10.0) / 10.0
                    o.put("atfTempF", tF)
                    o.put("summary", "CVT Fluid $tF°F")
                } else return null
            }
            "223086" -> {
                val g = extractBits(b, 160, 8) ?: return null
                val label = when (g) {
                    0 -> "P"; 14 -> "N"; 15 -> "R"
                    in 1..9 -> "D$g"
                    else -> "G$g"
                }
                o.put("engagedGear", label)
                o.put("shifterPos", label)
                o.put("summary", "Gear $label")
            }
            "224005" -> {
                val rawBar = extractBits(b, 56, 16) ?: return null
                val bar = (rawBar - 25).coerceIn(0, 200)
                o.put("brakeBar", bar)
                o.put("summary", "Brake Pressure $bar bar")
            }
            "227022" -> {
                val odoMi = extractBits(b, 48, 24)
                if (odoMi != null && odoMi in 1..999999) {
                    o.put("odometerMi", odoMi.toDouble())
                    o.put("summary", "Cluster Odo $odoMi mi")
                } else return null
            }
            "227028" -> {
                val aatF = extractBits(b, 132, 12, signed = true)
                if (aatF != null && aatF in -40..140) {
                    o.put("ambientF", aatF.toDouble())
                    o.put("summary", "Outside Temp $aatF°F")
                } else return null
            }
            "227029" -> {
                val rawL = extractBits(b, 96, 16) ?: return null
                val liters = Math.round((rawL / 100.0) * 100.0) / 100.0
                if (liters in 0.0..80.0) {
                    val gal = Math.round((liters * 0.264172) * 100.0) / 100.0
                    o.put("fuelLiters", liters)
                    o.put("fuelGal", gal)
                    o.put("summary", "Fuel $gal gal ($liters L)")
                } else return null
            }
            else -> return null
        }
        return o
    }


    // SAE J1979 extended PIDs used by 2017+ Honda CR-V & newer ECUs when 0105/010F/0110 are omitted
    fun decodeMaf66Gs(raw: String): Double? =
        findPidBytes(raw, "41", "66", 3)?.let {
            if ((it[0] and 0x01) != 0) ((it[1] * 256) + it[2]) / 32.0 else null
        }

    fun decodeCoolant67F(raw: String): Double? =
        findPidBytes(raw, "41", "67", 2)?.let {
            if ((it[0] and 0x01) != 0) ((it[1] - 40) * 9.0 / 5.0) + 32.0 else null
        }

    fun decodeIntake68F(raw: String): Double? =
        findPidBytes(raw, "41", "68", 2)?.let {
            if ((it[0] and 0x01) != 0) ((it[1] - 40) * 9.0 / 5.0) + 32.0 else null
        }

    fun decodeMilDistanceMi(raw: String): Double? =
        findPidBytes(raw, "41", "21", 2)?.let { Math.round(((it[0] * 256) + it[1]) * 0.621371 * 10.0) / 10.0 }

}
