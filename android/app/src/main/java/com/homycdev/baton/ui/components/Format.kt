package com.homycdev.baton.ui.components

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** "now", "42s", "5m", "3h", "Tue", "Mar 4" — compact relative time for lists. */
fun relativeTime(epochMs: Long, now: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0) return ""
    val d = abs(now - epochMs)
    val s = d / 1000
    return when {
        s < 10 -> "now"
        s < 60 -> "${s}s"
        s < 3600 -> "${s / 60}m"
        s < 86_400 -> "${s / 3600}h"
        s < 6 * 86_400 -> SimpleDateFormat("EEE", Locale.getDefault()).format(Date(epochMs))
        sameYear(epochMs, now) -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(epochMs))
        else -> SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(epochMs))
    }
}

/** "5 minutes ago"-style phrase for accessibility and detail rows. */
fun relativeTimeLong(epochMs: Long, now: Long = System.currentTimeMillis()): String {
    if (epochMs <= 0) return ""
    val s = abs(now - epochMs) / 1000
    return when {
        s < 10 -> "just now"
        s < 60 -> "$s seconds ago"
        s < 120 -> "a minute ago"
        s < 3600 -> "${s / 60} minutes ago"
        s < 7200 -> "an hour ago"
        s < 86_400 -> "${s / 3600} hours ago"
        s < 172_800 -> "yesterday"
        else -> "${s / 86_400} days ago"
    }
}

/** Running timer: "12s", "4m 05s", "1h 02m". */
fun formatDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return when {
        h > 0 -> "${h}h %02dm".format(m)
        m > 0 -> "${m}m %02ds".format(s)
        else -> "${s}s"
    }
}

/** Clock time for transcript headers: "14:07". */
fun clockTime(epochMs: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMs))

/** "/Users/me/code/baton" → "~/code/baton" (best effort; the phone doesn't know the home dir). */
fun shortPath(path: String): String {
    val m = Regex("^(/Users/[^/]+|/home/[^/]+|[A-Za-z]:\\\\Users\\\\[^\\\\]+)").find(path)
    return if (m != null) "~" + path.substring(m.value.length) else path
}

/** Compact token count: 950 → "950", 12_400 → "12.4k", 1_200_000 → "1.2M". */
fun compactCount(n: Long): String = when {
    n < 1_000 -> n.toString()
    n < 1_000_000 -> "%.1fk".format(n / 1_000.0).replace(".0k", "k")
    else -> "%.1fM".format(n / 1_000_000.0).replace(".0M", "M")
}

fun plural(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"

private fun sameYear(a: Long, b: Long): Boolean {
    val ca = Calendar.getInstance().apply { timeInMillis = a }
    val cb = Calendar.getInstance().apply { timeInMillis = b }
    return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
}
