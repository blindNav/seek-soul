package dev.seeksoul.ui

import java.text.DateFormat
import java.util.Date
import java.util.Locale

fun formatSize(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    return if (i == 0) "$bytes B" else String.format(Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i])
}

fun formatSpeed(bps: Long): String = formatSize(bps) + "/s"

fun formatDuration(sec: Int?): String? = sec?.let {
    if (it >= 3600) String.format(Locale.US, "%d:%02d:%02d", it / 3600, it / 60 % 60, it % 60)
    else String.format(Locale.US, "%d:%02d", it / 60, it % 60)
}

fun formatCount(n: Int): String = String.format(Locale.US, "%,d", n)

/** Time of day in the phone's own format, e.g. "14:32" or "2:32 PM". */
fun formatClock(epochMs: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(epochMs))

fun plural(n: Int, noun: String): String = "${formatCount(n)} $noun" + if (n == 1) "" else "s"
