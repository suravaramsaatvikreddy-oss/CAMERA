package com.jio.procamera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

private const val AMBER = 0xFFFFB000.toInt()

/** One lightweight view: grid, horizon leveler, histogram, focus reticle + EV slider, gestures. */
class ViewfinderOverlayView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {

    var gridMode = 0 // 0 off, 1 thirds, 2 golden
        set(v) { field = v; invalidate() }
    var onTap: ((Float, Float) -> Unit)? = null
    var onZoom: ((Float) -> Unit)? = null
    var onEv: ((Float) -> String)? = null
    var focusX = 0.5f
        private set
    var focusY = 0.5f
        private set

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val gridP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFFFFF.toInt(); strokeWidth = 1f * d }
    private val goldP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xAAFFB000.toInt(); strokeWidth = 1f * d }
    private val levelP = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2.5f * d; strokeCap = Paint.Cap.ROUND }
    private val refP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88FFFFFF.toInt(); strokeWidth = 2f * d }
    private val histBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88000000.toInt() }
    private val histP = Paint().apply { strokeCap = Paint.Cap.BUTT }
    private val ringP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * d; color = AMBER }
    private val fillP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AMBER }
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = AMBER; textSize = 11f * d; textAlign = Paint.Align.CENTER
    }
    private val histRect = RectF()

    private var roll = 0f
    private var levelOn = true
    private var hist: Array<IntArray>? = null
    private var histLuma = false

    private var rx = 0f
    private var ry = 0f
    private var reticleScale = 1f
    private var reticleAlpha = 0f
    private var evFrac = 0f
    private var evLabel = "EV 0.0"
    private var evDrag = false
    private var multi = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private val slop = ViewConfiguration.get(c).scaledTouchSlop

    private val showAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 250
        addUpdateListener { reticleScale = 1.6f - 0.6f * (it.animatedValue as Float); invalidate() }
    }
    private val fadeAnim = ValueAnimator.ofFloat(1f, 0f).apply {
        startDelay = 2500
        duration = 600
        addUpdateListener { reticleAlpha = it.animatedValue as Float; invalidate() }
    }
    private val scaleDet = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            onZoom?.invoke(det.scaleFactor); return true
        }
    })

    fun setLevel(rollDeg: Float, visible: Boolean) {
        roll = rollDeg; levelOn = visible; invalidate()
    }

    fun setHistogram(h: Array<IntArray>) { hist = h; invalidate() }

    private fun evBarX() = rx + (if (rx > width - dp(100f)) -1f else 1f) * dp(62f)

    private fun showReticle(x: Float, y: Float) {
        rx = x; ry = y
        fadeAnim.cancel()
        reticleAlpha = 1f
        showAnim.start()
        fadeAnim.start()
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        when (gridMode) {
            1 -> for (i in 1..2) {
                cv.drawLine(w * i / 3f, 0f, w * i / 3f, h, gridP)
                cv.drawLine(0f, h * i / 3f, w, h * i / 3f, gridP)
            }
            2 -> for (f in floatArrayOf(0.382f, 0.618f)) {
                cv.drawLine(w * f, 0f, w * f, h, goldP)
                cv.drawLine(0f, h * f, w, h * f, goldP)
            }
        }

        if (levelOn) {
            val level = abs(roll) < 1.2f
            levelP.color = if (level) 0xFF4CD964.toInt() else 0xB3FFFFFF.toInt()
            val cx = w / 2f
            val cy = h / 2f
            val half = w * 0.22f
            cv.save()
            cv.rotate(-roll, cx, cy)
            cv.drawLine(cx - half, cy, cx - dp(14f), cy, levelP)
            cv.drawLine(cx + dp(14f), cy, cx + half, cy, levelP)
            cv.restore()
            cv.drawLine(cx - half - dp(20f), cy, cx - half - dp(8f), cy, refP)
            cv.drawLine(cx + half + dp(8f), cy, cx + half + dp(20f), cy, refP)
        }

        drawHistogram(cv, w)
        drawReticle(cv)
    }

    private fun drawHistogram(cv: Canvas, w: Float) {
        val hw = dp(110f)
        val hh = dp(54f)
        histRect.set(w - hw - dp(10f), dp(10f), w - dp(10f), dp(10f) + hh)
        cv.drawRoundRect(histRect, dp(6f), dp(6f), histBg)
        val hs = hist ?: return
        val innerW = hw - dp(6f)
        val bw = innerW / 64f
        histP.strokeWidth = bw
        val chans = if (histLuma) listOf(hs[3] to 0xCCFFFFFF.toInt())
        else listOf(hs[0] to 0x99FF4444.toInt(), hs[1] to 0x9944FF66.toInt(), hs[2] to 0x994488FF.toInt())
        var mx = 1
        for ((arr, _) in chans) for (v in arr) mx = max(mx, v)
        val bottom = histRect.bottom - dp(3f)
        for ((arr, col) in chans) {
            histP.color = col
            for (i in 0 until 64) {
                val x = histRect.left + dp(3f) + (i + 0.5f) * bw
                cv.drawLine(x, bottom, x, bottom - arr[i].toFloat() / mx * (hh - dp(6f)), histP)
            }
        }
    }

    private fun drawReticle(cv: Canvas) {
        if (reticleAlpha <= 0.01f) return
        val al = (reticleAlpha * 255).toInt()
        ringP.alpha = al; fillP.alpha = al; textP.alpha = al
        val r = dp(34f) * reticleScale
        cv.drawCircle(rx, ry, r, ringP)
        val t = dp(8f)
        cv.drawLine(rx - r, ry, rx - r + t, ry, ringP)
        cv.drawLine(rx + r, ry, rx + r - t, ry, ringP)
        cv.drawLine(rx, ry - r, rx, ry - r + t, ringP)
        cv.drawLine(rx, ry + r, rx, ry + r - t, ringP)
        val bx = evBarX()
        cv.drawLine(bx, ry - dp(50f), bx, ry + dp(50f), ringP)
        cv.drawCircle(bx, ry - evFrac * dp(50f), dp(6f), fillP)
        cv.drawText(evLabel, bx, ry - dp(58f), textP)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; moved = false; multi = false
                evDrag = reticleAlpha > 0.05f && abs(e.x - evBarX()) < dp(32f) && abs(e.y - ry) < dp(70f)
                if (evDrag) { fadeAnim.cancel(); reticleAlpha = 1f }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { multi = true; evDrag = false }
            MotionEvent.ACTION_MOVE -> {
                if (evDrag) {
                    evFrac = ((ry - e.y) / dp(50f)).coerceIn(-1f, 1f)
                    evLabel = onEv?.invoke(evFrac) ?: ""
                    invalidate()
                } else if (hypot(e.x - downX, e.y - downY) > slop) moved = true
            }
            MotionEvent.ACTION_UP -> {
                if (evDrag) fadeAnim.start()
                else if (!moved && !multi) handleTap(e.x, e.y)
                evDrag = false
            }
            MotionEvent.ACTION_CANCEL -> evDrag = false
        }
        return true
    }

    private fun handleTap(x: Float, y: Float) {
        performClick()
        if (histRect.contains(x, y)) { histLuma = !histLuma; invalidate(); return }
        focusX = x / width; focusY = y / height
        showReticle(x, y)
        onTap?.invoke(x, y)
    }

    override fun performClick(): Boolean = super.performClick()
}

/** Horizontal ruler-style dial. Drag to scroll; snaps to the nearest notch with haptic ticks. */
class DialView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {

    var onChange: ((Int) -> Unit)? = null
    private var labels: List<String> = emptyList()
    private var pos = 0f
    private var lastIdx = 0
    private var lastX = 0f
    private var snap: ValueAnimator? = null
    private val d = resources.displayMetrics.density
    private val spacing = 56f * d
    private val tickP = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.5f * d; strokeCap = Paint.Cap.ROUND }
    private val textP = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11f * d; textAlign = Paint.Align.CENTER }
    private val needleP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AMBER; strokeWidth = 2.5f * d; strokeCap = Paint.Cap.ROUND }

    fun setItems(items: List<String>, selected: Int) {
        snap?.cancel()
        labels = items
        pos = selected.coerceIn(0, max(0, items.size - 1)).toFloat()
        lastIdx = pos.toInt()
        invalidate()
    }

    override fun onDraw(cv: Canvas) {
        val cx = width / 2f
        val top = 10f * d
        val bot = 30f * d
        for (i in labels.indices) {
            val x = cx + (i - pos) * spacing
            if (x < -spacing || x > width + spacing) continue
            val near = 1f - (abs(i - pos).coerceIn(0f, 1.5f) / 1.5f)
            tickP.color = AMBER
            tickP.alpha = (90 + 165 * near).toInt()
            cv.drawLine(x, top, x, bot, tickP)
            if (i < labels.size - 1) {
                tickP.alpha = 70
                for (k in 1..3) {
                    val xm = x + k * spacing / 4f
                    cv.drawLine(xm, bot - 8f * d, xm, bot, tickP)
                }
            }
            textP.color = if (near > 0.5f) AMBER else 0xAAFFFFFF.toInt()
            cv.drawText(labels[i], x, height - 5f * d, textP)
        }
        cv.drawLine(cx, 2f * d, cx, bot + 2f * d, needleP)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snap?.cancel(); lastX = e.x
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val maxPos = max(0, labels.size - 1).toFloat()
                pos = (pos - (e.x - lastX) / spacing).coerceIn(0f, maxPos)
                lastX = e.x
                val i = pos.roundToInt()
                if (i != lastIdx) {
                    lastIdx = i
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onChange?.invoke(i)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                snap = ValueAnimator.ofFloat(pos, pos.roundToInt().toFloat()).apply {
                    duration = 120
                    addUpdateListener { pos = it.animatedValue as Float; invalidate() }
                    start()
                }
            }
        }
        return true
    }
}
