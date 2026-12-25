package com.venice.s2vision

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

class OverlayService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "rc"
        const val EXTRA_DATA = "data"
        @Volatile var savedRc = -1
        @Volatile var savedData: Intent? = null
        private const val CH = "s2v"
        private const val NID = 0x52
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: android.content.SharedPreferences

    private var logo: LogoView? = null
    private var esp: EspView? = null
    private var menu: View? = null

    private var imgW = 1
    private var imgH = 1

    private val main = Handler(Looper.getMainLooper())

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var imgThread: HandlerThread? = null
    private var frameHandler: Handler? = null

    private var lastFrame = 0L
    @Volatile private var capturing = false
    private var lastTap = 0L
    private var lastDiag = 0L
    private var statusView: TextView? = null
    private var dbgFrames = 0L
    private var dbgBoxes = 0
    private var dbgTaps = 0
    private var errMsg = ""
    private var frames = 0L
    private var boxes: List<Pair<Vision.Box, Long>> = emptyList()

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)

        val ok = runCatching { System.loadLibrary("opencv_java4") }.isSuccess ||
                runCatching { org.opencv.android.OpenCVLoader.initDebug() }.getOrDefault(false)
        if (!ok) stopSelf()
        Vision.init(applicationContext)

        // addEsp() отключён — ESP-оверлей убран
        addLogo()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var rc = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        var data = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        if (data != null) { savedRc = rc; savedData = data }
        if (data == null) { rc = savedRc; data = savedData }

        val needProj = projection == null && data != null
        if (needProj) foregroundProj() else foreground()
        if (needProj) startCapture(rc, data!!)
        else errMsg = "no proj d=${data != null}"
        main.post { statusView?.text = "f=$dbgFrames b=$dbgBoxes taps=$dbgTaps $errMsg" }
        return START_STICKY
    }

    // ---------- захват ----------

    private fun startCapture(rc: Int, data: Intent) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = runCatching { mpm.getMediaProjection(rc, data) }
            .onFailure { errMsg = "getMP: ${it.javaClass.simpleName}: ${it.message?.take(40)}" }
            .getOrNull()
        if (p == null) { errMsg = errMsg.ifEmpty { "getMP null" }; return }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopCapture() }
        }, main)
        buildDisplay(p)
    }

    @SuppressLint("WrongConstant")
    private fun buildDisplay(p: MediaProjection) {
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        val rot = wm.defaultDisplay.rotation
        val w0 = m.widthPixels
        val h0 = m.heightPixels
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            imgW = maxOf(w0, h0)
            imgH = minOf(w0, h0)
        } else {
            imgW = minOf(w0, h0)
            imgH = maxOf(w0, h0)
        }

        if (imgThread == null) {
            imgThread = HandlerThread("s2v-frames").also { it.start() }
            frameHandler = Handler(imgThread!!.looper)
        }

        val r = ImageReader.newInstance(imgW, imgH, PixelFormat.RGBA_8888, 2)
        reader = r
        r.setOnImageAvailableListener({ onFrame(it) }, frameHandler)

        capturing = true
        display = p.createVirtualDisplay(
            "s2v", imgW, imgH, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, frameHandler
        )

    }

    private fun onFrame(r: ImageReader) {
        if (!capturing || projection == null) return
        val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
        try {
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrame < prefs.getInt("interval", 60)) return
            lastFrame = now

            frames++
            val bmp = toBitmap(img)
            val found = Vision.detectPersons(bmp).ifEmpty {
                Vision.detect(bmp, prefs.getInt("minArea", 400).toDouble(),
                    prefs.getInt("hMin", 0), prefs.getInt("hMax", 10),
                    prefs.getInt("sMin", 140), prefs.getInt("vMin", 70))
            }
            bmp.recycle()

            boxes = found.map { it to now }
            dbgFrames = frames
            dbgBoxes = found.size
            main.post {
                statusView?.text = "f=$dbgFrames b=$dbgBoxes taps=$dbgTaps img=${imgW}x${imgH} $errMsg"
            }
            if (now - lastDiag > 1000) {
                lastDiag = now
                android.util.Log.d("S2V", "frame boxes=${found.size} img=${imgW}x${imgH}")
            }
            try {
                if (prefs.getBoolean("triggerOn", false) && found.isNotEmpty()) {
                    val cd = prefs.getInt("triggerCooldown", 120).toLong()
                    if (now - lastTap > cd) {
                        val cx = imgW / 2f
                        val cy = imgH / 2f
                        val rad = prefs.getInt("triggerRadius", 300).toFloat()
                        val fx = imgW * prefs.getInt("fireX", 27) / 100f
                        val fy = imgH * prefs.getInt("fireY", 22) / 100f
                        for (b in found) {
                            val dx = b.cx - cx
                            val dy = b.cy - cy
                            if (dx * dx + dy * dy <= rad * rad) {
                                android.util.Log.d("S2V", "TRIGGER tap at ${fx.toInt()},${fy.toInt()} box=${b.cx.toInt()},${b.cy.toInt()} bbox=${b.l.toInt()}-${b.r.toInt()}")
                                fireTap(fx, fy)
                                lastTap = now
                                break
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                errMsg = "trigErr: ${t.javaClass.simpleName}"
            }
        } catch (t: Throwable) {
            errMsg = "err: ${t.javaClass.simpleName}: ${t.message?.take(40)}"
            main.post { statusView?.text = "f=$dbgFrames b=$dbgBoxes taps=$dbgTaps $errMsg" }
        } finally {
            runCatching { img.close() }
        }
    }

    private fun toBitmap(img: Image): Bitmap {
        val plane = img.planes[0]
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val w = img.width
        val h = img.height
        val padded = rowStride / pixStride
        val raw = Bitmap.createBitmap(padded, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(plane.buffer)
        if (padded == w) return raw
        val out = Bitmap.createBitmap(raw, 0, 0, w, h)
        raw.recycle()
        return out
    }

    private fun teardownDisplay() {
        capturing = false
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        display?.release()
        display = null
    }

    private fun stopCapture() {
        teardownDisplay()
        runCatching { projection?.stop() }
        projection = null
    }

    // ---------- нотификация ----------

    private fun foregroundProj() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, "S2Vision", NotificationManager.IMPORTANCE_LOW))
            }
        }
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this))
            .setContentTitle("S2Vision")
            .setContentText("Захват экрана")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NID, n)
        }
    }

    private fun foreground() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(NotificationChannel(CH, "S2Vision", NotificationManager.IMPORTANCE_LOW))
            }
        }
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this))
            .setContentTitle("S2Vision")
            .setContentText("ESP активен")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (projection != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
            if (runCatching { startForeground(NID, n, type) }.isFailure) startForeground(NID, n)
        } else {
            startForeground(NID, n)
        }
    }

    // ---------- оверлеи ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun addEsp() {
        if (esp != null) return
        val v = EspView(this)
        v.visibility = View.GONE
        v.imgW = imgW
        v.imgH = imgH
        v.thickness = prefs.getInt("thick", 3).toFloat()
        v.lines = prefs.getBoolean("lines", true)
        v.color = prefs.getInt("color", 0xFF38E0A0.toInt())

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        runCatching { wm.addView(v, lp) }
        esp = v
    }

    private fun addLogo() {
        if (logo != null) return
        val lp = WindowManager.LayoutParams(
            140, 140,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = prefs.getInt("logoX", 48)
        lp.y = prefs.getInt("logoY", 220)

        val v = LogoView(this, wm, lp) { toggleMenu() }
        runCatching { wm.addView(v, lp) }
        logo = v
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun fireTap(x: Float, y: Float) {
        try {
            dbgTaps++
            S2Accessibility.tap(x, y)
            main.post {
                try { statusView?.text = "f=$dbgFrames b=$dbgBoxes taps=$dbgTaps" } catch (_: Throwable) {}
            }
        } catch (t: Throwable) {
            errMsg = "tapErr: ${t.javaClass.simpleName}: ${t.message?.take(30)}"
        }
    }

    private fun toggleMenu() {
        val cur = menu
        if (cur != null) {
            runCatching { wm.removeView(cur) }
            menu = null
            return
        }
        val v = buildMenu()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.CENTER
        runCatching { wm.addView(v, lp) }
        menu = v
    }

    private fun buildMenu(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 24)
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0xF2101014.toInt())
                setStroke(2, 0xFF38E0A0.toInt())
            }
        }

        box.addView(TextView(this).apply {
            text = "S2VISION"
            setTextColor(0xFF38E0A0.toInt())
            textSize = 16f
            setPadding(0, 0, 0, 14)
        })

        val st = TextView(this).apply {
            text = "f=$dbgFrames b=$dbgBoxes taps=$dbgTaps $errMsg"
            setTextColor(0xFFB8C4C0.toInt())
            textSize = 12f
        }
        statusView = st
        box.addView(st)

        box.addView(TextView(this).apply {
            text = "ТЕСТ ТАП через 3с"
            setTextColor(0xFFFFD24A.toInt())
            textSize = 14f
            setPadding(0, 10, 0, 10)
            setOnClickListener {
                toggleMenu()
                val fx = imgW * prefs.getInt("fireX", 27) / 100f
                val fy = imgH * prefs.getInt("fireY", 22) / 100f
                main.postDelayed({ fireTap(fx, fy) }, 3000)
            }
        })

        box.addView(toggle("ESP (рамки)", "espOn", true) { on ->
            esp?.visibility = if (on) View.VISIBLE else View.GONE
        })
        box.addView(toggle("Линии до центра", "lines", true) { on ->
            esp?.lines = on
            esp?.invalidate()
        })
        box.addView(slider("Толщина", "thick", 1, 10, 3) { v ->
            esp?.thickness = v.toFloat()
            esp?.invalidate()
        })
        box.addView(slider("Мин. площадь", "minArea", 100, 5000, 400) { })
        box.addView(slider("H max", "hMax", 1, 180, 25) { })
        box.addView(slider("H min", "hMin", 0, 180, 5) { })
        box.addView(slider("S min", "sMin", 0, 255, 120) { })
        box.addView(slider("V min", "vMin", 0, 255, 80) { })
        box.addView(TextView(this).apply {
            text = "Пресет: T (оранж)"
            setTextColor(0xFF38E0A0.toInt())
            textSize = 13f
            setPadding(0, 8, 0, 0)
            setOnClickListener {
                prefs.edit().putInt("hMin", 5).putInt("hMax", 25)
                    .putInt("sMin", 120).putInt("vMin", 80).apply()
            }
        })
        box.addView(TextView(this).apply {
            text = "Пресет: CT (синий)"
            setTextColor(0xFF38E0A0.toInt())
            textSize = 13f
            setOnClickListener {
                prefs.edit().putInt("hMin", 90).putInt("hMax", 130)
                    .putInt("sMin", 100).putInt("vMin", 60).apply()
            }
        })

        box.addView(toggle("Триггер", "triggerOn", false) { })
        box.addView(slider("Огонь X%", "fireX", 0, 100, 27) { })
        box.addView(slider("Огонь Y%", "fireY", 0, 100, 22) { })
        box.addView(slider("Радиус цели", "triggerRadius", 20, 500, 300) { })
        box.addView(slider("Кулдаун мс", "triggerCooldown", 20, 300, 120) { })

        box.addView(TextView(this).apply {
            text = "Скрыть"
            setTextColor(0xFFB8C4C0.toInt())
            textSize = 13f
            setPadding(0, 18, 0, 0)
            setOnClickListener { toggleMenu() }
        })

        return box
    }

    private fun toggle(title: String, key: String, def: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.addView(Switch(this).apply {
            isChecked = prefs.getBoolean(key, def)
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean ->
                prefs.edit().putBoolean(key, v).apply()
                onChange(v)
            }
        })
        return row
    }

    private fun slider(title: String, key: String, min: Int, max: Int, def: Int, onChange: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 10, 0, 0)
        }
        val label = TextView(this).apply {
            text = "$title: ${prefs.getInt(key, def)}"
            setTextColor(0xFFB8C4C0.toInt())
            textSize = 12f
        }
        row.addView(label)
        row.addView(SeekBar(this).apply {
            this.max = max - min
            progress = (prefs.getInt(key, def) - min).coerceIn(0, this.max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, v: Int, fromUser: Boolean) {
                    val real = v + min
                    prefs.edit().putInt(key, real).apply()
                    label.text = "$title: $real"
                    onChange(real)
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        return row
    }

    // ---------- жизненный цикл ----------

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val p = projection ?: return
        teardownDisplay()
        boxes = emptyList()
        buildDisplay(p)
    }

    override fun onDestroy() {
        stopCapture()
        imgThread?.quitSafely()
        imgThread = null
        frameHandler = null
        esp?.let { runCatching { wm.removeView(it) } }
        logo?.let { runCatching { wm.removeView(it) } }
        menu?.let { runCatching { wm.removeView(it) } }
        esp = null
        logo = null
        menu = null
        super.onDestroy()
    }
}
