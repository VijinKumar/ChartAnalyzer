package com.example.chartbot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The strategies the STRATEGY LAB scores. Each one looks at the candles (oldest -> newest, the last one is the
 * newest) and may call the NEXT candle UP or DOWN. "Follow last" and "Fade last" are CONTROLS: if the broker's
 * price feed has any simple bias, one of them shows it.
 */
object Strategies {

    class Strat(val name: String, val minCandles: Int, val run: (List<Candle>, List<Float?>) -> Signal?)

    /** raw = the strategy's own call, trended = the same call after the trend filter (null if blocked). */
    class LiveSig(val name: String, val raw: Signal?, val trended: Signal?)

    fun dirOf(s: Signal?): Int = when (s?.direction) { "UP" -> 1; "DOWN" -> -1; else -> 0 }
    private fun norm(s: Signal?): Signal? = if (dirOf(s) == 0) null else s

    private fun ema(v: List<Float>, n: Int): Float {
        val k = 2f / (n + 1)
        var e = v[0]
        for (x in v) e = x * k + e * (1 - k)
        return e
    }

    private fun avgRange(c: List<Candle>, n: Int = 14) =
        max(1f, c.takeLast(n).map { it.high - it.low }.average().toFloat())

    private fun call(dir: Int, why: String) = Signal(if (dir > 0) "UP" else "DOWN", 0, listOf(why))

    /** With-trend entry after a one-candle dip that did not break the trend. */
    private fun pullback(c: List<Candle>): Signal? {
        val t = Trend.analyze(c)
        if (t.dir == 0) return null
        val last = c.last()
        val e13 = ema(c.map { it.close }, 13)
        val ar = avgRange(c)
        val red = last.close < last.open - 1f
        val green = last.close > last.open + 1f
        return when {
            t.dir > 0 && red && last.close >= e13 - 0.2f * ar -> call(1, "Pullback in an uptrend")
            t.dir < 0 && green && last.close <= e13 + 0.2f * ar -> call(-1, "Pullback in a downtrend")
            else -> null
        }
    }

    private fun rsi(c: List<Float>, n: Int): Float {
        var gain = 0f; var loss = 0f
        for (i in c.size - n until c.size) { val d = c[i] - c[i - 1]; if (d > 0) gain += d else loss -= d }
        if (loss == 0f) return 100f
        return 100f - 100f / (1 + gain / loss)
    }

    /** Counter-trend: close outside the Bollinger band AND RSI(7) extreme. */
    private fun rsiBb(c: List<Candle>): Signal? {
        val closes = c.map { it.close }
        val w = closes.takeLast(20)
        val mean = w.average().toFloat()
        val sd = sqrt(w.map { (it - mean) * (it - mean) }.average()).toFloat()
        val last = closes.last()
        val r = rsi(closes, 7)
        return when {
            last > mean + 2 * sd && r > 75 -> call(-1, "Above the upper band, RSI ${r.toInt()}")
            last < mean - 2 * sd && r < 25 -> call(1, "Below the lower band, RSI ${r.toInt()}")
            else -> null
        }
    }

    /** Engulfing candle at a recent low / high (simple support / resistance). */
    private fun engulf(c: List<Candle>): Signal? {
        val a = c[c.size - 2]; val b = c.last()
        val aBody = abs(a.close - a.open); val bBody = abs(b.close - b.open)
        if (bBody <= aBody) return null
        val ar = avgRange(c)
        val w = c.takeLast(15)
        val lo = w.minOf { it.low }; val hi = w.maxOf { it.high }
        val bull = a.close < a.open && b.close > b.open && b.close >= a.open && b.open <= a.close
        val bear = a.close > a.open && b.close < b.open && b.close <= a.open && b.open >= a.close
        return when {
            bull && b.low <= lo + 0.3f * ar -> call(1, "Bullish engulfing at support")
            bear && b.high >= hi - 0.3f * ar -> call(-1, "Bearish engulfing at resistance")
            else -> null
        }
    }

    private fun lastColor(c: List<Candle>): Int {
        val l = c.last()
        return if (l.close - l.open > 1f) 1 else if (l.open - l.close > 1f) -1 else 0
    }

    val all: List<Strat> = listOf(
        Strat("CWRV", 5) { c, v -> Cwrv.analyze(c, v) },
        Strat("Pullback", 14) { c, _ -> pullback(c) },
        Strat("RSI+BB", 21) { c, _ -> rsiBb(c) },
        Strat("Engulf S/R", 16) { c, _ -> engulf(c) },
        Strat("Follow last", 2) { c, _ -> lastColor(c).let { if (it == 0) null else call(it, "Same colour as the last candle") } },
        Strat("Fade last", 2) { c, _ -> lastColor(c).let { if (it == 0) null else call(-it, "Opposite of the last candle") } }
    )

    /** What every strategy says right now about the NEXT candle. */
    fun live(c: List<Candle>, v: List<Float?>): List<LiveSig> {
        val trend = Trend.analyze(c)
        return all.filter { c.size >= it.minCandles }.map { s ->
            val raw = norm(s.run(c, v))
            LiveSig(s.name, raw, if (raw == null) null else norm(Trend.filter(raw, trend)))
        }
    }

    fun trendOnly(raw: Signal, t: Trend.Result): Signal? = norm(Trend.filter(raw, t))
}
