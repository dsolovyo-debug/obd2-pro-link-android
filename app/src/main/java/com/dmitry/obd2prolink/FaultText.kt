package com.dmitry.obd2prolink

/**
 * Plain-English names and urgency for trouble codes, for the phone notification and the
 * Android Auto alert. Mirrors the in-app list in index.html (UX layer). Claude 2026-12-07.
 * sev: 0 = safe to drive, 1 = OK to drive, fix soon, 2 = get it checked soon.
 */
object FaultText {
    private val KNOWN = mapOf(
        "P0171" to ("Engine running lean" to 1), "P0174" to ("Engine running lean, bank 2" to 1),
        "P0172" to ("Engine running rich" to 1), "P0300" to ("Random engine misfires" to 2),
        "P0301" to ("Cylinder 1 misfire" to 2), "P0302" to ("Cylinder 2 misfire" to 2),
        "P0303" to ("Cylinder 3 misfire" to 2), "P0304" to ("Cylinder 4 misfire" to 2),
        "P0217" to ("Engine overheating" to 2), "P0520" to ("Oil pressure sensor" to 2),
        "P0521" to ("Oil pressure out of range" to 2), "P0335" to ("Crankshaft position sensor" to 2),
        "P0420" to ("Catalytic converter not working well" to 0), "P0430" to ("Catalytic converter not working well" to 0),
        "P0442" to ("Small fuel vapor leak" to 0), "P0455" to ("Large fuel vapor leak" to 0),
        "P0456" to ("Very small fuel vapor leak" to 0), "P0128" to ("Engine warms up too slowly" to 0),
        "P0562" to ("Low system voltage" to 1), "P0700" to ("Transmission reported a fault" to 1),
        "P0A80" to ("Hybrid battery pack needs attention" to 1), "P0AA6" to ("Hybrid high-voltage isolation fault" to 2),
        "U0100" to ("Lost contact with the engine computer" to 2), "P0606" to ("Engine computer internal fault" to 2)
    )

    fun title(code: String): String = KNOWN[code.uppercase()]?.first ?: category(code).first

    fun severity(code: String): Int = KNOWN[code.uppercase()]?.second ?: category(code).second

    fun verdict(sev: Int): String = when (sev) {
        2 -> "Get it checked soon"
        1 -> "OK to drive, fix soon"
        else -> "Safe to drive"
    }

    private fun category(code: String): Pair<String, Int> {
        val c = code.uppercase()
        if (c.length < 5) return "Trouble code $c" to 1
        return when (c[0]) {
            'B' -> "Body system fault" to (if (c.startsWith("B00")) 1 else 0)
            'C' -> "Brake, ABS or steering fault" to 1
            'U' -> "Module communication fault" to 1
            else -> when (c[2]) {
                '3' -> "Engine misfire or ignition fault" to 2
                '4' -> "Emissions system fault" to 0
                '7', '8', '9' -> "Transmission fault" to 1
                'A' -> "Hybrid system fault" to 1
                else -> "Engine fault" to 1
            }
        }
    }
}
