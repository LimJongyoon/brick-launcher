package com.brick.launcher

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import androidx.core.content.res.ResourcesCompat

/**
 * Lays Brick's LCD status line over One UI's status bar. The bar underneath stays real and
 * untouched: this window takes no touches, so a pull from the top opens One UI's own
 * notification shade / quick panel in one go. Hidden while the shade, lock screen or a
 * full-screen app (no status bar) is up, and — unless "모든 앱" is chosen — outside home.
 */
class BarService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private var host: FrameLayout? = null
    private var line: StatusLine? = null
    private val main = Handler(Looper.getMainLooper())
    private val check = Runnable { evaluate() }

    private val dp get() = resources.displayMetrics.density

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        getSharedPreferences("brick", Context.MODE_PRIVATE).registerOnSharedPreferenceChangeListener(this)
        active = true
        addBar()
        evaluate()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        teardown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() { teardown(); super.onDestroy() }

    private fun teardown() {
        if (!active) return
        active = false
        main.removeCallbacks(check)
        runCatching { getSharedPreferences("brick", Context.MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(this) }
        host?.let { runCatching { wm.removeView(it) } }
        host = null; line = null
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        // Window changes come in bursts; look once they settle.
        main.removeCallbacks(check)
        main.postDelayed(check, 40)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Fold/unfold or rotation: the status bar height can change.
        host?.let { h -> runCatching { wm.updateViewLayout(h, params()) } }
        main.postDelayed(check, 150)
    }

    override fun onSharedPreferenceChanged(sp: SharedPreferences?, key: String?) {
        if (key == "skin") applySkin()
        evaluate()
    }

    private fun statusBarHeight(): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            val t = wm.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
            if (t > 0) return t
        }
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else (26 * dp).toInt()
    }

    private fun params() = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, statusBarHeight(),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode =
            if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        title = "BrickBar"
    }

    private fun addBar() {
        val font = ResourcesCompat.getFont(this, R.font.d2coding) ?: Typeface.MONOSPACE
        val h = FrameLayout(this).apply { visibility = View.GONE }
        val l = StatusLine(this, font)
        // Same edges as the home content (agenda 24dp, right column 30dp).
        h.addView(l, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL).apply { marginStart = (24 * dp).toInt(); marginEnd = (30 * dp).toInt() })
        host = h; line = l
        applySkin()
        runCatching { wm.addView(h, params()) }.onFailure { Log.w(TAG, "addView", it); host = null; line = null }
    }

    private fun applySkin() {
        val base = prefs.skin
        val fg = blend(base.fg, base.bg, 0.08f)
        host?.setBackgroundColor(base.bg)
        line?.apply { this.fg = fg; dim = base.dim; bg = base.bg; invalidate() }
    }

    /** Show the line only where One UI's own bar is showing and nothing is pulled over it. */
    private fun evaluate() {
        val h = host ?: return
        val sbH = statusBarHeight()
        var shade = false
        var bar = false
        var topApp: AccessibilityWindowInfo? = null
        val r = Rect()
        val ws = runCatching { windows }.getOrNull().orEmpty()
        for (w in ws) {
            when (w.type) {
                AccessibilityWindowInfo.TYPE_SYSTEM -> {
                    w.getBoundsInScreen(r)
                    if (r.top <= 0 && r.height() > sbH * 3) shade = true            // shade, lock screen
                    else if (r.top <= 0 && r.height() in 1..sbH * 2) bar = true    // the status bar itself
                }
                AccessibilityWindowInfo.TYPE_APPLICATION -> if (topApp == null || w.layer > topApp.layer) topApp = w
            }
        }
        // Which app is in front: one node lookup (an IPC), and only when it matters.
        val all = prefs.barAll
        val top = if (all || shade || !bar) null else runCatching { topApp?.root?.packageName?.toString() }.getOrNull()
        val show = !shade && bar && (all || top == null || top == packageName)
        if (DEBUG) Log.d(TAG, "shade=$shade bar=$bar top=$top → $show")
        val v = if (show) View.VISIBLE else View.GONE
        if (h.visibility != v) h.visibility = v
    }

    companion object {
        private const val TAG = "BrickBar"
        private const val DEBUG = false

        /** True while the service runs: home then leaves One UI's bar showing under this one. */
        @Volatile var active = false
            private set

        private fun blend(a: Int, b: Int, t: Float): Int {
            fun ch(s: Int) = (((a shr s) and 0xFF) * (1 - t) + ((b shr s) and 0xFF) * t).toInt() shl s
            return (0xFF shl 24) or ch(16) or ch(8) or ch(0)
        }
    }
}
