package com.example.chartbot

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var log: SignalLog
    private lateinit var panel: LinearLayout
    private lateinit var bubble: ImageView
    private lateinit var panelLp: WindowManager.LayoutParams
    private lateinit var bubbleLp: WindowManager.LayoutParams
    private var cur: View? = null

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    // UI
    private lateinit var vAsset: TextView
    private lateinit var vPayout: TextView
    private lateinit var vTf: TextView
    private lateinit var vTz: TextView
    private lateinit var tvDir: TextView
    private lateinit var tvPct: TextView
    private lateinit var tvEntry: TextView
    private lateinit var tvCount: TextView
    private lateinit var tvWhy: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvStats: TextView
    private lateinit var btnAnalyze: TextView
    private lateinit var btnAuto: TextView
    private lateinit var barFill: View
    private lateinit var barRest: View
    private lateinit var resultRow: LinearLayout

    // state
    private var lastAsset: String? = null
    private var lastPayout: Int? = null
    private var lastTfSec: Int? = null
    private var lastTzMin: Int? = null
    private var lockedTf: Int? = null
    private var auto = false
    private var busy = false
    private var entryEpoch = 0L
    private var pendingId = -1
    private var lastCapMs = 0L
    private var lastPlatSec = 0
    private var lastTzUsed = 0
    private var capW = 0
    private var capH = 0
    private val tfChoices = listOf(30, 60, 120, 300, 900)

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        val code = intent?.getIntExtra("code", 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        log = SignalLog(this)
        setupProjection(code, data)
        buildBubble()
        buildPanel()
        wm.addView(panel, panelLp)
        cur = panel
        handler.post(tick)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("cap", "Chart Analyzer", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, "cap")
            .setContentTitle("Chart Analyzer running")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun setupProjection(code: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        projection = p

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        capW = dm.widthPixels; capH = dm.heightPixels
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        display = p.createVirtualDisplay(
            "chartcap", capW, capH, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler
        )
    }

    // =============================== UI ===============================

    private fun chip(label: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.background = Ui.rounded(this, Ui.CARD, 12, Ui.CARD_STROKE, 1)
        box.setPadding(dp(10), dp(7), dp(10), dp(8))
        box.addView(Ui.text(this, label, 9f, Ui.MUTED, true))
        val v = Ui.text(this, "—", 13f, Ui.TEXT, true)
        v.maxLines = 1
        v.ellipsize = TextUtils.TruncateAt.END
        box.addView(v)
        return box to v
    }

    private fun pair(a: View, b: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.addView(a, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) })
        r.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        return r
    }

    private fun roundBtn(label: String): TextView {
        val t = Ui.text(this, label, 16f, Ui.TEXT, true)
        t.gravity = Gravity.CENTER
        t.background = Ui.rounded(this, Ui.CARD, 15, Ui.CARD_STROKE, 1)
        t.isClickable = true
        return t
    }

    private fun buildPanel() {
        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.background = Ui.rounded(this, Ui.BG, 22, Color.parseColor("#4422D3EE"), 1)
        panel.setPadding(dp(14), dp(12), dp(14), dp(14))
        panel.elevation = dp(10).toFloat()

        // header: logo + title + minimize + close (drag by the header)
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val logo = ImageView(this)
        logo.setImageResource(R.drawable.logo)
        header.addView(logo, LinearLayout.LayoutParams(dp(42), dp(42)))
        val titles = LinearLayout(this)
        titles.orientation = LinearLayout.VERTICAL
        titles.addView(Ui.text(this, "CHART ANALYZER", 15f, Ui.CYAN, true))
        titles.addView(Ui.text(this, "Auto market analysis  •  drag to move", 10f, Ui.MUTED))
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
        val min = roundBtn("–")
        min.setOnClickListener { showBubble() }
        val close = roundBtn("×")
        close.setOnClickListener { stopSelf() }
        header.addView(min, LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(6) })
        header.addView(close, LinearLayout.LayoutParams(dp(32), dp(32)))
        panel.addView(header)

        // detected info chips
        val (cAsset, a) = chip("ASSET"); vAsset = a
        val (cPay, p) = chip("PAYOUT"); vPayout = p
        val (cTf, t) = chip("TIMEFRAME"); vTf = t
        val (cTz, z) = chip("TIME ZONE"); vTz = z
        cTf.setOnClickListener {
            val i = tfChoices.indexOf(lockedTf ?: lastTfSec ?: 60)
            lockedTf = tfChoices[(i + 1) % tfChoices.size]
            vTf.text = tfLabel(lockedTf!!) + " (manual)"
            vTf.setTextColor(Ui.AMBER)
            updateEntry(lockedTf!!)
        }
        cTf.setOnLongClickListener {
            lockedTf = null
            vTf.text = "auto"
            vTf.setTextColor(Ui.CYAN)
            updateEntry(lastTfSec ?: 60)
            true
        }
        panel.addView(pair(cAsset, cPay), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        panel.addView(pair(cTf, cTz), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // signal card
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = Ui.rounded(this, Ui.CARD_DARK, 16, Ui.CARD_STROKE, 1)
        card.setPadding(dp(14), dp(10), dp(14), dp(12))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val left = LinearLayout(this)
        left.orientation = LinearLayout.VERTICAL
        left.addView(Ui.text(this, "DIRECTION", 9f, Ui.MUTED, true))
        tvDir = Ui.text(this, "—", 30f, Ui.MUTED, true)
        left.addView(tvDir)
        top.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        val right = LinearLayout(this)
        right.orientation = LinearLayout.VERTICAL
        right.gravity = Gravity.END
        right.addView(Ui.text(this, "SIGNAL STRENGTH", 9f, Ui.MUTED, true))
        tvPct = Ui.text(this, "—", 24f, Ui.CYAN, true)
        right.addView(tvPct)
        top.addView(right, LinearLayout.LayoutParams(-2, -2))
        card.addView(top)

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.background = Ui.rounded(this, Ui.CARD, 4)
        barFill = View(this)
        barRest = View(this)
        bar.addView(barFill, LinearLayout.LayoutParams(0, -1, 0f))
        bar.addView(barRest, LinearLayout.LayoutParams(0, -1, 100f))
        card.addView(bar, LinearLayout.LayoutParams(-1, dp(8)).apply { topMargin = dp(8) })

        val entryRow = LinearLayout(this)
        entryRow.orientation = LinearLayout.HORIZONTAL
        entryRow.gravity = Gravity.CENTER_VERTICAL
        tvEntry = Ui.text(this, "ENTRY  —", 13f, Ui.TEXT, true)
        tvCount = Ui.text(this, "", 13f, Ui.AMBER, true)
        entryRow.addView(tvEntry, LinearLayout.LayoutParams(0, -2, 1f))
        entryRow.addView(tvCount)
        card.addView(entryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        tvWhy = Ui.text(this, "", 10f, Ui.MUTED)
        card.addView(tvWhy, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        panel.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        // action buttons
        btnAnalyze = Ui.button(this, "ANALYZE SCREENSHOT", Ui.CYAN, Ui.BLUE, Color.parseColor("#04111F"))
        btnAnalyze.setOnClickListener { analyze() }
        btnAuto = Ui.text(this, "AUTO  OFF", 12f, Ui.MUTED, true)
        btnAuto.gravity = Gravity.CENTER
        btnAuto.setPadding(dp(14), dp(12), dp(14), dp(12))
        btnAuto.isClickable = true
        btnAuto.setOnClickListener {
            auto = !auto
            styleAuto()
            if (auto) scheduleAuto() else handler.removeCallbacks(autoRun)
        }
        styleAuto()
        val actions = LinearLayout(this)
        actions.orientation = LinearLayout.HORIZONTAL
        actions.addView(btnAnalyze, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(btnAuto, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        panel.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        // WIN / LOSS
        resultRow = LinearLayout(this)
        resultRow.orientation = LinearLayout.HORIZONTAL
        resultRow.gravity = Gravity.CENTER_VERTICAL
        resultRow.visibility = View.GONE
        resultRow.addView(Ui.text(this, "Trade result?", 12f, Ui.MUTED, true), LinearLayout.LayoutParams(0, -2, 1f))
        fun resBtn(label: String, color: Int, bg: String, code: String): TextView {
            val b = Ui.text(this, label, 12f, color, true)
            b.gravity = Gravity.CENTER
            b.setPadding(dp(18), dp(8), dp(18), dp(8))
            b.background = Ui.rounded(this, Color.parseColor(bg), 12, color, 1)
            b.isClickable = true
            b.setOnClickListener {
                log.setResult(pendingId, code)
                resultRow.visibility = View.GONE
                tvStats.text = log.summary()
            }
            return b
        }
        resultRow.addView(resBtn("WIN", Ui.GREEN, "#2222C55E", "W"), LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        resultRow.addView(resBtn("LOSS", Ui.RED, "#22F43F5E", "L"), LinearLayout.LayoutParams(-2, -2))
        panel.addView(resultRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        // footer
        tvStats = Ui.text(this, log.summary(), 11f, Ui.GREEN, true)
        panel.addView(tvStats, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        tvStatus = Ui.text(this, "Open the chart in your trading app, then tap Analyze.", 10f, Ui.MUTED)
        panel.addView(tvStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        panel.addView(
            Ui.text(this, "Strength = indicator agreement, not win probability. Demo use only.", 9f, Ui.MUTED),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
        )

        panelLp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92f).toInt(), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(14); y = dp(120) }

        draggable(header, panelLp, { panel }, null)
    }

    private fun buildBubble() {
        bubble = ImageView(this)
        bubble.setImageResource(R.drawable.logo)
        bubble.setPadding(dp(5), dp(5), dp(5), dp(5))
        bubble.background = Ui.rounded(this, Ui.BG, 30, Ui.CYAN, 2)
        bubble.clipToOutline = true
        bubble.outlineProvider = ViewOutlineProvider.BACKGROUND
        bubble.elevation = dp(8).toFloat()
        bubbleLp = WindowManager.LayoutParams(
            dp(60), dp(60),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        draggable(bubble, bubbleLp, { bubble }) { showPanel() }
    }

    private fun showBubble() {
        runCatching { wm.removeView(panel) }
        bubbleLp.x = panelLp.x; bubbleLp.y = panelLp.y
        wm.addView(bubble, bubbleLp)
        cur = bubble
    }

    private fun showPanel() {
        runCatching { wm.removeView(bubble) }
        panelLp.x = bubbleLp.x; panelLp.y = bubbleLp.y
        wm.addView(panel, panelLp)
        cur = panel
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(v: View, params: WindowManager.LayoutParams, target: () -> View, onTap: (() -> Unit)?) {
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var moved = false
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = params.x; sy = params.y; tx = e.rawX; ty = e.rawY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - tx).toInt(); val dy = (e.rawY - ty).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    if (moved) {
                        params.x = sx + dx; params.y = sy + dy
                        runCatching { wm.updateViewLayout(target(), params) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) onTap?.invoke()
            }
            true
        }
    }

    private fun styleAuto() {
        btnAuto.text = if (auto) "AUTO  ON" else "AUTO  OFF"
        btnAuto.setTextColor(if (auto) Ui.GREEN else Ui.MUTED)
        btnAuto.background = Ui.rounded(
            this,
            if (auto) Color.parseColor("#2222C55E") else Ui.CARD,
            14, if (auto) Ui.GREEN else Ui.CARD_STROKE, 1
        )
    }

    private fun setBusy(b: Boolean) {
        busy = b
        btnAnalyze.text = if (b) "ANALYZING…" else "ANALYZE SCREENSHOT"
        btnAnalyze.alpha = if (b) 0.6f else 1f
    }

    // ===================== Countdown + auto mode =====================

    private val tick = object : Runnable {
        override fun run() {
            if (entryEpoch > 0L) {
                val s = ((entryEpoch - System.currentTimeMillis()) / 1000L).toInt()
                if (s >= 0) {
                    tvCount.text = "in %02d:%02d".format(s / 60, s % 60)
                    tvCount.setTextColor(if (s <= 10) Ui.GREEN else Ui.AMBER)
                } else {
                    tvCount.text = "entry passed"
                    tvCount.setTextColor(Ui.MUTED)
                }
            }
            handler.postDelayed(this, 500)
        }
    }

    private val autoRun = Runnable { if (auto) analyze() }

    /** Re-analyzes ~12 s before every new candle opens. */
    private fun scheduleAuto(retryMs: Long? = null) {
        handler.removeCallbacks(autoRun)
        if (!auto) return
        val tfMs = (lockedTf ?: lastTfSec ?: 60) * 1000L
        val delay = retryMs ?: if (entryEpoch <= 0L) 500L
        else (entryEpoch + tfMs - 12_000L - System.currentTimeMillis()).coerceAtLeast(1_000L)
        handler.postDelayed(autoRun, delay)
    }

    // ===================== Capture + analysis =====================

    private fun analyze() {
        if (busy) return
        setBusy(true)
        tvStatus.text = "Reading the chart…"
        cur?.visibility = View.INVISIBLE            // keep the panel out of the screenshot
        handler.postDelayed({ grab(0) }, 300)
    }

    private fun grab(attempt: Int) {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            if (attempt < 8) { handler.postDelayed({ grab(attempt + 1) }, 150); return }
            cur?.visibility = View.VISIBLE
            tvStatus.text = "No frame captured, try again."
            setBusy(false)
            scheduleAuto(10_000L)
            return
        }
        val capMs = System.currentTimeMillis()
        val bmp = toBitmap(img)
        img.close()
        cur?.visibility = View.VISIBLE

        worker.execute {
            val candles = CandleExtractor.extract(bmp)
            val sig = Analyzer.analyze(candles)
            val spacing = medianSpacing(candles)
            handler.post {
                ScreenReader.read(bmp) { info ->
                    render(info, sig, candles.size, capMs, spacing)
                    setBusy(false)
                }
            }
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val p = img.planes[0]
        val rowPad = p.rowStride - p.pixelStride * img.width
        val wide = Bitmap.createBitmap(img.width + rowPad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
        wide.copyPixelsFromBuffer(p.buffer)
        return Bitmap.createBitmap(wide, 0, 0, img.width, img.height)
    }

    private fun tfLabel(sec: Int) = when {
        sec < 60 -> "S$sec"
        sec < 3600 -> "M${sec / 60}"
        else -> "H${sec / 3600}"
    }

    private fun tzLabel(min: Int) =
        "UTC %s%02d:%02d".format(if (min < 0) "-" else "+", abs(min) / 60, abs(min) % 60)

    private fun field(tv: TextView, found: String?, last: String?, fallback: String) {
        when {
            found != null -> { tv.text = found; tv.setTextColor(Ui.CYAN) }
            last != null -> { tv.text = last; tv.setTextColor(Ui.AMBER) }
            else -> { tv.text = fallback; tv.setTextColor(Ui.AMBER) }
        }
    }

    private fun render(info: ScreenInfo, sig: Signal?, n: Int, capMs: Long, spacing: Float?) {
        info.asset?.let { lastAsset = it }
        info.payout?.let { lastPayout = it }
        // timeframe: text on screen (M5) first, otherwise measured from candle spacing vs the time axis
        val chartTf = if (info.pxPerSec != null && spacing != null) snapTf(spacing / info.pxPerSec) else null
        val detTf = info.tfSec ?: chartTf
        detTf?.let { lastTfSec = it }
        info.tzMin?.let { lastTzMin = it }

        field(vAsset, info.asset, lastAsset, "Not found")
        field(vPayout, info.payout?.let { "$it%" }, lastPayout?.let { "$it%" }, "Not found")

        val tfSec = lockedTf ?: detTf ?: lastTfSec ?: 60
        when {
            lockedTf != null -> { vTf.text = tfLabel(tfSec) + " (manual)"; vTf.setTextColor(Ui.AMBER) }
            info.tfSec != null -> { vTf.text = tfLabel(tfSec); vTf.setTextColor(Ui.CYAN) }
            chartTf != null -> { vTf.text = tfLabel(tfSec) + " (chart)"; vTf.setTextColor(Ui.CYAN) }
            lastTfSec != null -> { vTf.text = tfLabel(tfSec); vTf.setTextColor(Ui.AMBER) }
            else -> { vTf.text = "M1 (default)"; vTf.setTextColor(Ui.AMBER) }
        }

        val deviceTz = TimeZone.getDefault().getOffset(capMs) / 60_000
        val tzMin = info.tzMin ?: lastTzMin ?: deviceTz
        vTz.text = tzLabel(tzMin) + if (info.tzMin == null && lastTzMin == null) " (device)" else ""
        vTz.setTextColor(if (info.tzMin != null) Ui.CYAN else Ui.AMBER)

        if (sig == null) {
            tvDir.text = "—"; tvDir.setTextColor(Ui.MUTED)
            tvPct.text = "—"
            setBar(0, Ui.MUTED)
            tvWhy.text = ""
            tvStatus.text = "Only $n candles found (need 12+). Zoom the chart out or adjust Config in CandleExtractor.kt."
            resultRow.visibility = View.GONE
            scheduleAuto(10_000L)
            return
        }

        // entry time: next candle open, in the platform's own clock / time zone
        lastCapMs = capMs
        lastTzUsed = tzMin
        lastPlatSec = info.clockSec ?: (((capMs + tzMin * 60_000L) / 1000L) % 86_400L).toInt()
        updateEntry(tfSec)

        val color = when (sig.direction) { "UP" -> Ui.GREEN; "DOWN" -> Ui.RED; else -> Ui.MUTED }
        tvDir.text = when (sig.direction) { "UP" -> "UP ▲"; "DOWN" -> "DOWN ▼"; else -> "NEUTRAL" }
        tvDir.setTextColor(color)
        tvPct.text = "${sig.strength}%"
        setBar(sig.strength, color)
        tvWhy.text = "$n candles  •  " + sig.reasons.joinToString("  •  ")
        tvStatus.text = if (info.clockSec == null) "Platform clock not read, used device time." else "Synced to platform clock."

        if (sig.direction != "NEUTRAL") {
            pendingId = log.add(sig.direction, sig.strength)
            resultRow.visibility = View.VISIBLE
        } else resultRow.visibility = View.GONE
        tvStats.text = log.summary()
        scheduleAuto()
    }

    /** Recomputes entry time + countdown from the last capture (also used when the timeframe is changed by hand). */
    private fun updateEntry(tfSec: Int) {
        if (lastCapMs <= 0L) return
        val nextSec = (lastPlatSec / tfSec + 1) * tfSec
        entryEpoch = lastCapMs + (nextSec - lastPlatSec) * 1000L
        val hh = (nextSec / 3600) % 24; val mm = (nextSec / 60) % 60; val ss = nextSec % 60
        val clockTxt = if (tfSec < 60) "%02d:%02d:%02d".format(hh, mm, ss) else "%02d:%02d".format(hh, mm)
        tvEntry.text = "ENTRY  $clockTxt  (${tzLabel(lastTzUsed)})"
    }

    private fun medianSpacing(c: List<Candle>): Float? {
        val d = c.zipWithNext { a, b -> b.x - a.x }.filter { it > 2f }.sorted()
        return if (d.size >= 3) d[d.size / 2] else null
    }

    private fun snapTf(sec: Float): Int? {
        if (sec <= 0f) return null
        val opts = listOf(5, 10, 15, 30, 60, 120, 180, 300, 600, 900, 1800, 3600, 14400)
        val best = opts.minByOrNull { abs(ln((sec / it).toDouble())) } ?: return null
        return if (abs(ln((sec / best).toDouble())) < 0.25) best else null
    }

    private fun setBar(pct: Int, color: Int) {
        (barFill.layoutParams as LinearLayout.LayoutParams).weight = pct.toFloat()
        (barRest.layoutParams as LinearLayout.LayoutParams).weight = (100 - pct).toFloat()
        barFill.background = Ui.rounded(this, color, 4)
        barFill.requestLayout(); barRest.requestLayout()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { wm.removeView(panel) }
        runCatching { wm.removeView(bubble) }
        display?.release(); reader?.close(); projection?.stop()
        worker.shutdown()
        super.onDestroy()
    }
}
