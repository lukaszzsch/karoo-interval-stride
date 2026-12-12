package com.daviddokakis.karoointerval

/** 168 -> "2:48", 4068 -> "1:07:48". */
fun formatClock(totalSec: Int): String {
    val s = totalSec.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

/** 300 -> "5m", 90 -> "1m30s", 45 -> "45s", 4500 -> "1h15m". */
fun formatDuration(totalSec: Int): String {
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return buildString {
        if (h > 0) append("${h}h")
        if (m > 0) append("${m}m")
        if (s > 0 && h == 0) append("${s}s")
        if (isEmpty()) append("0s")
    }
}

/**
 * A clock of an hour or more split for drawing (from KarooCockpit): "1:07:48" -> ("1:07", ":48"),
 * the hours and minutes big and the seconds small, so the clock fits a narrow space at a bigger
 * size. Null for a clock under an hour (or anything else), which is drawn as it is.
 */
fun splitLongClock(text: String): Pair<String, String>? {
    val m = Regex("""^(.*\d+:\d{2})(:\d{2})$""").find(text) ?: return null
    if (m.groupValues[1].count { it == ':' } != 1) return null
    return m.groupValues[1] to m.groupValues[2]
}

/** How big the seconds of [splitLongClock] are drawn, against the rest. */
const val CLOCK_SECONDS_SCALE = 0.55f
