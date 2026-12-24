package com.venice.s2vision

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJ = 1001
        private const val REQ_NOTIF = 1002
        private val OK = Color.parseColor("#38E0A0")
        private val BAD = Color.parseColor("#FF6B6B")
    }

    private lateinit var accStatus: TextView
    private lateinit var ovlStatus: TextView
    private lateinit var startBtn: Button
    private lateinit var log: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }

        col.addView(TextView(this).apply {
            text = "S2VISION"
            setTextColor(OK)
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        })

        accStatus = statusRow(col, "Accessibility")
        ovlStatus = statusRow(col, "Overlay")

        col.addView(space(28))

        col.addView(button("1 · Разрешить оверлей") { openOverlay() })
        col.addView(button("2 · Включить Accessibility") { openAccessibility() })

        startBtn = button("3 · СТАРТ") { start() }
        col.addView(startBtn)

        col.addView(button("4 · СТОП") { stop() })

        log = TextView(this).apply {
            setTextColor(Color.parseColor("#B8C4C0"))
            textSize = 12f
            setPadding(0, 28, 0, 0)
        }
        col.addView(log)

        setContentView(ScrollView(this).apply { addView(col) })

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val acc = S2Accessibility.enabled(this)
        accStatus.text = if (acc) "да" else "нет"
        accStatus.setTextColor(if (acc) OK else BAD)

        val ovl = Settings.canDrawOverlays(this)
        ovlStatus.text = if (ovl) "да" else "нет"
        ovlStatus.setTextColor(if (ovl) OK else BAD)

        startBtn.isEnabled = acc && ovl
    }

    private fun openOverlay() {
        val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        runCatching { startActivity(i) }.onFailure { note("Нет экрана разрешений оверлея") }
    }

    private fun openAccessibility() {
        val direct = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .setData(Uri.parse("package:$packageName"))
        runCatching { startActivity(direct) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .onFailure { note("Нет экрана спец. возможностей") }
        }
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            note("Сначала разреши оверлей")
            openOverlay()
            return
        }
        if (!S2Accessibility.enabled(this)) {
            note("Сначала включи Accessibility")
            openAccessibility()
            return
        }

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJ)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJ) return
        if (resultCode != RESULT_OK || data == null) {
            note("Захват экрана отклонён")
            return
        }

        val i = Intent(this, OverlayService::class.java)
            .putExtra(OverlayService.EXTRA_RESULT_CODE, resultCode)
            .putExtra(OverlayService.EXTRA_DATA, data)

        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        note("ESP запущен")
        moveTaskToBack(true)
    }

    private fun stop() {
        stopService(Intent(this, OverlayService::class.java))
        note("ESP остановлен")
    }

    private fun statusRow(parent: LinearLayout, title: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        val value = TextView(this).apply {
            text = "нет"
            setTextColor(BAD)
            textSize = 15f
        }
        row.addView(value)
        parent.addView(row)
        return value
    }

    private fun button(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 8, 0, 8) }
        }

    private fun space(dp: Int): TextView = TextView(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, (dp * resources.displayMetrics.density).toInt())
    }

    private fun note(s: String) {
        log.text = s
    }
}
