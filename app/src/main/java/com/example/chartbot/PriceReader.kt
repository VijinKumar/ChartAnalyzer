package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the CURRENT price from the highlighted (blue) price tag on the chart's price axis.
 * Input: the right-hand slice of the screen. Output: price text like "0.19314", or null.
 * Call from a background thread.
 */
object PriceReader {

    private val NUM = Regex("""\d[\d,]*[.,]\d+""")

    fun read(strip: Bitmap): String? {
        val w = strip.width
        val h = strip.height
        val px = IntArray(w * h)
        strip.getPixels(px, 0, w, 0, 0, w, h)

        val hsv = FloatArray(3)
        val blue = BooleanArray(w * h)
        val rowCount = IntArray(h)
        for (y in 0 until h) {
            var c = 0
            for (x in 0 until w) {
                val p = px[y * w + x]
                val b = p and 0xFF
                val r = (p shr 16) and 0xFF
                if (b < 178 || r * 100 > b * 45) continue       // quick reject: not a saturated blue
                Color.colorToHSV(p, hsv)
                if (hsv[0] in 195f..235f && hsv[1] >= 0.55f && hsv[2] >= 0.70f) {
                    blue[y * w + x] = true
                    c++
                }
            }
            rowCount[y] = c
        }

        // tallest band of rows that contain enough blue = the price tag
        val thr = max(25, (w * 0.15f).toInt())
        val minH = max(14, (w * 0.06f).toInt())
        var bestS = -1; var bestE = -1
        var s = -1; var last = -1; var gap = 0
        fun close() {
            if (s >= 0 && last - s + 1 >= minH && (last - s) > (bestE - bestS)) { bestS = s; bestE = last }
            s = -1
        }
        for (y in 0 until h) {
            if (rowCount[y] >= thr) { if (s < 0) s = y; last = y; gap = 0 }
            else if (s >= 0) { gap++; if (gap > 3) close() }
        }
        close()
        if (bestS < 0) return null

        var x0 = w; var x1 = 0
        for (y in bestS..bestE) for (x in 0 until w) if (blue[y * w + x]) { if (x < x0) x0 = x; if (x > x1) x1 = x }
        if (x1 <= x0) return null

        val pad = 3
        val cx0 = max(0, x0 - pad); val cy0 = max(0, bestS - pad)
        val cx1 = min(w, x1 + pad + 1); val cy1 = min(h, bestE + pad + 1)
        val crop = Bitmap.createBitmap(strip, cx0, cy0, cx1 - cx0, cy1 - cy0)
        val big = Bitmap.createScaledBitmap(crop, crop.width * 3, crop.height * 3, true)

        val txt = ScreenReader.readTextSync(big)?.text ?: return null
        return parse(txt)
    }

    private fun parse(raw: String): String? {
        val t = raw.replace("\n", " ").replace(" ", "")
        val m = NUM.find(t) ?: return null
        var v = m.value
        v = if (v.contains('.') && v.contains(',')) v.replace(",", "") else v.replace(',', '.')
        return if (v.toDoubleOrNull() != null) v else null
    }
}
