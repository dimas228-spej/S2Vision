package com.venice.s2vision

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.AccessibilityService.GestureResultCallback
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager

class S2Accessibility : AccessibilityService() {

    companion object {
        @Volatile
        private var inst: S2Accessibility? = null
        private val main = Handler(Looper.getMainLooper())

        fun enabled(ctx: Context): Boolean {
            if (inst != null) return true

            val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val listed = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { it.resolveInfo?.serviceInfo?.packageName == ctx.packageName }
            if (listed == true) return true

            val flat = Settings.Secure.getString(
                ctx.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            return flat.split(':').any { it.substringBefore('/') == ctx.packageName }
        }

        fun tap(x: Float, y: Float): Boolean {
            val s = inst ?: return false
            return try {
                val path = Path().apply { moveTo(x, y) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
                    .build()
                s.dispatchGesture(g, null, null)
                true
            } catch (t: Throwable) { false }
        }

        @Volatile private var holdActive = false
        @Volatile private var holdStroke: GestureDescription.StrokeDescription? = null
        @Volatile private var holdX = 0f
        @Volatile private var holdY = 0f

        fun holdStart(x: Float, y: Float) {
            val s = inst ?: return
            if (holdActive) return
            holdActive = true
            holdX = x; holdY = y
            try {
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0, 40, true)
                holdStroke = stroke
                val g = GestureDescription.Builder().addStroke(stroke).build()
                s.dispatchGesture(g, object : GestureResultCallback() {
                    override fun onCancelled(d: GestureDescription?) { holdStroke = null; holdActive = false }
                }, null)
            } catch (t: Throwable) { holdActive = false; holdStroke = null }
        }

        fun holdStop() {
            val s = inst ?: return
            if (!holdActive) return
            val stroke = holdStroke
            holdActive = false
            holdStroke = null
            if (stroke == null) return
            try {
                val path = Path().apply { moveTo(holdX, holdY) }
                val next = stroke.continueStroke(path, 0, 1, false)
                val g = GestureDescription.Builder().addStroke(next).build()
                s.dispatchGesture(g, null, null)
            } catch (t: Throwable) {}
        }

    override fun onServiceConnected() {
        super.onServiceConnected()
        inst = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        inst = null
        return super.onUnbind(intent)
    }
}
