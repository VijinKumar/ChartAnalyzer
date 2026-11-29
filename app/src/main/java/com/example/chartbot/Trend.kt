package com.example.chartbot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Market trend from the candles on screen. A signal is only allowed when it points WITH the trend.
 * Three votes (each +1 up / -1 down / 0 unclear), all measured in "average candle ranges" so the chart scale does not matter:
 *   1) drift of a straight line through the last <=20 closes
 *   2) EMA(5) against EMA(13)
 *   3) average of the last 5 closes against the 5 before them
 * Trend = UP when the votes add up to +2 or more, DOWN at -2 or less, otherwise SIDEWAYS.
 */
object Trend {

    class Result(val dir: Int, val votes: Int, val detail: String) {
        val label: String get() = when {
            dir > 0 -> if (votes >= 3) "UP ▲ strong" else "UP ▲"
            dir < 0 -> if (votes <= -3) "DOWN ▼ strong" else "DOWN ▼"
            else -> "SIDEWAYS ■"
        }
    }

    private fun ema(v: List<Float>, n: Int): Float {
        val k = 2f / (n + 1)
        var e = v[0]
        for (x in v) e = x * k + e * (1 - k)
        return e
    }

    fun analyze(c: List<Candle>): Result {
        val n = c.size
        if (n < 10) return Result(0, 0, "not enough candles to judge the trend")
        val m = min(n, 20)
        val w = c.takeLast(m)
        val closes = c.map { it.close }
        val avgRange = max(1f, w.map { it.high - it.low }.average().toFloat())

        // 1) straight-line drift over the window
        val y = w.map { it.close }
        val mx = (m - 1) / 2f
        val my = y.average().toFloat()
        var sxy = 0f; var sxx = 0f
        for (i in 0 until m) { sxy += (i - mx) * (y[i] - my); sxx += (i - mx) * (i - mx) }
        val drift = (if (sxx > 0f) sxy / sxx else 0f) * (m - 1) / avgRange
        val v1 = if (drift >= 1.5f) 1 else if (drift <= -1.5f) -1 else 0

        // 2) EMA 5 vs EMA 13
        val ed = (ema(closes, 5) - ema(closes, 13)) / avgRange
        val v2 = if (ed >= 0.25f) 1 else if (ed <= -0.25f) -1 else 0

        // 3) last 5 closes vs the 5 before
        val recent = closes.takeLast(5).average().toFloat()
        val prev = closes.dropLast(5).takeLast(5).average().toFloat()
        val md = (recent - prev) / avgRange
        val v3 = if (md >= 0.5f) 1 else if (md <= -0.5f) -1 else 0

        val sum = v1 + v2 + v3
        val dir = if (sum >= 2) 1 else if (sum <= -2) -1 else 0
        val d = "drift %.1f, EMA %.1f, momentum %.1f (candle ranges)".format(drift, ed, md)
        return Result(dir, sum, d)
    }

    /** Lets a CWRV signal through only if it agrees with the trend. */
    fun filter(raw: Signal?, t: Result): Signal? {
        if (raw == null || raw.direction == "NEUTRAL") return raw
        val want = if (raw.direction == "UP") 1 else -1
        return when {
            t.dir == 0 ->
                Signal("NEUTRAL", 0, listOf("Skipped: CWRV says ${raw.direction}, but the market is sideways (no clear trend)."))
            t.dir != want ->
                Signal("NEUTRAL", 0, listOf("Skipped: CWRV says ${raw.direction}, but the trend is ${if (t.dir > 0) "UP" else "DOWN"} (against the trend)."))
            else -> Signal(raw.direction, raw.strength, raw.reasons + "with the ${t.label} trend")
        }
    }
}
