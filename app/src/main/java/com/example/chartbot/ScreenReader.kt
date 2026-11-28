package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max

data class ScreenInfo(
    val asset: String? = null,
    val payout: Int? = null,
    val tfSec: Int? = null,        // timeframe written as text (M5, S30 ...)
    val tzMin: Int? = null,
    val clockSec: Int? = null,     // platform clock (seconds since midnight)
    val pxPerSec: Float? = null,   // chart time-axis scale: pixels per second
    val axisTop: Int? = null       // top of the time-axis labels = bottom edge of the chart pane
)

/** Reads the trading app's own text from a screenshot (on-device OCR, no internet). */
object ScreenReader {

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val PAIR = Regex("""\b([A-Z]{3})\s?/\s?([A-Z]{3})\b""")
    private val NAMED = Regex("""([A-Z][A-Za-z0-9&.\- ]{2,22}?)\s*\(OTC\)""")
    private val NAMED_CUT = Regex("""([A-Z][A-Za-z0-9&.\- ]{2,22}?)\s*\(O""")   // "Apple (O..." (name cut off by the app)
    private val PAYOUT = Regex("""\b(\d{2,3})\s?%""")
    private val TF = Regex("""\b([MSH])\s?(\d{1,2})\b""")
    private val TF_WORD = Regex("""\b(\d{1,2})\s?(sec|seconds|min|minute|minutes)\b""", RegexOption.IGNORE_CASE)
    private val UTC = Regex("""UTC\s*([+\-\u2212\u2013])\s*(\d{1,2})(?:\s*:?\s*(\d{2}))?""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b([01]?\d|2[0-3]):([0-5]\d):([0-5]\d)\b""")
    private val AXIS = Regex("""^\s*([01]?\d|2[0-3]):([0-5]\d)\s*$""")

    fun read(bmp: Bitmap, done: (ScreenInfo) -> Unit) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { done(parse(it)) }
            .addOnFailureListener { done(ScreenInfo()) }
    }

    /** Blocking OCR. Call ONLY from a background thread. */
    fun readTextSync(bmp: Bitmap): Text? = try {
        Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0)), 4, TimeUnit.SECONDS)
    } catch (e: Exception) { null }

    private fun dist(a: Rect, b: Rect) = abs(a.centerX() - b.centerX()) + abs(a.centerY() - b.centerY())

    private class Cand(val name: String, val box: Rect?)
    private class Lbl(val min: Int, val cx: Int, val cy: Int, val top: Int)

    private fun parse(t: Text): ScreenInfo {
        val lines = t.textBlocks.flatMap { it.lines }

        // ---------- asset candidates ----------
        val cands = ArrayList<Cand>()
        for (l in lines) {
            val s = l.text
            val m = PAIR.find(s)
            if (m != null) {
                // a bracket means an OTC name, even when the app cuts it to "(O..."
                val otc = s.contains("OTC", true) || s.contains("(")
                cands.add(Cand(m.groupValues[1] + "/" + m.groupValues[2] + (if (otc) " (OTC)" else ""), l.boundingBox))
                continue
            }
            val n = NAMED.find(s) ?: NAMED_CUT.find(s)
            if (n != null) cands.add(Cand(n.groupValues[1].trim() + " (OTC)", l.boundingBox))
        }

        // ---------- payout candidates ----------
        val pays = ArrayList<Pair<Int, Rect>>()
        for (l in lines) {
            val bb = l.boundingBox ?: continue
            for (m in PAYOUT.findAll(l.text)) {
                val v = m.groupValues[1].toInt()
                if (v in 50..100) pays.add(v to bb)
            }
        }

        // The selected asset is the one with a payout % on the SAME ROW (asset selector).
        var asset: String? = null
        var payout: Int? = null
        for (c in cands) {
            val cb = c.box ?: continue
            val p = pays
                .filter { abs(it.second.centerY() - cb.centerY()) <= max(30, cb.height()) }
                .minByOrNull { abs(it.second.centerX() - cb.centerX()) }
            if (p != null) { asset = c.name; payout = p.first; break }
        }
        if (asset == null && cands.isNotEmpty()) {
            asset = cands[0].name
            val cb = cands[0].box
            if (cb != null) {
                val p = pays.minByOrNull { abs(it.second.centerY() - cb.centerY()) }
                if (p != null && abs(p.second.centerY() - cb.centerY()) < 150) payout = p.first
            }
        }

        // ---------- timeframe written as text ----------
        var tf: Int? = null
        loop@ for (l in lines) {
            for (m in TF.findAll(l.text)) {
                val n = m.groupValues[2].toInt()
                val sec = when (m.groupValues[1]) {
                    "M" -> if (n in listOf(1, 2, 3, 5, 10, 15, 30, 45)) n * 60 else 0
                    "S" -> if (n in listOf(5, 10, 15, 30)) n else 0
                    "H" -> if (n in listOf(1, 2, 4)) n * 3600 else 0
                    else -> 0
                }
                if (sec > 0) { tf = sec; break@loop }
            }
        }
        if (tf == null) {
            for (l in lines) {
                val m = TF_WORD.find(l.text) ?: continue
                val n = m.groupValues[1].toInt()
                tf = if (m.groupValues[2].lowercase().startsWith("s")) n else n * 60
                break
            }
        }

        // ---------- time zone + platform clock ----------
        var tz: Int? = null
        var utcBox: Rect? = null
        for (l in lines) {
            val m = UTC.find(l.text) ?: continue
            val h = m.groupValues[2].toInt()
            val mm = m.groupValues[3].ifEmpty { "0" }.toInt()
            if (h > 14) continue
            tz = (if (m.groupValues[1] == "+") 1 else -1) * (h * 60 + mm)
            utcBox = l.boundingBox
            break
        }
        var clock: Int? = null
        if (utcBox != null) {
            var bestC = Int.MAX_VALUE
            for (l in lines) {
                val m = CLOCK.find(l.text) ?: continue
                val bb = l.boundingBox ?: continue
                val d = dist(bb, utcBox)
                if (d < bestC && d < 500) {
                    bestC = d
                    clock = m.groupValues[1].toInt() * 3600 + m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt()
                }
            }
        }

        // ---------- chart time axis (03:38  03:54  04:10 ...) -> pixels per second ----------
        val labels = ArrayList<Lbl>()
        for (l in lines) {
            val m = AXIS.find(l.text.trim()) ?: continue
            val bb = l.boundingBox ?: continue
            labels.add(Lbl(m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt(), bb.centerX(), bb.centerY(), bb.top))
        }
        var pxPerSec: Float? = null
        var best: List<Lbl> = emptyList()
        for (a in labels) {
            val row = labels.filter { abs(it.cy - a.cy) <= 20 }
            if (row.size > best.size) best = row
        }
        if (best.size >= 3) {
            val row = best.sortedBy { it.cx }
            val rates = ArrayList<Float>()
            for (i in 0 until row.size - 1) {
                val dtMin = (row[i + 1].min - row[i].min + 1440) % 1440
                val dx = row[i + 1].cx - row[i].cx
                if (dtMin in 1..720 && dx > 20) rates.add(dx / (dtMin * 60f))
            }
            if (rates.isNotEmpty()) pxPerSec = rates.sorted()[rates.size / 2]
        }

        val axisTop = if (best.size >= 3) best.minOf { it.top } else null
        return ScreenInfo(asset, payout, tf, tz, clock, pxPerSec, axisTop)
    }
}
