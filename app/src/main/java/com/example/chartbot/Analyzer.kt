package com.example.chartbot

import kotlin.math.abs
import kotlin.math.sqrt

data class Signal(val direction: String, val strength: Int, val reasons: List<String>)

object Analyzer {

    private fun ema(v: List<Float>, n: Int): List<Float> {
        val k = 2f / (n + 1)
        val out = ArrayList<Float>(v.size)
        var e = v[0]
        for (x in v) { e = x * k + e * (1 - k); out.add(e) }
        return out
    }

    private fun rsi(c: List<Float>, n: Int): Float {
        var gain = 0f; var loss = 0f
        for (i in c.size - n until c.size) {
            val d = c[i] - c[i - 1]
            if (d > 0) gain += d else loss -= d
        }
        if (loss == 0f) return 100f
        val rs = (gain / n) / (loss / n)
        return 100f - 100f / (1 + rs)
    }

    /** Needs ~12+ candles visible. Zoom the chart out a bit so 25-40 candles fit. */
    fun analyze(c: List<Candle>): Signal? {
        if (c.size < 12) return null
        val closes = c.map { it.close }
        var vote = 0
        val why = ArrayList<String>()

        // 1) EMA trend
        val e5 = ema(closes, 5).last(); val e10 = ema(closes, 10).last()
        if (e5 > e10) { vote++; why += "EMA5 > EMA10" } else { vote--; why += "EMA5 < EMA10" }

        // 2) RSI(7) extremes (mean-reversion)
        val r = rsi(closes, 7)
        if (r > 70) { vote--; why += "RSI ${r.toInt()} overbought" }
        else if (r < 30) { vote++; why += "RSI ${r.toInt()} oversold" }

        // 3) Bollinger(20, 2)
        val win = closes.takeLast(minOf(20, closes.size))
        val mean = win.average().toFloat()
        val sd = sqrt(win.map { (it - mean) * (it - mean) }.average()).toFloat()
        val last = closes.last()
        if (last > mean + 2 * sd) { vote--; why += "Above upper band" }
        else if (last < mean - 2 * sd) { vote++; why += "Below lower band" }

        // 4) Engulfing on the last two candles
        val a = c[c.size - 2]; val b = c.last()
        val aBody = abs(a.close - a.open); val bBody = abs(b.close - b.open)
        if (bBody > aBody) {
            if (b.close > b.open && a.close < a.open && b.close >= a.open) { vote++; why += "Bullish engulfing" }
            if (b.close < b.open && a.close > a.open && b.close <= a.open) { vote--; why += "Bearish engulfing" }
        }

        // 5) 3-candle momentum
        val m = closes.takeLast(4)
        if (m[3] > m[2] && m[2] > m[1] && m[1] > m[0]) { vote++; why += "3-candle rise" }
        if (m[3] < m[2] && m[2] < m[1] && m[1] < m[0]) { vote--; why += "3-candle fall" }

        val dir = when { vote > 0 -> "UP"; vote < 0 -> "DOWN"; else -> "NEUTRAL" }
        return Signal(dir, abs(vote) * 100 / 5, why)
    }
}
