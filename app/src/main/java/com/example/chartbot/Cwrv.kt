package com.example.chartbot

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * CWRV - Candle Wicks Reading with Volume (from the PDF "cwrv-candle-wicks-reading-with-volume").
 *
 * Uses the last three candles c1, c2, c3 (c3 = newest) and their volume bars v1, v2, v3.
 *
 *  Volume trend of the 3 bars:  v1>v2>v3 or v1<v2<v3  = VALIDATION      zig-zag = ANOMALY
 *
 *  Same colour pair (c2, c3):
 *    Rule 1 concept 1/2  wicks on the SAME side (or one-sided)   validation = continue, anomaly = reverse
 *    Rule 1 concept 3    wicks on OPPOSITE sides                 validation = reverse,  anomaly = continue
 *    Rule 3 (length)     otherwise:  small wick + low volume = continue, small wick + high volume = reverse,
 *                                    long wick + high volume = continue, long wick + low volume = reverse
 *  Colour change (c2 and c3 differ):
 *    Rule 1 concept 4    opposite wicks                          validation = continue, anomaly = reverse
 *    Rule 2 / "123"      c1,c2 same colour (weak), c3 opposite and strong:
 *                        high volume on c3 -> c4 has c3's colour, otherwise c1's colour returns
 *                        ("Official 123" when a Marubozu is part of it, else "Unofficial 123")
 */
object Cwrv {

    /**
     * Rule 1 concept 4 (opposite wicks + colour change): in the PDF's page-4 examples "continue" means
     * the colour of the FIRST candle of the pair returns (green+red, validation -> up).
     * Set to false if you read it as "the colour of the last candle continues".
     */
    const val CONTINUE_IS_FIRST_COLOR = true

    private const val TOL = 0.05f          // volume bars closer than 5 % count as equal

    private class F(val c: Candle) {
        val color: Int = when {
            c.close - c.open > 1f -> 1       // green / up
            c.open - c.close > 1f -> -1      // red / down
            else -> 0                        // doji
        }
        val top = max(c.open, c.close)
        val bot = min(c.open, c.close)
        val body = top - bot
        val upper = max(0f, c.high - top)
        val lower = max(0f, bot - c.low)
        val range = max(1f, c.high - c.low)
        val wickFrac = (upper + lower) / range

        /** +1 = the big wick is on top, -1 = on the bottom, 0 = no wick / both wicks alike. */
        val side: Int get() {
            val big = max(upper, lower)
            val small = min(upper, lower)
            if (big < max(3f, 0.12f * range)) return 0
            return if (big >= 1.6f * small + 1f) (if (upper > lower) 1 else -1) else 0
        }
    }

    private fun cmp(a: Float, b: Float): Int {
        val m = max(a, b)
        if (m <= 0f) return 0
        return if (abs(a - b) <= TOL * m) 0 else if (a > b) 1 else -1
    }

    /** +1 validation (steadily rising or falling), -1 anomaly (up-down or down-up), 0 unclear. */
    private fun trend(v1: Float, v2: Float, v3: Float): Int {
        val s1 = cmp(v2, v1)
        val s2 = cmp(v3, v2)
        return when {
            s1 != 0 && s1 == s2 -> 1
            s1 != 0 && s2 != 0 && s1 != s2 -> -1
            else -> 0
        }
    }

    private fun isMarubozu(c: List<Candle>, i: Int): Boolean {
        if (i < 0 || i >= c.size) return false
        val f = F(c[i])
        if (f.color == 0) return false
        if (f.upper + f.lower > 0.07f * f.range) return false
        val prev = (max(0, i - 10) until i).map { abs(c[it].close - c[it].open) }.sorted()
        if (prev.isEmpty()) return true
        return f.body >= 1.4f * prev[prev.size / 2]
    }

    private fun neutral(msg: String) = Signal("NEUTRAL", 0, listOf(msg))
    private fun dirName(d: Int) = if (d > 0) "UP" else "DOWN"
    private fun sideName(s: Int) = if (s > 0) "upper" else "lower"
    private fun sig(d: Int, strength: Int, vararg why: String) = Signal(dirName(d), strength, why.toList())

    fun analyze(c: List<Candle>, v: List<Float?>): Signal? {
        val n = c.size
        if (n < 5) return null
        val v1 = v.getOrNull(n - 3)
        val v2 = v.getOrNull(n - 2)
        val v3 = v.getOrNull(n - 1)
        if (v1 == null || v2 == null || v3 == null)
            return neutral("Volume bars not found. Turn on the Volume indicator on the chart.")

        val p = F(c[n - 3]); val q = F(c[n - 2]); val r = F(c[n - 1])
        if (q.color == 0 || r.color == 0) return neutral("Doji in the last two candles: no CWRV setup.")

        val tr = trend(v1, v2, v3)
        val vt = "volume ${v1.toInt()}, ${v2.toInt()}, ${v3.toInt()}" +
            (if (tr > 0) " = validation" else if (tr < 0) " = anomaly" else " = unclear")

        if (q.color == r.color) {
            val sq = q.side; val sr = r.side
            // ---- Rule 1, concept 1 + 2: same-side wicks ----
            if (sq != 0 && sq == sr && tr != 0) {
                val cont = tr > 0
                return sig(if (cont) r.color else -r.color, 80,
                    "Rule 1: same wicks (${sideName(sq)})", vt, if (cont) "continuation" else "reversal")
            }
            // ---- Rule 1, concept 3: opposite-side wicks ----
            if (sq * sr == -1 && tr != 0) {
                val cont = tr < 0
                return sig(if (cont) r.color else -r.color, 80,
                    "Rule 1: opposite wicks", vt, if (cont) "continuation" else "reversal")
            }
            // ---- Rule 3: length analysis ----
            val hv = cmp(v3, v2)
            if (hv == 0) return neutral("Rule 3: last two volume bars look equal, no signal.")
            val small = r.wickFrac < 0.30f
            val cont = (small && hv < 0) || (!small && hv > 0)
            return sig(if (cont) r.color else -r.color, 60,
                "Rule 3: ${if (small) "small" else "long"} wick, ${if (hv > 0) "high" else "low"} volume",
                if (cont) "continuation" else "reversal")
        }

        // ---------- colour change ----------
        if (q.side * r.side == -1 && tr != 0) {
            val cont = tr > 0
            val first = if (CONTINUE_IS_FIRST_COLOR) q.color else r.color
            return sig(if (cont) first else -first, 75,
                "Rule 1: opposite wicks + colour change", vt, if (cont) "continuation" else "reversal")
        }
        if (p.color == q.color) {
            if (r.body < 1.2f * max(p.body, q.body))
                return neutral("Colour change, but candle 3 is not stronger than candles 1-2 (123 rule).")
            val hv = cmp(v3, v2)
            if (hv == 0) return neutral("123 rule: volume of candle 3 vs 2 unclear, no signal.")
            val official = isMarubozu(c, n - 3) || isMarubozu(c, n - 4)
            return sig(if (hv > 0) r.color else -r.color, if (official) 85 else 70,
                if (official) "Official 123 (Marubozu)" else "Unofficial 123",
                "candle 3 ${if (hv > 0) "high" else "low"} volume",
                if (hv > 0) "candle 3's colour continues" else "candle 1's colour returns")
        }
        return neutral("No CWRV setup in the last three candles.")
    }
}
