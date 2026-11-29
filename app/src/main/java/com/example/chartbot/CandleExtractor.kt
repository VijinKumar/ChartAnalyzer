package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect

data class Candle(val open: Float, val high: Float, val low: Float, val close: Float, val x: Float = 0f)

/** Where the candles are on screen, as fractions of the screenshot. TUNE THESE for your phone/app layout. */
object Config {
    const val LEFT = 0.02f
    const val TOP = 0.17f
    const val RIGHT = 0.80f   // stop before the price axis labels
    const val BOTTOM = 0.60f  // stop before the trade list / time axis
}

object CandleExtractor {

    private const val NONE = 0
    private const val GREEN = 1
    private const val RED = -1

    private fun classify(p: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(p, hsv)
        val h = hsv[0]; val s = hsv[1]; val v = hsv[2]
        if (s < 0.55f || v < 0.50f) return NONE   // faded "ghost" candles and background are skipped (dark-green candles are ~63 % bright)
        return when {
            h in 95f..160f -> GREEN
            h <= 18f || h >= 345f -> RED
            else -> NONE
        }
    }

    fun region(bmp: Bitmap) = Rect(
        (bmp.width * Config.LEFT).toInt(), (bmp.height * Config.TOP).toInt(),
        (bmp.width * Config.RIGHT).toInt(), (bmp.height * Config.BOTTOM).toInt()
    )

    fun extract(bmp: Bitmap, r: Rect = region(bmp)): List<Candle> {
        val w = r.width(); val h = r.height()
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, r.left, r.top, w, h)

        val mask = IntArray(w * h)
        val colClass = IntArray(w)
        for (x in 0 until w) {
            var g = 0; var rd = 0
            for (y in 0 until h) {
                val c = classify(px[y * w + x])
                mask[y * w + x] = c
                if (c == GREEN) g++ else if (c == RED) rd++
            }
            colClass[x] = when {
                g >= 3 && g >= rd -> GREEN
                rd >= 3 -> RED
                else -> NONE
            }
        }

        val out = ArrayList<Candle>()
        var x = 0
        while (x < w) {
            val cls = colClass[x]
            if (cls == NONE) { x++; continue }
            var x1 = x
            while (x1 + 1 < w && colClass[x1 + 1] == cls) x1++
            buildCandle(mask, w, h, x, x1, cls, r.left)?.let { out.add(it) }
            x = x1 + 1
        }
        return out
    }

    private fun buildCandle(mask: IntArray, w: Int, h: Int, x0: Int, x1: Int, cls: Int, xOff: Int): Candle? {
        var top = Int.MAX_VALUE; var bot = -1
        val rowCount = IntArray(h)
        for (x in x0..x1) for (y in 0 until h) {
            if (mask[y * w + x] == cls) {
                if (y < top) top = y
                if (y > bot) bot = y
                rowCount[y]++
            }
        }
        if (bot - top < 2) return null
        val maxW = rowCount.max()
        var bTop = Int.MAX_VALUE; var bBot = -1
        for (y in top..bot) if (rowCount[y] >= maxW * 0.6f && rowCount[y] >= 3) {
            if (y < bTop) bTop = y
            if (y > bBot) bBot = y
        }
        if (bBot < 0) { bTop = (top + bot) / 2; bBot = bTop }   // doji

        // screen y grows downward, so price = -y
        val open = if (cls == GREEN) -bBot else -bTop
        val close = if (cls == GREEN) -bTop else -bBot
        return Candle(open.toFloat(), (-top).toFloat(), (-bot).toFloat(), close.toFloat(), xOff + (x0 + x1) / 2f)
    }
}
