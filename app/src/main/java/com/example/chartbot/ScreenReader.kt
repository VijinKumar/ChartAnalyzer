package com.example.chartbot

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.math.abs

data class ScreenInfo(
    val asset: String? = null,
    val payout: Int? = null,
    val tfSec: Int? = null,
    val tzMin: Int? = null,
    val clockSec: Int? = null   // platform clock (seconds since midnight) read from the screen
)

/** Reads the trading app's own text from a screenshot (on-device OCR, no internet). */
object ScreenReader {

    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    private val PAIR = Regex("""\b([A-Z]{3})\s?/\s?([A-Z]{3})\b""")
    private val NAMED = Regex("""([A-Z][A-Za-z0-9&.\- ]{2,22}?)\s*\(OTC\)""")
    private val PAYOUT = Regex("""\b(\d{2,3})\s?%""")
    private val TF = Regex("""\b([MSH])\s?(\d{1,2})\b""")
    private val TF_WORD = Regex("""\b(\d{1,2})\s?(sec|seconds|min|minute|minutes)\b""", RegexOption.IGNORE_CASE)
    private val UTC = Regex("""UTC\s*([+\-\u2212\u2013])\s*(\d{1,2})(?:\s*:?\s*(\d{2}))?""", RegexOption.IGNORE_CASE)
    private val CLOCK = Regex("""\b([01]?\d|2[0-3]):([0-5]\d):([0-5]\d)\b""")

    fun read(bmp: Bitmap, done: (ScreenInfo) -> Unit) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { done(parse(it)) }
            .addOnFailureListener { done(ScreenInfo()) }
    }

    private fun dist(a: Rect, b: Rect) = abs(a.centerX() - b.centerX()) + abs(a.centerY() - b.centerY())

    private fun parse(t: Text): ScreenInfo {
        val lines = t.textBlocks.flatMap { it.lines }

        // --- asset ---
        var asset: String? = null
        var assetBox: Rect? = null
        for (l in lines) {
            val s = l.text
            val m = PAIR.find(s)
            if (m != null) {
                asset = m.groupValues[1] + "/" + m.groupValues[2] + (if (s.contains("OTC", true)) " (OTC)" else "")
                assetBox = l.boundingBox
                break
            }
            val n = NAMED.find(s)
            if (n != null) {
                asset = n.groupValues[1].trim() + " (OTC)"
                assetBox = l.boundingBox
                break
            }
        }

        // --- payout % (closest to the asset line) ---
        var payout: Int? = null
        var bestD = Int.MAX_VALUE
        for (l in lines) {
            val bb = l.boundingBox
            for (m in PAYOUT.findAll(l.text)) {
                val v = m.groupValues[1].toInt()
                if (v !in 50..100) continue
                val d = if (assetBox != null && bb != null) abs(bb.centerY() - assetBox.centerY()) else 0
                if (d < bestD) { bestD = d; payout = v }
            }
        }

        // --- timeframe (M1, M5, S30, H1 ... or "1 minute") ---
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

        // --- time zone ("UTC-3", "UTC+5:30") ---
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

        // --- platform clock: the hh:mm:ss closest to the UTC label ---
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

        return ScreenInfo(asset, payout, tf, tz, clock)
    }
}
