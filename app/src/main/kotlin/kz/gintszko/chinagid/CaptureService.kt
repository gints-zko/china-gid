package kz.gintszko.chinagid

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.FrameLayout
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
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
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Живой эфир: MediaProjection + плавающий кружок + плашка с вердиктом.
 * Тап по кружку — разбор кадра, долгое нажатие — авто-радар.
 */
class CaptureService : Service() {

    companion object {
        var instance: CaptureService? = null
        @Volatile var cfg: JSONObject = JSONObject()
        private const val CHANNEL = "pdd_capture"
        private const val AUTO_PERIOD_MS = 3000L

        fun stop(ctx: Context) {
            val i = instance
            if (i != null) i.shutdown() else ctx.stopService(Intent(ctx, CaptureService::class.java))
        }

        /** Реальный статус службы: радар запущен и держит захват экрана. */
        fun isRunning(): Boolean = instance?.projection != null
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var wm: WindowManager

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var latest: Image? = null
    private var width = 0
    private var height = 0

    private var bubble: TextView? = null
    private var trBubble: TextView? = null
    private var plaqueView: View? = null
    private var areaView: View? = null
    private var lastCrop: Rect? = null
    private var trWaiting = false
    private var trSeenTs = 0L
    private var trLastTs = 0L
    private var trChangeAt = 0L
    private var trPending = false
    private var panel: View? = null
    private var autoOn = false
    private var waiting = false
    private var lastTs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") {
            // кнопка «⏹ Выключить» в шторке: без открытия окна приложения
            shutdown()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startInForeground()

        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("data", Intent::class.java)
        else intent?.getParcelableExtra("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            // Android 14+: колбэк нужно зарегистрировать до createVirtualDisplay
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }
            }, main)
            projection = p
            setupDisplay(p)
            if (cfg.length() == 0) try { cfg = JSONObject(getSharedPreferences("china_gid", 0).getString("icons", "{}") ?: "{}") } catch (e: Exception) { }
            refreshIcons()
            QuickTileService.refresh(this)
        } catch (e: Exception) {
            Toast.makeText(this, L("Не удалось начать захват экрана", "Экранды түсіруді бастау мүмкін болмады"), Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Мгновенное выключение: значки, зона, захват, служба, плитка. */
    fun shutdown() {
        main.post {
            hideZone()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) { }
            stopSelf()
        }
    }

    /** Язык интерфейса (ru/kk), который передаёт веб-часть через мост. */
    private fun L(ru: String, kk: String): String =
        if (getSharedPreferences("china_gid", 0).getString("lang", "ru") == "kk") kk else ru

    private var zone: TextView? = null
    private fun showZone() {
        if (zone != null) return
        val z = TextView(this).apply {
            text = L("✕ Выключить радар", "✕ Радарды өшіру")
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setBackgroundColor(Color.argb(200, 220, 38, 38))
        }
        val lp = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, dp(96), Gravity.BOTTOM or Gravity.START)
        try { wm.addView(z, lp); zone = z } catch (e: Exception) { }
    }
    private fun hideZone() {
        zone?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        zone = null
    }
    private fun inZone(rawY: Float) = rawY > resources.displayMetrics.heightPixels - dp(110)

    fun refreshLang() { if (projection != null) try { startInForeground() } catch (e: Exception) { } }

    private fun startInForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, L("Радар экрана", "Экран радары"), NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(
            this, 0, Intent(this, CaptureService::class.java).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Китай-Гид")
            .setContentText(L("Радар экрана включён", "Экран радары қосулы"))
            .setOngoing(true)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(Notification.Action.Builder(
                Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), L("⏹ Выключить", "⏹ Өшіру"), stopIntent).build())
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    @Suppress("DEPRECATION")
    private fun setupDisplay(p: MediaProjection) {
        val m = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(m)
        width = m.widthPixels
        height = m.heightPixels
        val r = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        // держим последний кадр: если экран не меняется, новых кадров не будет
        r.setOnImageAvailableListener({ rd ->
            val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
            latest?.close()
            latest = img
        }, main)
        reader = r
        display = p.createVirtualDisplay("pdd_radar", width, height, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, main)
        main.postDelayed(autoTick, AUTO_PERIOD_MS)
        main.postDelayed(trTick, 500)
    }

    // ---------- кадры ----------
    private fun release(mode: String) {
        if (mode.startsWith("tr")) { trWaiting = false; trBubble?.text = cfg.optString("gT", "译") }
        else { waiting = false; setBubble(idleGlyph()) }
    }

    private fun grab(mode: String, crop: Rect? = null) {
        val img = latest
        if (img == null) {
            Toast.makeText(this, L("Кадр ещё не готов, попробуйте ещё раз", "Кадр әлі дайын емес, қайталап көріңіз"), Toast.LENGTH_SHORT).show()
            showBubbleAgain(); release(mode)
            return
        }
        if (mode.startsWith("tr")) lastCrop = crop else lastTs = img.timestamp
        val plane = img.planes[0]
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val bmp = Bitmap.createBitmap(rowStride / pixelStride, height, Bitmap.Config.ARGB_8888)
        plane.buffer.rewind()
        bmp.copyPixelsFromBuffer(plane.buffer)
        val w = width
        val h = height
        worker.execute {
            try {
                var src = Bitmap.createBitmap(bmp, 0, 0, w, h)
                if (crop != null) {
                    val cx = crop.left.coerceIn(0, w - 2); val cy = crop.top.coerceIn(0, h - 2)
                    val cw = crop.width().coerceIn(2, w - cx); val ch = crop.height().coerceIn(2, h - cy)
                    src = Bitmap.createBitmap(src, cx, cy, cw, ch)
                    lastCrop = Rect(cx, cy, cx + cw, cy + ch)
                }
                val k = minOf(1f, 1920f / maxOf(src.width, src.height))
                val scaled = Bitmap.createScaledBitmap(src, (src.width * k).toInt(), (src.height * k).toInt(), true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 90, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                main.post {
                    showBubbleAgain()
                    val act = MainActivity.instance
                    if (act == null) {
                        Toast.makeText(this, L("Откройте приложение «Китай-Гид» и повторите", "«Китай-Гид» қолданбасын ашып, қайталаңыз"), Toast.LENGTH_LONG).show()
                        release(mode)
                    } else {
                        if (mode.startsWith("tr")) trBubble?.text = "⏳" else setBubble("⏳")
                        act.sendFrameToWeb(b64, mode)
                        main.postDelayed({ if (if (mode.startsWith("tr")) trWaiting else waiting) { release(mode); settleTr() } }, 60_000)
                    }
                }
            } catch (e: Exception) {
                main.post { showBubbleAgain(); release(mode) }
            }
        }
    }

    private fun showBubbleAgain() { bubble?.visibility = View.VISIBLE; trBubble?.visibility = View.VISIBLE }
    private fun hideBubbles() { bubble?.visibility = View.INVISIBLE; trBubble?.visibility = View.INVISIBLE }
    private fun idleGlyph() = if (autoOn) "📡" else cfg.optString("gR", "🎯").ifBlank { "🎯" }

    private fun tapCapture() {
        if (waiting) return
        waiting = true
        // прячем кружок и плашку, чтобы они не попали в кадр
        hideBubbles()
        panel?.visibility = View.INVISIBLE
        plaqueView?.visibility = View.INVISIBLE
        main.postDelayed({ grab("tap") }, 250)
        main.postDelayed({ panel?.visibility = View.VISIBLE; plaqueView?.visibility = View.VISIBLE }, 400)
    }

    private val autoTick = object : Runnable {
        override fun run() {
            val img = latest
            // не снимаем, пока висит плашка или идёт анализ; снимаем только изменившийся экран
            if (autoOn && !waiting && panel == null && img != null && img.timestamp != lastTs) {
                waiting = true
                grab("auto")
            }
            main.postDelayed(this, AUTO_PERIOD_MS)
        }
    }

    // ---------- оверлей ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun overlayParams(w: Int, h: Int, gravity: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT).apply { this.gravity = gravity }

    private fun setBubble(text: String) { bubble?.text = text }

    private fun cssColor(v: String, def: Int): Int = try {
        if (v.startsWith("rgb")) { val n = Regex("\\d+").findAll(v).map { it.value.toInt() }.toList(); Color.rgb(n[0], n[1], n[2]) } else Color.parseColor(v)
    } catch (e: Exception) { def }

    private fun makeBubble(glyph: String, startY: Int, base: Int, onTap: () -> Unit, onLong: () -> Unit): TextView {
        val size = dp(cfg.optInt("size", 56).coerceIn(40, 80))
        val b = TextView(this).apply {
            text = glyph
            textSize = size / resources.displayMetrics.density * 0.42f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = when (cfg.optString("font")) { "serif" -> Typeface.SERIF; "mono" -> Typeface.MONOSPACE; else -> Typeface.DEFAULT_BOLD }
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(base); setStroke(dp(2), Color.WHITE) }
            alpha = cfg.optInt("alpha", 92) / 100f
        }
        val lp = overlayParams(size, size, Gravity.TOP or Gravity.START).apply { x = dp(8); y = dp(startY) }
        var downX = 0f; var downY = 0f; var startX = 0; var startYY = 0; var downAt = 0L; var moved = false; var homeX = lp.x
        val hide = Runnable {
            if (cfg.optBoolean("edge", true) && b.isAttachedToWindow) {
                homeX = lp.x
                lp.x = if (lp.x + size / 2 < width / 2) -size * 55 / 100 else width - size * 45 / 100
                b.alpha = 0.55f; try { wm.updateViewLayout(b, lp) } catch (e: Exception) { }
            }
        }
        b.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    main.removeCallbacks(hide)
                    if (b.alpha < 0.6f) { lp.x = homeX.coerceIn(0, width - size); b.alpha = cfg.optInt("alpha", 92) / 100f; wm.updateViewLayout(v, lp) }
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startYY = lp.y
                    downAt = System.currentTimeMillis(); moved = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - downX) > dp(8) || abs(e.rawY - downY) > dp(8)) moved = true
                    if (moved) {
                        showZone()
                        zone?.alpha = if (inZone(e.rawY)) 1f else 0.7f
                        lp.x = startX + (e.rawX - downX).toInt()
                        lp.y = startYY + (e.rawY - downY).toInt()
                        wm.updateViewLayout(v, lp)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved && inZone(e.rawY)) { hideZone(); shutdown(); return@setOnTouchListener true }
                    hideZone()
                    if (!moved) { if (System.currentTimeMillis() - downAt >= 600) onLong() else onTap() }
                    else {
                        // примагничивание к ближайшему боковому краю
                        homeX = if (lp.x + size / 2 < width / 2) dp(4) else width - size - dp(4)
                        lp.x = homeX
                        lp.y = lp.y.coerceIn(dp(24), resources.displayMetrics.heightPixels - size - dp(120))
                        try { wm.updateViewLayout(v, lp) } catch (ex: Exception) { }
                    }
                    main.postDelayed(hide, if (moved) 900 else 3500)
                    true
                }
                else -> false
            }
        }
        wm.addView(b, lp)
        main.postDelayed(hide, 3500)
        return b
    }

    fun applyConfig(json: String) {
        try { cfg = JSONObject(json) } catch (e: Exception) { return }
        main.post { if (projection != null) refreshIcons() }
    }

    private fun refreshIcons() {
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        trBubble?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        bubble = null; trBubble = null
        val vip = cfg.optBoolean("premium")
        val rc = if (vip) cssColor(cfg.optString("color"), Color.parseColor("#FF5A3C")) else Color.parseColor("#FF5A3C")
        val tc = if (vip) cssColor(cfg.optString("color"), Color.parseColor("#3B82F6")) else Color.parseColor("#3B82F6")
        if (cfg.optBoolean("radar", true)) bubble = makeBubble(idleGlyph(), 220, rc, { tapCapture() }, { toggleAuto() })
        if (cfg.optBoolean("tr", false)) trBubble = makeBubble(cfg.optString("gT", "译").ifBlank { "译" }, 300, tc, { tapTranslate(null, "tr") }, { longTr() })
        if (bubble == null && trBubble == null) Toast.makeText(this, L("Оба значка выключены: включите их во вкладке «Перевод»", "Екі белгіше де өшірулі: оларды «Аударма» бетінде қосыңыз"), Toast.LENGTH_LONG).show()
    }

    // ---------- перевод ----------
    private fun tapTranslate(crop: Rect?, mode: String) {
        if (trWaiting) return
        trWaiting = true
        dismissPlaques(false)
        hideBubbles()
        panel?.visibility = View.INVISIBLE
        main.postDelayed({ grab(mode, crop) }, 280)
        main.postDelayed({ panel?.visibility = View.VISIBLE }, 450)
    }

    private fun settleTr() {
        main.postDelayed({ latest?.let { trSeenTs = it.timestamp; trLastTs = it.timestamp }; trPending = false }, 900)
    }

    private val trTick = object : Runnable {
        override fun run() {
            val img = latest
            val d = cfg.optInt("delay", 0)
            if (d > 0 && cfg.optBoolean("premium") && trBubble != null && img != null) {
                if (img.timestamp != trSeenTs) { trSeenTs = img.timestamp; trChangeAt = System.currentTimeMillis(); trPending = true }
                if (trPending && !trWaiting && plaqueView == null && areaView == null && panel == null &&
                    System.currentTimeMillis() - trChangeAt >= d * 1000L && img.timestamp != trLastTs) {
                    trPending = false; trLastTs = img.timestamp
                    tapTranslate(null, "tr-auto")
                }
            }
            main.postDelayed(this, 500)
        }
    }

    private fun fullParams() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun longTr() {
        if (!cfg.optBoolean("premium")) { Toast.makeText(this, L("👑 Режим области — в VIP", "👑 Аймақ режимі — VIP-те"), Toast.LENGTH_LONG).show(); return }
        if (trWaiting || areaView != null) return
        dismissPlaques(false)
        val v = AreaView(this)
        wm.addView(v, fullParams()); areaView = v
        Toast.makeText(this, L("Проведите рамку по тексту", "Мәтін үстінен жақтау жүргізіңіз"), Toast.LENGTH_SHORT).show()
    }

    private inner class AreaView(ctx: Context) : View(ctx) {
        private val dim = Paint().apply { color = Color.argb(110, 0, 0, 0) }
        private val line = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat() }
        private val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        private var x0 = 0f; private var y0 = 0f; private var x1 = 0f; private var y1 = 0f; private var drag = false
        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }
        override fun onDraw(c: Canvas) {
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
            if (drag) { val r = RectF(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1)); c.drawRect(r, clear); c.drawRect(r, line) }
        }
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; x1 = x0; y1 = y0; drag = true; invalidate() }
                MotionEvent.ACTION_MOVE -> { x1 = e.x; y1 = e.y; invalidate() }
                MotionEvent.ACTION_UP -> {
                    val r = Rect(minOf(x0, x1).toInt(), minOf(y0, y1).toInt(), maxOf(x0, x1).toInt(), maxOf(y0, y1).toInt())
                    try { wm.removeView(this) } catch (ex: Exception) { }
                    areaView = null
                    if (r.width() > dp(40) && r.height() > dp(24)) main.postDelayed({ tapTranslate(r, "tr") }, 120)
                    else Toast.makeText(context, L("Область слишком мала", "Аймақ тым кішкентай"), Toast.LENGTH_SHORT).show()
                }
            }
            return true
        }
    }

    /** Русские плашки поверх экрана. Координаты приходят долями от отправленного кадра. */
    fun showTranslation(json: String) {
        trWaiting = false
        trBubble?.text = cfg.optString("gT", "译").ifBlank { "译" }
        showBubbleAgain(); settleTr()
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val err = o.optString("error")
        if (err.isNotBlank()) { Toast.makeText(this, err, Toast.LENGTH_LONG).show(); return }
        val items = o.optJSONArray("items")
        if (items == null || items.length() == 0) { Toast.makeText(this, L("Текст для перевода не найден", "Аударуға мәтін табылмады"), Toast.LENGTH_SHORT).show(); return }
        dismissPlaques(false)
        val crop = lastCrop
        val ox = crop?.left ?: 0; val oy = crop?.top ?: 0
        val cw = crop?.width() ?: width; val ch = crop?.height() ?: height
        val a = (o.optInt("alpha", 90).coerceIn(30, 100) * 255 / 100)
        val border = o.optBoolean("border", true); val tapClose = o.optBoolean("tapClose", true)
        val root = FrameLayout(this)
        root.setOnClickListener { dismissPlaques(true) }
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val bg = cssColor(it.optString("bg"), Color.WHITE); val fg = cssColor(it.optString("fg"), Color.BLACK)
            val d = GradientDrawable().apply { setColor(bg); cornerRadius = dp(3).toFloat(); if (border) setStroke(dp(1), fg) }
            d.alpha = a
            val tv = TextView(this).apply {
                text = it.optString("ru"); setTextColor(fg); gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(3), 0, dp(3), 0); background = d
                setAutoSizeTextTypeUniformWithConfiguration(8, 22, 1, TypedValue.COMPLEX_UNIT_SP)
                if (tapClose) setOnClickListener { dismissPlaques(true) }
            }
            val lp = FrameLayout.LayoutParams(maxOf(dp(28), (it.optDouble("w") * cw).toInt()), maxOf(dp(16), (it.optDouble("h") * ch).toInt()))
            lp.leftMargin = ox + (it.optDouble("x") * cw).toInt(); lp.topMargin = oy + (it.optDouble("y") * ch).toInt()
            root.addView(tv, lp)
        }
        val x = TextView(this).apply {
            text = "✕"; textSize = 18f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(200, 30, 30, 30)) }
            setOnClickListener { dismissPlaques(true) }
        }
        val xl = FrameLayout.LayoutParams(dp(40), dp(40)); xl.leftMargin = width - dp(52); xl.topMargin = dp(48)
        root.addView(x, xl)
        wm.addView(root, fullParams()); plaqueView = root
    }

    private fun dismissPlaques(settle: Boolean) {
        plaqueView?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        plaqueView = null
        if (settle) settleTr()
    }

    private fun toggleAuto() {
        autoOn = !autoOn
        lastTs = 0
        setBubble(idleGlyph())
        Toast.makeText(this, if (autoOn) L("Авто-радар включён", "Авто-радар қосылды") else L("Авто-радар выключен", "Авто-радар өшірілді"), Toast.LENGTH_SHORT).show()
    }

    /** Показывает вердикт от веб-части поверх магазина. */
    fun showVerdict(json: String) {
        waiting = false
        setBubble(idleGlyph())
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        if (o.optBoolean("silent")) return
        val (fill, stroke, ink) = when (o.optString("light")) {
            "green" -> Triple("#0B9F6C", "#5CF0B8", "#FFFFFF")
            "red" -> Triple("#E8403F", "#FF9C99", "#FFFFFF")
            else -> Triple("#FFC400", "#FFE066", "#1B1500")
        }
        val icon = when (o.optString("light")) { "green" -> "🟢"; "red" -> "🔴"; else -> "🟡" }
        val lines = listOf(
            "$icon ${o.optString("label")}  ${o.optString("price")}".trim(),
            o.optString("title"), o.optString("note")).filter { it.isNotBlank() }
        dismissPanel(false)
        val tv = TextView(this).apply {
            text = lines.joinToString("\n")
            textSize = 16f
            setTextColor(Color.parseColor(ink))
            setPadding(dp(16), dp(12), dp(44), dp(12))
        }
        val p = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor(fill))
                setStroke(dp(3), Color.parseColor(stroke))
            }
            addView(tv, FrameLayout.LayoutParams(-1, -2))
        }
        val x = TextView(this).apply {
            text = "✕"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(Color.parseColor(ink))
            setOnClickListener { dismissPanel(true) }
        }
        p.addView(x, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); rightMargin = dp(4) })
        // карточка висит, пока её не закроют: крестик или свайп влево/вправо
        var downX = 0f
        p.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; true }
                MotionEvent.ACTION_MOVE -> { v.translationX = e.rawX - downX; v.alpha = 1f - minOf(0.6f, abs(v.translationX) / (v.width + 1)); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val dx = e.rawX - downX
                    if (abs(dx) > dp(80)) v.animate().translationX(if (dx > 0) v.width.toFloat() * 1.2f else -v.width.toFloat() * 1.2f).alpha(0f).setDuration(180)
                        .withEndAction { if (panel === v) dismissPanel(true) }.start()
                    else v.animate().translationX(0f).alpha(1f).setDuration(120).start()
                    true
                }
                else -> false
            }
        }
        val lp = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { this.x = 0; this.y = dp(48); this.horizontalMargin = 0.03f }
        wm.addView(p, lp)
        panel = p
    }

    private fun dismissPanel(settle: Boolean) {
        panel?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        panel = null
        // после исчезновения плашки экран меняется: этот кадр уже не анализируем
        if (settle) main.postDelayed({ latest?.let { lastTs = it.timestamp } }, 600)
    }

    override fun onDestroy() {
        hideZone()
        instance = null
        QuickTileService.refresh(this)
        main.removeCallbacksAndMessages(null)
        dismissPanel(false)
        dismissPlaques(false)
        areaView?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        trBubble?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        trBubble = null
        bubble?.let { try { wm.removeView(it) } catch (e: Exception) { } }
        bubble = null
        latest?.close(); latest = null
        display?.release(); reader?.close()
        try { projection?.stop() } catch (e: Exception) { }
        projection = null
        worker.shutdown()
        MainActivity.instance?.notifyCaptureStopped()
        super.onDestroy()
    }
}
