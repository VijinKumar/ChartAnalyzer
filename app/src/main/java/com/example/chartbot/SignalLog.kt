package com.example.chartbot

import android.content.Context
import java.io.File

/** Stores every signal and your WIN/LOSS tap so you get a REAL win rate. File: filesDir/signals.csv */
class SignalLog(ctx: Context) {

    data class Row(val ts: Long, val dir: String, val strength: Int, var result: String)

    private val file = File(ctx.filesDir, "signals.csv")
    private val rows = ArrayList<Row>()

    init {
        if (file.exists()) file.readLines().forEach {
            val p = it.split(",")
            if (p.size == 4) rows.add(Row(p[0].toLong(), p[1], p[2].toInt(), p[3]))
        }
    }

    private fun save() = file.writeText(rows.joinToString("\n") { "${it.ts},${it.dir},${it.strength},${it.result}" })

    fun add(dir: String, strength: Int): Int {
        rows.add(Row(System.currentTimeMillis(), dir, strength, "?"))
        save()
        return rows.size - 1
    }

    fun setResult(id: Int, result: String) {
        if (id in rows.indices) { rows[id].result = result; save() }
    }

    fun summary(): String {
        val done = rows.filter { it.result == "W" || it.result == "L" }
        if (done.isEmpty()) return "Real win rate: no results yet"
        val w = done.count { it.result == "W" }
        val strong = done.filter { it.strength >= 60 }
        val sw = strong.count { it.result == "W" }
        val tail = if (strong.isNotEmpty()) "  | strength>=60: ${sw * 100 / strong.size}% (${strong.size})" else ""
        return "Real win rate: ${w * 100 / done.size}% (${done.size})$tail"
    }
}
