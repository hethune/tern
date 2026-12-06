package dev.surgebridge.app

import java.text.NumberFormat

private val trafficUnits = arrayOf("B", "KB", "MB", "GB", "TB", "PB", "EB")

/** Decimal byte units, shared by the traffic summary and the system notification. */
internal fun formatTrafficBytes(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    var value = bytes.toDouble()
    var unit = 0
    while (value >= 999.5 && unit < trafficUnits.lastIndex) {
        value /= 1000
        unit++
    }
    val format = NumberFormat.getNumberInstance().apply {
        isGroupingUsed = false
        maximumFractionDigits = if (value >= 100) 0 else 1
    }
    return format.format(value) + " " + trafficUnits[unit]
}
