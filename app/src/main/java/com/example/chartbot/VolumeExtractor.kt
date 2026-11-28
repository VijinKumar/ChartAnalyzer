package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Reads the volume histogram (the coloured bars along the bottom of the chart) and returns one bar height
 * (pixels) for every candle, or null when no bar is found under that candle.
 * The Volume indicator must be switched on in the trading app.
 */
object VolumeExtractor {

    private const val FALLBACK_BOTTOM = 0.70f

    private fun isVol(p: Int, hsv: FloatArray): Boolean {
        Color.colorToHSV(p, hsv)
        val h = hsv[0]; val s = hsv[1]; val v = hsv[2]
        if (s < 0.10f || v < 0.20f) return false
        return h in 80f..170f || h <= 20f || h >= 340f      // green or red, light or dark
    }

    /** axisTop = top of the chart's time labels (bottom edge of the chart pane), if known. */
    fun extract(bmp: Bitmap, candles: List<Candle>, axisTop: Int?): List<Float?> {
        if (candles.isEmpty()) return emptyList()
        val top = CandleExtractor.region(bmp).top
        val bottom = (axisTop?.minus(3) ?: (bmp.height * FALLBACK_BOTTOM).toInt())
            .coerceIn(top + 40, bmp.height - 1)
        val hsv = FloatArray(3)

        fun scan(x: Int): Pair<Int, Int>? {            // (bottom y, height)
            if (x < 0 || x >= bmp.width) return null
            var y = bottom
            val lim = bottom - 14
            while (y >= lim && !isVol(bmp.getPixel(x, y), hsv)) y--
            if (y < lim) return null
            val bY = y
            var gap = 0
            var yy = y
            while (yy > top) {
                if (isVol(bmp.getPixel(x, yy), hsv)) gap = 0 else { gap++; if (gap > 2) break }
                yy--
            }
            return bY to (bY - (yy + gap) + 1)
        }

        val raw = candles.map { c ->
            val cx = c.x.toInt()
            (-1..1).mapNotNull { scan(cx + it) }.maxByOrNull { it.second }
        }
        val found = raw.filterNotNull()
        if (found.size < candles.size * 0.6f) return candles.map { null }   // no volume histogram on screen
        val med = found.map { it.first }.sorted()[found.size / 2]
        return raw.map { if (it != null && kotlin.math.abs(it.first - med) <= 8 && it.second >= 3) it.second.toFloat() else null }
    }
}
