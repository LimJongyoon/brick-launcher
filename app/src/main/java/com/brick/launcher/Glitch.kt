package com.brick.launcher

import android.view.View
import android.widget.TextView
import kotlin.random.Random

/**
 * Text that feels like a live terminal.
 *
 *  - Ambient decode (every app name): now and then a name scrambles into random glyphs and
 *    settles back left to right, Matrix style. Each name has its own random rhythm, so the
 *    screen shimmers quietly instead of flashing all at once.
 *  - Unread mark ([unread] = true): a block cursor ▌ blinks after the name, like a terminal
 *    waiting for input. The font is monospaced, so the name never shifts while it blinks.
 *
 * Runs only while the view is attached; [stop] restores the plain text.
 */
object Glitch {
    // Same-width swaps so nothing reflows: wide (Hangul, CJK) ↔ full-width glyphs, narrow ↔ half-width.
    private const val WIDE = "アイウエオカキクケコサシスセソタチツテトナニヌネノハヒフヘホマミムメモヤユヨ０１２３４５６７８９"
    private const val NARROW = "ｱｲｳｴｵｶｷｸｹｺｻｼｽｾｿﾀﾁﾂﾃﾄﾅﾆﾇﾈﾉ0123456789#%&*+<>=:"

    private fun wide(c: Char) = c.code in 0x1100..0x11FF || c.code in 0x2E80..0xA4CF || c.code in 0xAC00..0xD7A3 || c.code in 0xF900..0xFAFF || c.code in 0xFF00..0xFF60
    private fun glyphFor(c: Char) = if (wide(c)) WIDE[Random.nextInt(WIDE.length)] else NARROW[Random.nextInt(NARROW.length)]
    private const val BLINK_MS = 530L
    private const val FRAME_MS = 55L
    private const val FRAMES = 12

    private class Job(val tv: TextView, val text: String, val unread: Boolean) :
        Runnable, View.OnAttachStateChangeListener {

        private var frame = -1                 // -1 = idle, else decode frame
        private var cursorOn = true
        private var nextDecode = 0L

        fun scheduleDecode(soon: Boolean) {
            nextDecode = System.currentTimeMillis() +
                if (soon) Random.nextLong(400, 4000) else Random.nextLong(7000, 19000)
        }

        private fun suffix() = if (!unread) "" else if (cursorOn) " ▌" else "  "

        override fun run() {
            if (!tv.isAttachedToWindow) return
            val now = System.currentTimeMillis()
            if (frame < 0 && now >= nextDecode) frame = 0
            if (frame >= 0) {
                val n = text.length
                if (frame <= FRAMES) {
                    val settled = (n * frame) / FRAMES
                    val sb = StringBuilder(n + 2)
                    for (i in 0 until n) {
                        val c = text[i]
                        sb.append(if (i < settled || c == ' ') c else glyphFor(c))
                    }
                    tv.text = sb.append(suffix())
                    frame++
                    tv.postDelayed(this, FRAME_MS)
                    return
                }
                frame = -1
                scheduleDecode(false)
            }
            if (unread) cursorOn = !cursorOn
            tv.text = text + suffix()
            val wait = if (unread) BLINK_MS else (nextDecode - now).coerceAtLeast(FRAME_MS)
            tv.postDelayed(this, wait)
        }

        override fun onViewAttachedToWindow(v: View) { tv.removeCallbacks(this); scheduleDecode(true); tv.post(this) }
        override fun onViewDetachedFromWindow(v: View) { tv.removeCallbacks(this) }
    }

    fun start(tv: TextView, text: CharSequence, unread: Boolean) {
        stop(tv)
        val job = Job(tv, text.toString(), unread)
        tv.text = job.text + if (unread) " ▌" else ""
        // Lock the width to the plain text (+ cursor), so neither the decode nor the blink can
        // change it and shift the other names.
        // (Only for wrap-content names on home; list rows are full width already.)
        val lp = tv.layoutParams
        if (lp == null || lp.width == android.view.ViewGroup.LayoutParams.WRAP_CONTENT) {
            val w = kotlin.math.ceil(tv.paint.measureText(job.text + if (unread) " ▌" else "")).toInt() +
                tv.compoundPaddingLeft + tv.compoundPaddingRight
            tv.minWidth = w
            tv.maxWidth = w
        }
        tv.setTag(R.id.glitch_job, job)
        tv.addOnAttachStateChangeListener(job)
        job.scheduleDecode(true)
        if (tv.isAttachedToWindow) tv.post(job)
    }

    fun stop(tv: TextView) {
        (tv.getTag(R.id.glitch_job) as? Job)?.let { j ->
            tv.removeCallbacks(j)
            tv.removeOnAttachStateChangeListener(j)
            tv.text = j.text
        }
        tv.setTag(R.id.glitch_job, null)
    }
}
