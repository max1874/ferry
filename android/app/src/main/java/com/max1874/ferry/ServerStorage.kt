package com.max1874.ferry

import kotlin.math.roundToInt

/** A volume measurement from the joined server, never the Android device's own disk. */
data class ServerStorage(val availableBytes: Long, val totalBytes: Long) {
    init { require(totalBytes > 0 && availableBytes in 0..totalBytes) { "Invalid server storage measurement" } }

    val usedPercent: Double get() = (totalBytes - availableBytes) * 100.0 / totalBytes
}

private data class Stop(val percent: Int, val r: Int, val g: Int, val b: Int)
private val stops = listOf(
    Stop(50, 33, 119, 222), Stop(60, 166, 104, 196), Stop(68, 220, 168, 54),
    Stop(74, 224, 174, 36), Stop(80, 223, 170, 17), Stop(95, 220, 64, 81),
)

/** Interpolate the RGB channels themselves (not hue or Compose's color-space lerp). */
internal fun storageArgb(usedPercent: Double): Int {
    val percent = usedPercent.coerceIn(50.0, 95.0)
    val hi = stops.indexOfFirst { percent <= it.percent }.coerceAtLeast(1)
    val a = stops[hi - 1]; val b = stops[hi]
    val t = (percent - a.percent) / (b.percent - a.percent)
    fun mix(x: Int, y: Int) = (x + (y - x) * t).roundToInt()
    return (0xff shl 24) or (mix(a.r, b.r) shl 16) or (mix(a.g, b.g) shl 8) or mix(a.b, b.b)
}
