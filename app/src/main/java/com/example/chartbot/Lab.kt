package com.example.chartbot

import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * STRATEGY LAB: every time the chart is analysed, each strategy is replayed over the candles on screen and scored
 * against the candle that really followed (a trade that opens at the candle open and closes at the candle close).
 * Each candle is counted once per strategy (de-duplicated by its time), so the numbers are honest win rates.
 * A strategy is only trusted ("PROVEN") when its win rate is clearly above the break-even of the current payout.
 */
class Lab(private val file: File?) {

    data class Stat(val wins: Int, val losses: Int, val ties: Int) {
        val n get() = wins + losses
        val rate get() = if (n == 0) 0.0 else wins.toDouble() / n
        val lower get() = wilson(wins, n, Z).first
        val upper get() = wilson(wins, n, Z).second
    }

    class Pick(val signal: Signal?, val strategy: String?, val message: String)

    companion object {
        const val Z = 2.58            // ~99.5 % one-sided: several strategies are tested at once, so be strict
        const val MIN_TRADES = 100

        /** Win rate needed just to break even at this payout (e.g. 76 % -> 56.8 %). */
        fun breakeven(payoutPct: Int) = 1.0 / (1.0 + payoutPct / 100.0)

        fun wilson(w: Int, n: Int, z: Double): Pair<Double, Double> {
            if (n == 0) return 0.0 to 1.0
            val p = w.toDouble() / n
            val z2 = z * z
            val den = 1 + z2 / n
            val centre = (p + z2 / (2 * n)) / den
            val half = z * sqrt(p * (1 - p) / n + z2 / (4.0 * n * n)) / den
            return (centre - half) to (centre + half)
        }
    }

    private val counts = HashMap<String, IntArray>()     // "name|variant|tf" -> [wins, losses, ties]
    private val seen = HashSet<String>()                 // "name|variant|tf|candleKey"

    init {
        file?.takeIf { it.exists() }?.forEachLine { line ->
            val p = line.split(",")
            if (p.size == 5) {
                val tf = p[2].toIntOrNull(); val key = p[3].toLongOrNull()
                if (tf != null && key != null) {
                    seen.add("${p[0]}|${p[1]}|$tf|$key")
                    bump(p[0], p[1].toInt(), tf, p[4][0])
                }
            }
        }
    }

    private fun ck(name: String, variant: Int, tf: Int) = "$name|$variant|$tf"

    private fun bump(name: String, variant: Int, tf: Int, r: Char) {
        val a = counts.getOrPut(ck(name, variant, tf)) { IntArray(3) }
        when (r) { 'W' -> a[0]++; 'L' -> a[1]++; else -> a[2]++ }
    }

    fun stat(name: String, variant: Int, tf: Int): Stat {
        val a = counts[ck(name, variant, tf)] ?: return Stat(0, 0, 0)
        return Stat(a[0], a[1], a[2])
    }

    fun isProven(s: Stat, be: Double) = s.n >= MIN_TRADES && s.lower > be

    fun reset() {
        counts.clear(); seen.clear()
        file?.delete()
    }

    /**
     * Replays every strategy at every position of the candles on screen whose outcome candle is already complete.
     * [lastOpenKey] = open time (seconds, platform clock) of the newest (still forming) candle. Returns new samples.
     */
    fun walkForward(c: List<Candle>, v: List<Float?>, tfSec: Int, lastOpenKey: Long): Int {
        val n = c.size
        var added = 0
        val out = StringBuilder()
        for (i in 1..(n - 3)) {
            val j = i + 1                                   // outcome candle, must be complete (j <= n-2)
            val oc = c[j]
            val body = oc.close - oc.open
            val outcome = if (abs(body) <= 1f) 0 else if (body > 0) 1 else -1
            val key = lastOpenKey - (n - 1 - j).toLong() * tfSec
            val sub = c.subList(0, i + 1)
            val subV = v.subList(0, i + 1)
            var trend: Trend.Result? = null
            for (s in Strategies.all) {
                if (sub.size < s.minCandles) continue
                val raw = s.run(sub, subV)
                if (Strategies.dirOf(raw) == 0) continue
                for (variant in 0..1) {
                    val sig = if (variant == 0) raw else {
                        if (trend == null) trend = Trend.analyze(sub)
                        Strategies.trendOnly(raw!!, trend)
                    }
                    val dir = Strategies.dirOf(sig)
                    if (dir == 0) continue
                    if (!seen.add("${s.name}|$variant|$tfSec|$key")) continue
                    val r = when { outcome == 0 -> 'T'; dir == outcome -> 'W'; else -> 'L' }
                    bump(s.name, variant, tfSec, r)
                    out.append("${s.name},$variant,$tfSec,$key,$r\n")
                    added++
                }
            }
        }
        if (added > 0) file?.appendText(out.toString())
        return added
    }

    /** Chooses the signal to show: only from PROVEN strategies (or any firing one if [showUnproven]). */
    fun pick(lives: List<Strategies.LiveSig>, tf: Int, payout: Int?, useTrend: Boolean, showUnproven: Boolean): Pick {
        val variant = if (useTrend) 1 else 0
        val be = breakeven(payout ?: 80)
        fun sigOf(l: Strategies.LiveSig) = if (useTrend) l.trended else l.raw
        val fired = lives.filter { Strategies.dirOf(sigOf(it)) != 0 }
        if (fired.isEmpty()) {
            val blocked = lives.filter { useTrend && Strategies.dirOf(it.raw) != 0 }.map { it.name }
            return Pick(null, null,
                if (blocked.isNotEmpty()) "${blocked.joinToString(", ")} fired, but the trend filter blocked it (against the trend or sideways)."
                else "No strategy fires on this candle.")
        }
        val scored = fired.map { it to stat(it.name, variant, tf) }
        val proven = scored.filter { isProven(it.second, be) }
        val pool = if (proven.isNotEmpty()) proven else if (showUnproven) scored else emptyList()
        if (pool.isEmpty())
            return Pick(null, null, "${fired.joinToString(", ") { it.name }} fire, but none has a proven edge yet " +
                "(needs ${MIN_TRADES}+ trades clearly above the ${"%.1f".format(be * 100)}% break-even). Scored on paper only.")
        val dirs = pool.map { Strategies.dirOf(sigOf(it.first)) }.toSet()
        if (dirs.size > 1 && proven.isNotEmpty())
            return Pick(null, null, "Proven strategies disagree (${pool.joinToString(", ") { it.first.name }}): no trade.")
        val best = pool.maxByOrNull { it.second.lower }!!
        val s = sigOf(best.first)!!
        val st = best.second
        val isProven = proven.isNotEmpty()
        val pct = max(1, (st.rate * 100).roundToInt())
        val tag = "[${best.first.name}] ${if (isProven) "PROVEN" else "unproven"}: " +
            (if (st.n == 0) "no results yet" else "won ${(st.rate * 100).roundToInt()}% of ${st.n}")
        return Pick(Signal(s.direction, pct, listOf(tag) + s.reasons), best.first.name, "")
    }
}
