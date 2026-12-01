package com.brick.launcher

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The index under the thumb: a dial of (/) ㄱㄴㄷㄹㅁㅂㅅㅇㅈㅊㅋㅌㅍㅎ showing seven at a time. The
 * letter in the centre box is where the list is.
 *
 * The dial and the list are one continuous mapping: dragging the dial scrolls the list smoothly
 * through each section (not letter-by-letter jumps), and scrolling or flinging the list rolls the
 * dial along with it. A tap on a letter rolls it to the centre.
 *
 * Nothing here starts at the screen's right edge, so the Good Lock back gesture keeps working.
 */
@SuppressLint("ViewConstructor")
class IndexBar(context: Context, private val font: Typeface) : View(context) {

    /** Dial position changed by the user (drag, fling, tap): fractional letter index. */
    var onScrub: ((Float) -> Unit)? = null

    var letters: List<Char> = KoreanReading.INDEX
        set(v) { field = v; pos = pos.coerceIn(0f, (v.size - 1).coerceAtLeast(0).toFloat()); invalidate() }

    /** Letters that have at least one entry; the rest are drawn dim. */
    var available: Set<Char> = emptySet()
        set(v) { field = v; invalidate() }

    var fg = 0; var dim = 0; var bg = 0

    /** Follows the app text size (always a step larger than the app names). */
    var scale = 1f
        set(v) { field = v; requestLayout(); invalidate() }

    private var pos = 0f
    private var lastTick = 0
    private var anim: ValueAnimator? = null
    /** True while the user owns the dial (finger down or its fling/snap still running). */
    var userDriving = false
        private set

    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = font; textAlign = Paint.Align.CENTER }
    private val box = Paint()
    private val frame = Paint().apply { style = Paint.Style.STROKE }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val cell get() = width / 7f
    private val maxPos get() = (letters.size - 1).coerceAtLeast(0).toFloat()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), (52 * dp * (0.4f + 0.6f * scale)).toInt())
    }

    fun reset() { anim?.cancel(); userDriving = false; pos = 0f; lastTick = 0; invalidate() }

    /** The list moved by itself (finger on the list, fling): follow it 1:1. */
    fun follow(p: Float) {
        if (userDriving) return
        pos = p.coerceIn(0f, maxPos)
        val i = pos.roundToInt()
        if (i != lastTick) lastTick = i
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val c = cell
        val mid = w / 2f
        paint.textSize = 21 * dp * scale
        val baseY = h / 2f - (paint.descent() + paint.ascent()) / 2f
        box.color = fg
        canvas.drawRect(mid - c / 2f + 2 * dp, 3 * dp, mid + c / 2f - 2 * dp, h - 3 * dp, box)
        canvas.save()
        canvas.clipRect(0f, 0f, w, h)
        for ((i, ch) in letters.withIndex()) {
            val cx = mid + (i - pos) * c
            if (cx < -c || cx > w + c) continue
            val d = abs(cx - mid)
            paint.color = when {
                d < c / 2f -> bg
                ch in available -> fg
                else -> dim
            }
            paint.alpha = if (d < c / 2f) 255 else (255 * (1f - (d / (mid + c)).coerceIn(0f, 0.75f))).toInt()
            canvas.drawText(ch.toString(), cx, baseY, paint)
        }
        canvas.restore()
        frame.color = dim; frame.strokeWidth = dp
        if (pos > 3.5f) canvas.drawLine(2 * dp, h * 0.3f, 2 * dp, h * 0.7f, frame)
        if (pos < maxPos - 3.5f) canvas.drawLine(w - 2 * dp, h * 0.3f, w - 2 * dp, h * 0.7f, frame)
    }

    private fun drive(p: Float) {
        pos = p.coerceIn(0f, maxPos)
        val i = pos.roundToInt()
        if (i != lastTick) { lastTick = i; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
        onScrub?.invoke(pos)
        invalidate()
    }

    private fun animateTo(target: Float, decel: Float = 1.5f) {
        anim?.cancel()
        userDriving = true
        anim = ValueAnimator.ofFloat(pos, target).apply {
            duration = (140 + 45 * abs(target - pos)).toLong().coerceAtMost(520)
            interpolator = DecelerateInterpolator(decel)
            addUpdateListener { drive(it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { if (anim === a) userDriving = false }
                override fun onAnimationCancel(a: android.animation.Animator) {}
            })
            start()
        }
    }

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var dragging = false
    private var vt: VelocityTracker? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        vt?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.cancel()
                userDriving = true
                downX = e.x; downY = e.y; lastX = e.x; dragging = false
                vt?.recycle(); vt = VelocityTracker.obtain().also { it.addMovement(e) }
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(e.x - downX) > slop) { dragging = true; lastX = e.x }
                if (dragging) {
                    // finger left → later letters come to the centre
                    drive(pos - (e.x - lastX) / cell)
                    lastX = e.x
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    vt?.computeCurrentVelocity(1000)
                    val vx = vt?.xVelocity ?: 0f
                    val target = (pos - vx / cell * 0.22f).roundToInt().coerceIn(0, maxPos.toInt())
                    animateTo(target.toFloat())
                } else if (abs(e.y - downY) < slop * 2) {
                    val i = (pos + (e.x - width / 2f) / cell).roundToInt().coerceIn(0, maxPos.toInt())
                    performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    animateTo(i.toFloat())
                } else userDriving = false
                vt?.recycle(); vt = null
            }
            MotionEvent.ACTION_CANCEL -> {
                animateTo(pos.roundToInt().toFloat())
                vt?.recycle(); vt = null
            }
        }
        return true
    }
}
