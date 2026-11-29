package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the Volume indicator (solid or pale red/green bars in a strip under the candles) and returns one bar
 * height (pixels) per candle, or null when no bar is found under that candle.
 * Turn the Volume indicator on in the trading app.
 */
object VolumeExtractor {

    private const val FALLBACK_BOTTOM = 0.68f

    /** The volume strip: [baseline] = y where the bars start, [barsTop] = top of the tallest bar. */
    class Pane(val baseline: Int, val barsTop: Int, val scanBottom: Int, val band: Int)

    private fun isVol(p: Int, hsv: FloatArray): Boolean {
        Color.colorToHSV(p, hsv)
        val h = hsv[0]; val s = hsv[1]; val v = hsv[2]
        if (s < 0.10f || v < 0.20f) return false
        return h in 80f..170f || h <= 20f || h >= 340f      // green or red, pale or solid
    }

    /** One column: first coloured pixel found going up from the bottom, then the run of colour above it -> (bottom y, height). */
    private fun column(bmp: Bitmap, x: Int, top: Int, bottom: Int, band: Int, hsv: FloatArray): Pair<Int, Int>? {
        if (x < 0 || x >= bmp.width) return null
        var y = bottom
        val lim = bottom - band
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

    /** Locates the volume strip just above the time-axis labels. Null if there is none on screen. */
    fun findPane(bmp: Bitmap, axisTop: Int?): Pane? {
        val r = CandleExtractor.region(bmp)
        val bottom = (axisTop?.minus(3) ?: (bmp.height * FALLBACK_BOTTOM).toInt())
            .coerceIn(r.top + 40, bmp.height - 1)
        val band = max(90, (bmp.height * 0.05f).toInt())
        val hsv = FloatArray(3)
        val runs = ArrayList<Pair<Int, Int>>()
        var cols = 0
        for (x in r.left until r.right step 2) {
            cols++
            val q = column(bmp, x, r.top, bottom, band, hsv)
            if (q != null && q.second >= 4) runs.add(q)
        }
        if (runs.size < cols * 0.15f) return null
        val base = runs.map { it.first }.sorted()[runs.size / 2]
        val tops = runs.filter { abs(it.first - base) <= 6 }.map { it.first - it.second + 1 }.sorted()
        if (tops.isEmpty()) return null
        return Pane(base, tops[(tops.size * 0.02f).toInt()], bottom, band)
    }

    /** Candle area: the normal region, cut off above the volume strip so volume bars are not read as candles. */
    fun candleRegion(bmp: Bitmap, pane: Pane?): Rect {
        val r = CandleExtractor.region(bmp)
        if (pane == null) return r
        val b = min(r.bottom, pane.barsTop - 12)
        return if (b > r.top + 80) Rect(r.left, r.top, r.right, b) else r
    }

    fun extract(bmp: Bitmap, candles: List<Candle>, pane: Pane?): List<Float?> {
        if (pane == null || candles.isEmpty()) return candles.map { null }
        val top = CandleExtractor.region(bmp).top
        val hsv = FloatArray(3)
        return candles.map { c ->
            val cx = c.x.toInt()
            val best = (-1..1).mapNotNull { column(bmp, cx + it, top, pane.scanBottom, pane.band, hsv) }
                .maxByOrNull { it.second }
            if (best != null && abs(best.first - pane.baseline) <= 8 && best.second >= 3) best.second.toFloat() else null
        }
    }
}
