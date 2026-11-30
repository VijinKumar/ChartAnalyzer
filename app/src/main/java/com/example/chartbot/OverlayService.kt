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
import android.graphics.Typeface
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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.nio.ByteBuffer
import java.util.Locale
import java.io.File
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max

class OverlayService : Service() {

    private class Sample(val ts: Long, val v: Double, val s: String)

    private class Trade(val logId: Int, val dir: String, val startMs: Long, val endMs: Long) {
        var sp: Sample? = null
        var ep: Sample? = null
    }

    companion object {
        /** Auto mode takes its screenshot this long before the trade starts, so the signal shows ~5 s before. */
        const val CAPTURE_LEAD_MS = 7_000L
        /** The panel is kept narrower than this share of the screen so it does not hide the price tag. */
        const val PANEL_WIDTH = 0.70f
        /** Price strip = right-hand part of the screen (the price axis). */
        const val STRIP_LEFT = 0.74f
        const val STRIP_TOP = 0.10f
        const val STRIP_BOTTOM = 0.74f
    }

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
    private val priceWorker = Executors.newSingleThreadExecutor()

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
    private lateinit var tvPrice: TextView
    private lateinit var tvTick: TextView
    private lateinit var tvTrade: TextView
    private lateinit var tvLast: TextView
    private lateinit var tvLastRes: TextView
    private lateinit var tvHist: TextView
    private lateinit var btnAnalyze: TextView
    private lateinit var sAsset: TextView
    private lateinit var sPayout: TextView
    private lateinit var sDir: TextView
    private lateinit var sWin: TextView
    private lateinit var sEntry: TextView
    private lateinit var sTf: TextView
    private var lastPickName: String? = null
    private lateinit var btnAuto: TextView
    private lateinit var btnTrack: TextView
    private lateinit var btnTrendF: TextView
    private lateinit var lab: Lab
    private lateinit var labRows: List<TextView>
    private lateinit var tvLabHead: TextView
    private lateinit var tvLabNote: TextView
    private lateinit var btnUnproven: TextView
    private lateinit var btnReset: TextView
    private lateinit var tvTrend: TextView
    private lateinit var barFill: View
    private lateinit var barRest: View
    private lateinit var resultRow: LinearLayout

    // detected state
    private var lastAsset: String? = null
    private var lastPayout: Int? = null
    private var lastTfSec: Int? = null
    private var lastTzMin: Int? = null
    private var lockedTf: Int? = null
    private var busy = false
    private var entryEpoch = 0L
    private var pendingId = -1
    private var lastCapMs = 0L
    private var lastPlatSec = 0
    private var lastTzUsed = 0
    private var capW = 0
    private var capH = 0
    private val tfChoices = listOf(30, 60, 120, 300, 900)

    // switches
    private var auto = false
    private var tracking = false
    @Volatile private var showUnproven = false   // also show signals from strategies without a proven edge
    @Volatile private var trendFilter = true     // only signals that agree with the trend

    // price tracking + trades
    private val samples = ArrayDeque<Sample>()
    private val trades = ArrayList<Trade>()
    private val history = ArrayList<String>()      // last results: W / L / T / ?
    private var priceBusy = false
    private var noPrice = 0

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
        lab = Lab(File(filesDir, "lab.csv"))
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

    private fun toggle(): TextView {
        val t = Ui.text(this, "", 12f, Ui.MUTED, true)
        t.gravity = Gravity.CENTER
        t.setPadding(dp(8), dp(11), dp(8), dp(11))
        t.isClickable = true
        return t
    }

    private fun styleToggle(b: TextView, name: String, on: Boolean) {
        b.text = "$name  ${if (on) "ON" else "OFF"}"
        b.setTextColor(if (on) Ui.GREEN else Ui.MUTED)
        b.background = Ui.rounded(
            this, if (on) Color.parseColor("#2222C55E") else Ui.CARD,
            14, if (on) Ui.GREEN else Ui.CARD_STROKE, 1
        )
    }

    private fun buildPanel() {
        panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.background = Ui.rounded(this, Color.parseColor("#F2121A2C"), 28, Color.parseColor("#2B3A57"), 1)
        panel.setPadding(dp(14), dp(14), dp(14), dp(14))
        panel.elevation = dp(10).toFloat()

        // everything advanced lives in here, hidden until "MORE" is tapped
        val adv = LinearLayout(this)
        adv.orientation = LinearLayout.VERTICAL
        adv.visibility = View.GONE

        // ---- compact view (same layout as the Pixer Bot panel) ----
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val titles = LinearLayout(this)
        titles.orientation = LinearLayout.VERTICAL
        titles.addView(Ui.text(this, "CHART ANALYZER", 16f, Color.parseColor("#F0368F"), true))
        titles.addView(Ui.text(this, "Market analysis", 13f, Color.WHITE))
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        fun circle(label: String, hex: String): TextView {
            val t = Ui.text(this, label, 17f, Color.WHITE, true)
            t.gravity = Gravity.CENTER
            val bg = android.graphics.drawable.GradientDrawable()
            bg.shape = android.graphics.drawable.GradientDrawable.OVAL
            bg.setColor(Color.parseColor(hex))
            t.background = bg
            t.isClickable = true
            return t
        }
        val min = circle("–", "#F5A524")
        min.setOnClickListener { showBubble() }
        val close = circle("×", "#E8493F")
        close.setOnClickListener { stopSelf() }
        header.addView(min, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) })
        header.addView(close, LinearLayout.LayoutParams(dp(30), dp(30)))
        panel.addView(header)

        val sc = LinearLayout(this)
        sc.orientation = LinearLayout.VERTICAL
        sc.background = Ui.rounded(this, Color.parseColor("#7A0E3B44"), 22, Color.parseColor("#2C8F96"), 1)
        sc.setPadding(dp(12), dp(10), dp(12), dp(12))
        fun lineView(): TextView {
            val t = TextView(this)
            t.maxLines = 1
            t.setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, TypedValue.COMPLEX_UNIT_SP)
            sc.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            return t
        }
        sAsset = lineView(); sPayout = lineView(); sDir = lineView()
        sWin = lineView(); sEntry = lineView(); sTf = lineView()
        sTf.setOnClickListener { cycleTf() }            // tap = change timeframe by hand, hold = automatic again
        sTf.setOnLongClickListener { autoTf(); true }
        panel.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        btnAnalyze = Ui.button(this, "Analyze screenshot", Color.parseColor("#38BDF8"), Color.parseColor("#6DF2F6"), Color.parseColor("#0B1B33"))
        btnAnalyze.textSize = 16f
        btnAnalyze.typeface = Typeface.DEFAULT
        btnAnalyze.setPadding(dp(14), dp(17), dp(14), dp(17))
        btnAnalyze.background = Ui.gradient(this, Color.parseColor("#38BDF8"), Color.parseColor("#6DF2F6"), 30)
        btnAnalyze.setOnClickListener { analyze() }
        panel.addView(btnAnalyze, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        tvStatus = Ui.text(this, "Open the chart, then analyze the screenshot.", 11f, Color.parseColor("#C9D3E6"))
        tvStatus.gravity = Gravity.CENTER
        panel.addView(tvStatus, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val more = Ui.text(this, "MORE ▾", 10f, Ui.MUTED, true)
        more.gravity = Gravity.CENTER
        more.setPadding(dp(8), dp(10), dp(8), dp(4))
        more.isClickable = true
        more.setOnClickListener {
            val open = adv.visibility == View.GONE
            adv.visibility = if (open) View.VISIBLE else View.GONE
            more.text = if (open) "LESS ▴" else "MORE ▾"
        }
        panel.addView(more, LinearLayout.LayoutParams(-1, -2))

        // detected info chips
        val (cAsset, a) = chip("ASSET"); vAsset = a
        val (cPay, p) = chip("PAYOUT"); vPayout = p
        val (cTf, t) = chip("TIMEFRAME"); vTf = t
        val (cTz, z) = chip("TIME ZONE"); vTz = z
        cTf.setOnClickListener { cycleTf() }
        cTf.setOnLongClickListener { autoTf(); true }
        adv.addView(pair(cAsset, cPay), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        adv.addView(pair(cTf, cTz), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // signal card
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = Ui.rounded(this, Ui.CARD_DARK, 16, Ui.CARD_STROKE, 1)
        card.setPadding(dp(12), dp(8), dp(12), dp(10))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val left = LinearLayout(this)
        left.orientation = LinearLayout.VERTICAL
        left.addView(Ui.text(this, "DIRECTION", 9f, Ui.MUTED, true))
        tvDir = Ui.text(this, "—", 26f, Ui.MUTED, true)
        left.addView(tvDir)
        top.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        val right = LinearLayout(this)
        right.orientation = LinearLayout.VERTICAL
        right.gravity = Gravity.END
        right.addView(Ui.text(this, "STRATEGY WIN %", 9f, Ui.MUTED, true))
        tvPct = Ui.text(this, "—", 22f, Ui.CYAN, true)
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
        card.addView(bar, LinearLayout.LayoutParams(-1, dp(7)).apply { topMargin = dp(6) })

        tvTrend = Ui.text(this, "TREND  —", 11f, Ui.MUTED, true)
        card.addView(tvTrend, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        val entryRow = LinearLayout(this)
        entryRow.orientation = LinearLayout.HORIZONTAL
        entryRow.gravity = Gravity.CENTER_VERTICAL
        tvEntry = Ui.text(this, "ENTRY  —", 12f, Ui.TEXT, true)
        tvCount = Ui.text(this, "", 12f, Ui.AMBER, true)
        entryRow.addView(tvEntry, LinearLayout.LayoutParams(0, -2, 1f))
        entryRow.addView(tvCount)
        card.addView(entryRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        tvWhy = Ui.text(this, "", 9f, Ui.MUTED)
        card.addView(tvWhy, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        adv.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // live price + trade card
        val pc = LinearLayout(this)
        pc.orientation = LinearLayout.VERTICAL
        pc.background = Ui.rounded(this, Ui.CARD_DARK, 16, Ui.CARD_STROKE, 1)
        pc.setPadding(dp(12), dp(8), dp(12), dp(10))
        val prow = LinearLayout(this)
        prow.orientation = LinearLayout.HORIZONTAL
        prow.gravity = Gravity.CENTER_VERTICAL
        val pl = LinearLayout(this)
        pl.orientation = LinearLayout.VERTICAL
        pl.addView(Ui.text(this, "LIVE PRICE  (every 1 s)", 9f, Ui.MUTED, true))
        tvPrice = Ui.text(this, "—", 20f, Ui.TEXT, true)
        pl.addView(tvPrice)
        prow.addView(pl, LinearLayout.LayoutParams(0, -2, 1f))
        tvTick = Ui.text(this, "", 10f, Ui.MUTED)
        prow.addView(tvTick)
        pc.addView(prow)
        tvTrade = Ui.text(this, "Price tracking is off", 11f, Ui.MUTED, true)
        pc.addView(tvTrade, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        val lastRow = LinearLayout(this)
        lastRow.orientation = LinearLayout.HORIZONTAL
        lastRow.gravity = Gravity.CENTER_VERTICAL
        val ll = LinearLayout(this)
        ll.orientation = LinearLayout.VERTICAL
        ll.addView(Ui.text(this, "LAST TRADE", 9f, Ui.MUTED, true))
        tvLastRes = Ui.text(this, "—", 22f, Ui.MUTED, true)
        ll.addView(tvLastRes)
        lastRow.addView(ll, LinearLayout.LayoutParams(0, -2, 1f))
        tvHist = Ui.text(this, "", 14f, Ui.MUTED, true)
        lastRow.addView(tvHist)
        pc.addView(lastRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        tvLast = Ui.text(this, "No trade finished yet", 10f, Ui.MUTED)
        pc.addView(tvLast, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        restoreLast()
        adv.addView(pc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // ---- STRATEGY LAB card ----
        val lc = LinearLayout(this)
        lc.orientation = LinearLayout.VERTICAL
        lc.background = Ui.rounded(this, Ui.CARD_DARK, 16, Ui.CARD_STROKE, 1)
        lc.setPadding(dp(12), dp(10), dp(12), dp(10))
        lc.addView(Ui.text(this, "STRATEGY LAB  (scored on every scan)", 9f, Ui.MUTED, true))
        tvLabHead = Ui.text(this, "", 10f, Ui.AMBER, true)
        lc.addView(tvLabHead, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        val rows = ArrayList<TextView>()
        for (st in Strategies.all) {
            val r = Ui.text(this, "", 10f, Ui.TEXT, true)
            r.typeface = Typeface.MONOSPACE
            rows.add(r)
            lc.addView(r, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        }
        labRows = rows
        tvLabNote = Ui.text(this, "", 9f, Ui.MUTED)
        lc.addView(tvLabNote, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        btnUnproven = toggle()
        styleToggle(btnUnproven, "SHOW UNPROVEN", false)
        btnUnproven.setOnClickListener {
            showUnproven = !showUnproven
            styleToggle(btnUnproven, "SHOW UNPROVEN", showUnproven)
        }
        btnReset = toggle()
        btnReset.text = "RESET LAB (hold)"
        btnReset.setTextColor(Ui.MUTED)
        btnReset.background = Ui.rounded(this, Ui.CARD, 14, Ui.CARD_STROKE, 1)
        btnReset.setOnLongClickListener {
            lab.reset()
            refreshLab(lastTfSec ?: 60, lastPayout, "Lab cleared.")
            true
        }
        lc.addView(pair(btnUnproven, btnReset), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        adv.addView(lc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        refreshLab(lastTfSec ?: 60, lastPayout, "Zoom the chart out (40+ candles) so the lab learns faster.")

        btnTrack = toggle()
        btnAuto = toggle()
        styleToggle(btnTrack, "TRACK", false)
        styleToggle(btnAuto, "AUTO", false)
        btnTrack.setOnClickListener { setTracking(!tracking) }
        btnAuto.setOnClickListener { setAuto(!auto) }
        adv.addView(pair(btnTrack, btnAuto), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        btnTrendF = toggle()
        styleToggle(btnTrendF, "TREND FILTER", true)
        btnTrendF.setOnClickListener {
            trendFilter = !trendFilter
            styleToggle(btnTrendF, "TREND FILTER", trendFilter)
            refreshLab(lastTfSec ?: 60, lastPayout, "")
        }
        adv.addView(btnTrendF, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // manual WIN / LOSS (only used when price tracking is off)
        resultRow = LinearLayout(this)
        resultRow.orientation = LinearLayout.HORIZONTAL
        resultRow.gravity = Gravity.CENTER_VERTICAL
        resultRow.visibility = View.GONE
        resultRow.addView(Ui.text(this, "Result?", 11f, Ui.MUTED, true), LinearLayout.LayoutParams(0, -2, 1f))
        fun resBtn(label: String, color: Int, bg: String, code: String): TextView {
            val b = Ui.text(this, label, 12f, color, true)
            b.gravity = Gravity.CENTER
            b.setPadding(dp(16), dp(7), dp(16), dp(7))
            b.background = Ui.rounded(this, Color.parseColor(bg), 12, color, 1)
            b.isClickable = true
            b.setOnClickListener {
                log.setResult(pendingId, code)
                showLast(code, "marked by hand")
                resultRow.visibility = View.GONE
                tvStats.text = log.summary()
            }
            return b
        }
        resultRow.addView(resBtn("WIN", Ui.GREEN, "#2222C55E", "W"), LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(6) })
        resultRow.addView(resBtn("LOSS", Ui.RED, "#22F43F5E", "L"), LinearLayout.LayoutParams(-2, -2))
        panel.addView(resultRow, panel.indexOfChild(tvStatus) + 1, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // footer
        tvStats = Ui.text(this, log.summary(), 10f, Ui.GREEN, true)
        adv.addView(tvStats, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        adv.addView(
            Ui.text(this, "Win % = how often this strategy was right in the STRATEGY LAB. Break-even depends on the payout. Demo only.", 9f, Ui.MUTED),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
        )

        panel.addView(adv, LinearLayout.LayoutParams(-1, -2))

        panelLp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * PANEL_WIDTH).toInt(), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = dp(6); y = dp(110) }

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

    private fun cycleTf() {
        val i = tfChoices.indexOf(lockedTf ?: lastTfSec ?: 60)
        lockedTf = tfChoices[(i + 1) % tfChoices.size]
        vTf.text = tfLabel(lockedTf!!) + " (manual)"
        vTf.setTextColor(Ui.AMBER)
        updateEntry(lockedTf!!)
        refreshSimple()
    }

    private fun autoTf() {
        lockedTf = null
        vTf.text = "auto"
        vTf.setTextColor(Ui.CYAN)
        updateEntry(lastTfSec ?: 60)
        refreshSimple()
    }

    private fun setLine(tv: TextView, label: String, value: String, valueColor: Int = Color.WHITE, suffix: String = "") {
        val sb = SpannableStringBuilder(label)
        sb.setSpan(ForegroundColorSpan(Color.parseColor("#54D1AF")), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val st = sb.length
        sb.append(value)
        sb.setSpan(ForegroundColorSpan(valueColor), st, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (suffix.isNotEmpty()) {
            val s2 = sb.length
            sb.append(suffix)
            sb.setSpan(ForegroundColorSpan(Ui.AMBER), s2, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tv.text = sb
    }

    private fun tfWords(sec: Int) = when {
        sec < 60 -> "$sec Seconds"
        sec < 3600 -> "${sec / 60} Minute" + (if (sec / 60 == 1) "" else "s")
        else -> "${sec / 3600} Hour" + (if (sec / 3600 == 1) "" else "s")
    }

    /** Fills the six Pixer-style lines from the current state. */
    private fun refreshSimple() {
        if (!::sAsset.isInitialized) return
        setLine(sAsset, "Asset: ", vAsset.text.toString(), if (vAsset.text.toString() == "Not found") Ui.AMBER else Color.WHITE)
        setLine(sPayout, "Payout: ", vPayout.text.toString(), if (vPayout.text.toString() == "Not found") Ui.AMBER else Color.WHITE)

        val dir = tvDir.text.toString().replace("▲", "").replace("▼", "").trim()
        val hasSignal = dir == "UP" || dir == "DOWN"
        setLine(sDir, "Direction: ", if (hasSignal) dir else if (dir == "NEUTRAL") "No signal" else "—",
            if (hasSignal) tvDir.currentTextColor else Ui.AMBER)
        setLine(sWin, "Win rate: ", if (hasSignal) tvPct.text.toString() + (lastPickName?.let { "  ($it)" } ?: "") else "—")

        val e = tvEntry.text.toString().removePrefix("ENTRY").trim()
        val left = ((entryEpoch - System.currentTimeMillis()) / 1000L).toInt()
        val cd = if (entryEpoch > 0L && left >= 0) "   in %02d:%02d".format(left / 60, left % 60) else ""
        setLine(sEntry, "Entry Time: ", if (e.isEmpty() || e == "—") "—" else "$e (${tzLabel(lastTzUsed)})", Color.WHITE, cd)

        setLine(sTf, "Timeframe: ", tfWords(lockedTf ?: lastTfSec ?: 60) + (if (lockedTf != null) " (manual)" else ""))
    }

    private fun setBusy(b: Boolean) {
        busy = b
        btnAnalyze.text = if (b) "Analyzing…" else "Analyze screenshot"
        btnAnalyze.alpha = if (b) 0.6f else 1f
    }

    // ===================== Switches =====================

    private fun setTracking(on: Boolean) {
        tracking = on
        styleToggle(btnTrack, "TRACK", on)
        handler.removeCallbacks(priceTick)
        if (on) {
            noPrice = 0
            handler.post(priceTick)
            tvStatus.text = "Tracking the price every second. Trades are settled automatically."
            resultRow.visibility = View.GONE
        } else {
            trades.clear()
            tvPrice.setTextColor(Ui.TEXT)
            tvTick.text = ""
            tvStatus.text = "Price tracking off. Use WIN / LOSS to mark results by hand."
            if (auto) setAuto(false)
        }
        updateTradeText()
    }

    private fun setAuto(on: Boolean) {
        auto = on
        styleToggle(btnAuto, "AUTO", on)
        handler.removeCallbacks(autoRun)
        if (on) {
            if (!tracking) setTracking(true)      // results need the price feed
            tvStatus.text = "AUTO: a signal is made ~5 s before every trade start."
            scheduleAuto()
        }
    }

    // ===================== Ticker: countdowns =====================

    private val tick = object : Runnable {
        override fun run() {
            if (entryEpoch > 0L) {
                val s = ((entryEpoch - System.currentTimeMillis()) / 1000L).toInt()
                if (s >= 0) {
                    tvCount.text = "in %02d:%02d".format(s / 60, s % 60)
                    tvCount.setTextColor(if (s <= 10) Ui.GREEN else Ui.AMBER)
                } else {
                    tvCount.text = "started"
                    tvCount.setTextColor(Ui.MUTED)
                }
            }
            updateTradeText()
            refreshSimple()
            handler.postDelayed(this, 500)
        }
    }

    // ===================== Price tracking (every 1 second) =====================

    private val priceTick = object : Runnable {
        override fun run() {
            if (!tracking) return
            handler.postDelayed(this, 1000)
            if (busy || priceBusy) return                      // an analysis is using the screen right now
            val ts = System.currentTimeMillis()
            val img = reader?.acquireLatestImage()
            if (img == null) {
                // screen did not change since the last frame, so the price did not change either
                val last = samples.lastOrNull()
                if (last != null && ts - last.ts < 6_000L) onPrice(ts, last.s)
                return
            }
            val strip = try { extractStrip(img) } finally { img.close() }
            priceBusy = true
            priceWorker.execute {
                val s = runCatching { PriceReader.read(strip) }.getOrNull()
                handler.post { priceBusy = false; onPrice(ts, s) }
            }
        }
    }

    /** Copies only the price-axis strip out of the frame (cheap enough to do every second). */
    private fun extractStrip(img: Image): Bitmap {
        val pl = img.planes[0]
        val buf = pl.buffer
        val rs = pl.rowStride
        val ps = pl.pixelStride
        val x0 = (img.width * STRIP_LEFT).toInt()
        val y0 = (img.height * STRIP_TOP).toInt()
        val y1 = (img.height * STRIP_BOTTOM).toInt()
        val w = img.width - x0
        val h = y1 - y0
        val bytes = ByteArray(w * h * 4)
        for (row in 0 until h) {
            buf.position((y0 + row) * rs + x0 * ps)
            buf.get(bytes, row * w * 4, w * 4)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
        return bmp
    }

    private fun onPrice(ts: Long, s: String?) {
        if (!tracking) return
        val v = s?.toDoubleOrNull()
        if (s == null || v == null) {
            noPrice++
            tvTick.text = "no price"
            if (noPrice >= 3) tvStatus.text = "Price tag not found. Keep the blue price tag on the right edge uncovered (drag the panel left)."
            return
        }
        val prev = samples.lastOrNull()
        // reject OCR misreads: a >2% jump inside a few seconds is not a real tick
        if (prev != null && ts - prev.ts < 15_000L && abs(v - prev.v) / prev.v > 0.02) { tvTick.text = "ignored"; return }
        noPrice = 0
        samples.addLast(Sample(ts, v, s))
        while (samples.isNotEmpty() && ts - samples.first().ts > 20 * 60_000L) samples.removeFirst()

        tvPrice.text = s
        tvPrice.setTextColor(when {
            prev == null || v == prev.v -> Ui.TEXT
            v > prev.v -> Ui.GREEN
            else -> Ui.RED
        })
        tvTick.text = if (prev == null || v == prev.v) "•" else if (v > prev.v) "▲" else "▼"
        processTrades(ts)
    }

    private fun nearest(ts: Long): Sample? =
        samples.minByOrNull { abs(it.ts - ts) }?.takeIf { abs(it.ts - ts) <= 2_500L }

    private fun processTrades(now: Long) {
        val it = trades.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (t.sp == null && now >= t.startMs) t.sp = nearest(t.startMs)
            if (t.ep == null && now >= t.endMs) t.ep = nearest(t.endMs)
            when {
                t.sp != null && t.ep != null -> { settle(t); it.remove() }
                now > t.endMs + 6_000L -> {                    // missing price data: cannot decide
                    log.setResult(t.logId, "?")
                    showLast("?", "${t.dir}  price missing around start/end, mark it by hand")
                    it.remove()
                }
            }
        }
        updateTradeText()
    }

    private fun settle(t: Trade) {
        val sp = t.sp!!; val ep = t.ep!!
        val diff = ep.v - sp.v
        val res = when {
            diff == 0.0 -> "T"
            (diff > 0) == (t.dir == "UP") -> "W"
            else -> "L"
        }
        log.setResult(t.logId, res)
        log.setPrices(t.logId, sp.s, ep.s)
        val dec = sp.s.substringAfter('.', "").length
        val d = String.format(Locale.US, "%+." + dec + "f", diff)
        showLast(res, "${t.dir}   ${sp.s} → ${ep.s}   ($d)")
        tvStats.text = log.summary()
    }

    private fun resWord(r: String) = when (r) { "W" -> "WIN ✓"; "L" -> "LOSS ✗"; "T" -> "TIE"; else -> "NOT SETTLED" }
    private fun resColor(r: String) = when (r) { "W" -> Ui.GREEN; "L" -> Ui.RED; "T" -> Ui.AMBER; else -> Ui.MUTED }

    private fun renderHist() {
        val sb = SpannableStringBuilder()
        for (h in history) {
            val st = sb.length
            sb.append("● ")
            sb.setSpan(ForegroundColorSpan(resColor(h)), st, st + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tvHist.text = sb
    }

    /** Shows the result of the trade that just finished, big, plus the last 8 results as coloured dots. */
    private fun showLast(res: String, info: String) {
        tvLastRes.text = resWord(res)
        tvLastRes.setTextColor(if (res == "?") Ui.AMBER else resColor(res))
        tvLast.text = info
        tvLast.setTextColor(Ui.MUTED)
        history.add(res)
        while (history.size > 8) history.removeAt(0)
        renderHist()
    }

    private fun restoreLast() {
        history.clear()
        history.addAll(log.recent(8))
        renderHist()
        val last = history.lastOrNull { it != "?" } ?: return
        tvLastRes.text = resWord(last)
        tvLastRes.setTextColor(resColor(last))
        tvLast.text = "from the previous session"
    }

    private fun fmt(sec: Long): String { val s = max(0L, sec); return "%02d:%02d".format(s / 60, s % 60) }

    private fun updateTradeText() {
        if (!tracking) {
            tvTrade.text = "Price tracking is off"
            tvTrade.setTextColor(Ui.MUTED)
            return
        }
        val t = trades.firstOrNull()
        if (t == null) {
            tvTrade.text = "No open trade"
            tvTrade.setTextColor(Ui.MUTED)
            return
        }
        val now = System.currentTimeMillis()
        val arrow = if (t.dir == "UP") "▲" else "▼"
        tvTrade.setTextColor(if (t.dir == "UP") Ui.GREEN else Ui.RED)
        tvTrade.text = if (now < t.startMs)
            "TRADE ${t.dir} $arrow  starts in ${fmt((t.startMs - now) / 1000)}"
        else
            "TRADE ${t.dir} $arrow  open @ ${t.sp?.s ?: "…"}  •  ends in ${fmt((t.endMs - now) / 1000)}"
    }

    // ===================== Auto mode =====================

    private val autoRun = Runnable { if (auto) analyze() }

    /** Time until the next screenshot: CAPTURE_LEAD_MS before the next candle/trade start, on the platform clock. */
    private fun nextAutoDelay(): Long {
        if (lastCapMs <= 0L) return 500L                       // first run also syncs the platform clock
        val now = System.currentTimeMillis()
        val tfMs = (lockedTf ?: lastTfSec ?: 60) * 1000L
        val platNowMs = lastPlatSec * 1000L + (now - lastCapMs)
        val nextStart = (platNowMs / tfMs + 1) * tfMs
        var delay = (nextStart - CAPTURE_LEAD_MS) - platNowMs
        if (delay < 1_000L) delay += tfMs
        return delay
    }

    private fun scheduleAuto(retryMs: Long? = null) {
        handler.removeCallbacks(autoRun)
        if (!auto) return
        handler.postDelayed(autoRun, retryMs ?: nextAutoDelay())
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

        // 1) read the text (time axis, asset ...)  2) find the volume strip  3) candles above it  4) volume per candle  5) CWRV rules
        ScreenReader.read(bmp) { info ->
            worker.execute {
                val pane = VolumeExtractor.findPane(bmp, info.axisTop)
                val candles = CandleExtractor.extract(bmp, VolumeExtractor.candleRegion(bmp, pane))
                val spacing = medianSpacing(candles)
                val vols = VolumeExtractor.extract(bmp, candles, pane)
                val trend = Trend.analyze(candles)
                handler.post {
                    render(info, candles, vols, capMs, spacing, trend)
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

    private fun render(info: ScreenInfo, candles: List<Candle>, vols: List<Float?>, capMs: Long, spacing: Float?, trend: Trend.Result) {
        val n = candles.size
        info.asset?.let { lastAsset = it }
        info.payout?.let { lastPayout = it }
        info.tzMin?.let { lastTzMin = it }

        // timeframe: text on screen first, otherwise measured from candle spacing vs the time axis
        val chartTf = if (info.pxPerSec != null && spacing != null) snapTf(spacing / info.pxPerSec) else null
        val detTf = info.tfSec ?: chartTf
        detTf?.let { lastTfSec = it }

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

        // keep the platform clock in sync (used by the entry time and by auto mode)
        lastCapMs = capMs
        lastTzUsed = tzMin
        lastPlatSec = info.clockSec ?: (((capMs + tzMin * 60_000L) / 1000L) % 86_400L).toInt()

        tvTrend.text = "TREND  ${trend.label}" + (if (trendFilter) "" else "   (filter off)")
        tvTrend.setTextColor(when { trend.dir > 0 -> Ui.GREEN; trend.dir < 0 -> Ui.RED; else -> Ui.AMBER })

        // ---- STRATEGY LAB: score every strategy on the candles on screen, then show a signal only from a proven one ----
        val payout = info.payout ?: lastPayout
        var sig: Signal? = null
        var labNote = ""
        if (n >= 5) {
            val openSec = (lastPlatSec / tfSec) * tfSec               // open of the newest (forming) candle, platform clock
            val phase = lastPlatSec - openSec
            val dayIdx = Math.floorDiv(capMs + tzMin * 60_000L, 86_400_000L)
            if (phase >= 3 && phase <= tfSec - 1) {
                val added = lab.walkForward(candles, vols, tfSec, dayIdx * 86_400L + openSec)
                labNote = "+$added new results from this scan."
            } else labNote = "Not scoring this scan (a candle was just opening or closing)."
            val pick = lab.pick(Strategies.live(candles, vols), tfSec, payout, trendFilter, showUnproven)
            lastPickName = if (pick.signal != null) pick.strategy else null
            sig = pick.signal ?: Signal("NEUTRAL", 0, listOf(pick.message))
        }
        refreshLab(tfSec, payout, labNote)

        if (sig == null) {
            tvDir.text = "—"; tvDir.setTextColor(Ui.MUTED)
            tvPct.text = "—"
            setBar(0, Ui.MUTED)
            tvWhy.text = ""
            tvStatus.text = "Only $n candles found (need at least 5). Zoom the chart out or adjust Config in CandleExtractor.kt."
            resultRow.visibility = View.GONE
            scheduleAuto(10_000L)
            return
        }

        updateEntry(tfSec)

        val color = when (sig.direction) { "UP" -> Ui.GREEN; "DOWN" -> Ui.RED; else -> Ui.MUTED }
        tvDir.text = when (sig.direction) { "UP" -> "UP ▲"; "DOWN" -> "DOWN ▼"; else -> "NEUTRAL" }
        tvDir.setTextColor(color)
        tvPct.text = "${sig.strength}%"
        setBar(sig.strength, color)
        tvWhy.text = "$n candles  •  " + sig.reasons.joinToString("  •  ")
        tvStatus.text = if (info.clockSec == null) "Platform clock not read, used device time." else "Synced to platform clock."
        if (sig.direction == "NEUTRAL") tvStatus.text = sig.reasons.firstOrNull() ?: "No CWRV setup."
        else {
            val left = (entryEpoch - capMs) / 1000L
            if (left > 15L) tvStatus.text = "Last candle is still forming (${left}s left). Signals are most reliable in the last 5-10 s."
        }

        if (sig.direction != "NEUTRAL") {
            val dup = trades.any { abs(it.startMs - entryEpoch) < 2_000L }
            if (dup) {
                tvStatus.text = "A trade for this candle is already tracked."
            } else {
                pendingId = log.add(sig.direction, sig.strength)
                if (tracking) {
                    // trade starts at the next candle open and lasts one timeframe
                    trades.add(Trade(pendingId, sig.direction, entryEpoch, entryEpoch + tfSec * 1000L))
                    resultRow.visibility = View.GONE
                } else resultRow.visibility = View.VISIBLE
            }
        } else resultRow.visibility = View.GONE
        tvStats.text = log.summary()
        updateTradeText()
        scheduleAuto()
    }

    /** Entry time + countdown from the last capture (also used when the timeframe is changed by hand). */
    private fun updateEntry(tfSec: Int) {
        if (lastCapMs <= 0L) return
        val nextSec = (lastPlatSec / tfSec + 1) * tfSec
        entryEpoch = lastCapMs + (nextSec - lastPlatSec) * 1000L
        val hh = (nextSec / 3600) % 24; val mm = (nextSec / 60) % 60; val ss = nextSec % 60
        val clockTxt = if (tfSec < 60) "%02d:%02d:%02d".format(hh, mm, ss) else "%02d:%02d".format(hh, mm)
        tvEntry.text = "ENTRY  $clockTxt"
    }

    private fun refreshLab(tfSec: Int, payout: Int?, note: String) {
        if (!::labRows.isInitialized) return
        val variant = if (trendFilter) 1 else 0
        val be = Lab.breakeven(payout ?: 80)
        tvLabHead.text = "Break-even %.1f%% at %s payout  •  %s%s".format(
            be * 100, if (payout != null) "$payout%" else "80% (assumed)", tfLabel(tfSec), if (trendFilter) "  •  trend filter on" else "")
        for ((i, s) in Strategies.all.withIndex()) {
            val st = lab.stat(s.name, variant, tfSec)
            val pct = if (st.n == 0) "  -" else "%3d".format(Math.round(st.rate * 100).toInt())
            val (status, color) = when {
                lab.isProven(st, be) -> "PROVEN ✓" to Ui.GREEN
                st.n < 30 -> "testing" to Ui.MUTED
                st.rate < be -> "below BE" to Ui.RED
                else -> "unproven" to Ui.AMBER
            }
            labRows[i].text = "${s.name.padEnd(11)} n=${st.n.toString().padStart(4)} ${pct}%  $status"
            labRows[i].setTextColor(color)
        }
        if (note.isNotEmpty()) tvLabNote.text = note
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
        worker.shutdown(); priceWorker.shutdown()
        super.onDestroy()
    }
}
