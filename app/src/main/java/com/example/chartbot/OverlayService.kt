package com.example.chartbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private lateinit var log: SignalLog
    private lateinit var root: LinearLayout
    private lateinit var lp: WindowManager.LayoutParams

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var etAsset: EditText
    private lateinit var etPayout: EditText
    private lateinit var tvDir: TextView
    private lateinit var tvStrength: TextView
    private lateinit var tvEntry: TextView
    private lateinit var tvInfo: TextView
    private lateinit var tvStats: TextView
    private lateinit var btnTf: Button
    private lateinit var resultRow: LinearLayout

    private var timeframeMin = 1
    private var pendingId = -1
    private var capW = 0
    private var capH = 0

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
        buildOverlay()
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

    // ---------------- UI ----------------

    private fun tv(text: String, size: Float = 14f, color: Int = Color.WHITE) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color)
    }

    private fun buildOverlay() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#E6101826"))
            setPadding(28, 20, 28, 20)
        }

        // title bar = drag handle + close
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val title = tv("CHART ANALYZER", 16f, Color.parseColor("#FF3D9A")).apply {
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val close = Button(this).apply { text = "X"; setOnClickListener { stopSelf() } }
        bar.addView(title); bar.addView(close)
        root.addView(bar)

        etAsset = EditText(this).apply { setText("USD/BRL (OTC)"); setTextColor(Color.WHITE); textSize = 14f }
        etPayout = EditText(this).apply { setText("86%"); setTextColor(Color.WHITE); textSize = 14f }
        tvDir = tv("Direction: -", 18f)
        tvStrength = tv("Signal strength: -")
        tvEntry = tv("Entry Time: -")
        btnTf = Button(this).apply {
            text = "Timeframe: 1 Minute"
            setOnClickListener {
                timeframeMin = if (timeframeMin == 1) 5 else 1
                text = "Timeframe: $timeframeMin Minute"
            }
        }
        tvInfo = tv("", 12f, Color.LTGRAY)
        tvStats = tv(log.summary(), 12f, Color.parseColor("#7DFFB3"))

        val go = Button(this).apply {
            text = "Analyze screenshot"
            setOnClickListener { analyze() }
        }

        resultRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        listOf("WIN" to "W", "LOSS" to "L").forEach { (label, code) ->
            resultRow.addView(Button(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                setOnClickListener {
                    log.setResult(pendingId, code)
                    resultRow.visibility = View.GONE
                    tvStats.text = log.summary()
                }
            })
        }

        listOf(tv("Asset:", 12f, Color.LTGRAY), etAsset, tv("Payout:", 12f, Color.LTGRAY), etPayout,
            tvDir, tvStrength, tvEntry, btnTf, tvInfo, go, resultRow, tvStats)
            .forEach { root.addView(it) }

        lp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(), -2,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 20; y = 700 }

        // drag by the title
        var sx = 0; var sy = 0; var tx = 0f; var ty = 0f
        title.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = sx + (e.rawX - tx).toInt(); lp.y = sy + (e.rawY - ty).toInt()
                    wm.updateViewLayout(root, lp)
                }
            }
            true
        }
        // EditTexts need focus to type; allow it only while tapping them
        val focusOn = View.OnTouchListener { v, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                wm.updateViewLayout(root, lp)
            }
            false
        }
        etAsset.setOnTouchListener(focusOn); etPayout.setOnTouchListener(focusOn)

        wm.addView(root, lp)
    }

    // ---------------- Capture + analysis ----------------

    private fun analyze() {
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        wm.updateViewLayout(root, lp)
        root.visibility = View.INVISIBLE            // so the panel is not in the screenshot
        handler.postDelayed({ grab(0) }, 300)
    }

    private fun grab(attempt: Int) {
        val img = reader?.acquireLatestImage()
        if (img == null) {
            if (attempt < 8) handler.postDelayed({ grab(attempt + 1) }, 150)
            else { root.visibility = View.VISIBLE; tvInfo.text = "No frame captured, try again" }
            return
        }
        val bmp = toBitmap(img)
        img.close()
        root.visibility = View.VISIBLE
        tvInfo.text = "Analyzing..."

        worker.execute {
            val candles = CandleExtractor.extract(bmp)
            val sig = Analyzer.analyze(candles)
            handler.post { render(sig, candles.size) }
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val p = img.planes[0]
        val rowPad = p.rowStride - p.pixelStride * img.width
        val wide = Bitmap.createBitmap(img.width + rowPad / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
        wide.copyPixelsFromBuffer(p.buffer)
        return Bitmap.createBitmap(wide, 0, 0, img.width, img.height)
    }

    private fun render(sig: Signal?, n: Int) {
        if (sig == null) {
            tvDir.text = "Direction: -"; tvStrength.text = "Signal strength: -"
            tvInfo.text = "Only $n candles found (need 12+). Zoom the chart out or adjust Config in CandleExtractor.kt."
            return
        }
        tvDir.text = "Direction: ${sig.direction}"
        tvDir.setTextColor(when (sig.direction) {
            "UP" -> Color.parseColor("#3DDC84"); "DOWN" -> Color.parseColor("#FF5A4D"); else -> Color.LTGRAY
        })
        tvStrength.text = "Signal strength: ${sig.strength}%  (indicator agreement, not win probability)"

        val cal = Calendar.getInstance().apply {
            add(Calendar.MINUTE, 1); set(Calendar.SECOND, 0)
        }
        tvEntry.text = "Entry Time: ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(cal.time)}"
        tvInfo.text = "$n candles | " + sig.reasons.joinToString(", ")

        if (sig.direction != "NEUTRAL") {
            pendingId = log.add(sig.direction, sig.strength)
            resultRow.visibility = View.VISIBLE
        }
        tvStats.text = log.summary()
    }

    override fun onDestroy() {
        runCatching { wm.removeView(root) }
        display?.release(); reader?.close(); projection?.stop()
        worker.shutdown()
        super.onDestroy()
    }
}
