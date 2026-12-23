package com.github.projectstats

import com.github.projectstats.Palette.SERIES
import com.intellij.ui.Gray
import com.intellij.ui.JBColor
import java.awt.Color
import java.util.*

/**
 * Single source of truth for chart/table colors so the same name gets the same color in the
 * treemap, the table swatches, the history chart and its legend.
 *
 * Hues are muted, mid-saturation pairs that stay readable on both New UI Dark and Light themes.
 * Green/amber/red are intentionally absent from [SERIES] — they are reserved for coverage, see [coverageColor].
 */
object Palette {
    private val SERIES: List<JBColor> = listOf(
        JBColor(0x4F8FD6, 0x5B9BD5), // blue
        JBColor(0x8E6BC9, 0x9777D1), // purple
        JBColor(0x2FA3A3, 0x3BB0B0), // teal
        JBColor(0xD0689A, 0xD9729F), // pink
        JBColor(0x6C7FD8, 0x7A8CE0), // indigo
        JBColor(0x3DA5C9, 0x4BB1D3), // cyan
        JBColor(0xB06FD0, 0xBA7CD8), // orchid
        JBColor(0x5E9E6E, 0x6AAE7A), // sage
        JBColor(0xC98A5B, 0xD3966A), // clay
        JBColor(0x7C8794, 0x8995A3), // slate
        JBColor(0x9AA640, 0xA6B24C), // olive
        JBColor(0xCC6F6F, 0xD67B7B), // rose
    )

    val GOOD = JBColor(0x4CAF50, 0x59B65E)
    val WARN = JBColor(0xE0A030, 0xE6AC3D)
    val BAD = JBColor(0xD9534F, 0xE0605C)
    val MUTED = JBColor(0x9AA0A6, 0x6F737A)

    /** Stable color for an arbitrary key. */
    fun forKey(key: String): Color {
        val h = key.hashCode().toLong() and 0xFFFFFFFFL
        return SERIES[(h % SERIES.size).toInt()]
    }

    /** Diverging red → amber → green scale for a coverage fraction in [0,1]. */
    fun coverage(fraction: Double?): Color {
        if (fraction == null) return MUTED
        val f = fraction.coerceIn(0.0, 1.0)
        return if (f < 0.5) blend(BAD, WARN, f / 0.5) else blend(WARN, GOOD, (f - 0.5) / 0.5)
    }

    private fun blend(a: Color, b: Color, t: Double): Color {
        fun mix(x: Int, y: Int) = (x + (y - x) * t).toInt().coerceIn(0, 255)
        return Color(mix(a.red, b.red), mix(a.green, b.green), mix(a.blue, b.blue))
    }
}

fun hashColor(key: String): Color = Palette.forKey(key)

fun contrastingText(bg: Color): Color {
    val luminance = (0.299 * bg.red + 0.587 * bg.green + 0.114 * bg.blue) / 255.0
    return if (luminance > 0.6) Gray._30 else Gray._240
}

fun humanBytes(b: Long): String {
    if (b < 1024) return "$b B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var v = b.toDouble() / 1024
    var i = 0
    while (v >= 1024 && i < units.lastIndex) {
        v /= 1024; i++
    }
    return String.format(Locale.US, "%.1f %s", v, units[i])
}

fun format(metric: Metric, value: Long): String = when (metric) {
    Metric.SIZE -> humanBytes(value)
    Metric.LOC, Metric.NON_BLANK_LOC, Metric.CODE_LOC,
    Metric.COVERED_LOC, Metric.UNCOVERED_LOC -> "%,d lines".format(value)

    Metric.COMPLEXITY -> "%,d".format(value)
    Metric.FILE_COUNT -> "%,d files".format(value)
    Metric.COMMIT_COUNT -> "%,d commits".format(value)
}

fun compactCount(value: Long): String {
    val abs = kotlin.math.abs(value.toDouble())
    if (abs < 1000.0) return value.toString()
    val units = arrayOf("K", "M", "B", "T")
    var scaled = abs / 1000.0
    var unitIndex = 0
    while (scaled >= 1000.0 && unitIndex < units.lastIndex) {
        scaled /= 1000.0
        unitIndex++
    }
    val prefix = if (value < 0) "-" else ""
    return prefix + String.format(Locale.US, "%.1f%s", scaled, units[unitIndex])
}

/** Rounds a chart maximum up to a "nice" tick step (1/2/5 × 10^n) and returns the step. */
fun niceStep(range: Long, targetTicks: Int = 4): Long {
    if (range <= 0) return 1
    val raw = range.toDouble() / targetTicks
    val pow = Math.pow(10.0, Math.floor(Math.log10(raw)))
    val f = raw / pow
    val nice = when {
        f <= 1.0 -> 1.0
        f <= 2.0 -> 2.0
        f <= 5.0 -> 5.0
        else -> 10.0
    }
    return (nice * pow).toLong().coerceAtLeast(1)
}
