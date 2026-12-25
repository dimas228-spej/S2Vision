package com.venice.s2vision

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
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
            main.post {
                val path = Path().apply { moveTo(x, y) }
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 40))
                    .build()
                val cb = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription?) {
                        android.util.Log.d("S2V", "tap OK ${x.toInt()},${y.toInt()}")
                    }
                    override fun onCancelled(d: GestureDescription?) {
                        android.util.Log.d("S2V", "tap CANCELLED")
                    }
                }
                runCatching { s.dispatchGesture(g, cb, null) }
                    .onFailure { android.util.Log.d("S2V", "tap ERR: $it") }
            }
            return true
        }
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
