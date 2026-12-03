package dev.mico

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The gain dial of 04 (.dial): a 270° track, a fill from 0 dB to the value, a knob, ticks
 * every 10 dB and the dB readout. Dragging follows the finger; ±, 0 dB and PC changes travel
 * in 180 ms. The fill turns red while the meter's clip lamp is held. TalkBack sees a SeekBar
 * with scroll and set-progress actions; arrows, Page Up/Down and Home/End work on keyboards.
 *
 * Geometry is drawn in the design's 300-unit space (circle r=120, knob r=16) inside a
 * 312×332 box that leaves room for the "0" label above and the 6-unit flash ring.
 */
class GainDial @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    interface Listener {
        /** Live value while the finger moves (not persisted). */
        fun onDrag(db: Int)
        /** The finger lifted: commit [db]. */
        fun onRelease(db: Int)
        /** ±1 dB from keys or TalkBack. */
        fun onStep(delta: Int)
        /** Absolute value from keys or TalkBack. */
        fun onSet(db: Int)
    }

    private companion object {
        const val BOX_W = 312f
        const val BOX_H = 332f
        const val CX = 156f
        const val CY = 176f
        const val RADIUS = 120f
        /** Touches closer to the centre than this don't pick a value (the readout). */
        const val DEAD = 40f
        val LABELS = arrayOf(-30 to "−30", 0 to "0", 30 to "+30")
    }

    var listener: Listener? = null

    /** Value shown by the readout (whole dB). */
    var value = 0
        private set

    private val pref = resources.getDimension(R.dimen.dial_size)
    private val reserve = resources.getDimension(R.dimen.dial_reserve)
    private val readoutSize = resources.getDimension(R.dimen.dial_readout)
    private val unitSize = resources.getDimension(R.dimen.dial_unit)
    private val dp = resources.displayMetrics.density
    private val teal = ctx.getColor(R.color.teal)
    private val danger = ctx.getColor(R.color.danger)
    private val unitText = ctx.getString(R.string.db)

    private val track = stroke(ctx.getColor(R.color.unlit))
    private val fill = stroke(teal)
    private val tick = stroke(ctx.getColor(R.color.text_2))
    private val tickZero = stroke(ctx.getColor(R.color.cream))
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ctx.getColor(R.color.text) }
    private val knobEdge = stroke(ctx.getColor(R.color.bg))
    private val ring = stroke(ctx.getColor(R.color.focus)).apply { strokeCap = Paint.Cap.BUTT }
    private val label = text(ctx.getColor(R.color.text_2), Typeface.DEFAULT)
    private val readout = text(ctx.getColor(R.color.text), Typeface.DEFAULT_BOLD).apply { fontFeatureSettings = "tnum" }
    private val unit = text(ctx.getColor(R.color.text_2), Typeface.DEFAULT)
    private val oval = RectF()

    private var s = 1f
    private var ox = 0f
    private var oy = 0f
    private var shown = 0f
    private var dragging = false
    private var clipping = false
    private var clipMix = 0f
    private var flashAlpha = 0f
    private var flashWidth = 6f
    private var valueAnim: ValueAnimator? = null
    private var clipAnim: ValueAnimator? = null
    private var flashAnim: ValueAnimator? = null
    private val argb = ArgbEvaluator()
    private val clearFlash = Runnable { flashAlpha = 0f; invalidate() }

    init {
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        describe()
    }

    private fun stroke(c: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = c
    }

    private fun text(c: Int, face: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = c
        typeface = face
        textAlign = Paint.Align.CENTER
    }

    /** Sets the value from outside (render); [animate] makes the arc travel 180 ms. */
    fun setValue(db: Int, animate: Boolean) {
        if (dragging) return // the finger owns the dial until it lifts
        if (db == value && valueAnim == null && shown == db.toFloat()) return
        val changed = db != value
        value = db
        valueAnim?.cancel()
        valueAnim = null
        if (animate && Motion.enabled()) {
            valueAnim = ValueAnimator.ofFloat(shown, db.toFloat()).apply {
                duration = 180
                interpolator = DecelerateInterpolator()
                addUpdateListener { shown = it.animatedValue as Float; invalidate() }
                addListener(Motion.onEnd { if (valueAnim === this) valueAnim = null })
                start()
            }
        } else {
            shown = db.toFloat()
        }
        if (changed) describe()
        invalidate()
    }

    /** Red fill while the clip lamp is held: in 120 ms, out with a 300 ms fade. */
    fun setClipping(on: Boolean) {
        if (on == clipping) return
        clipping = on
        clipAnim?.cancel()
        val target = if (on) 1f else 0f
        if (!Motion.enabled()) {
            clipMix = target
            invalidate()
            return
        }
        clipAnim = ValueAnimator.ofFloat(clipMix, target).apply {
            duration = if (on) 120 else 300
            interpolator = LinearInterpolator()
            addUpdateListener { clipMix = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Beats twice (600 ms) after a change from the PC; a steady ring for 1.5 s without motion. */
    fun flash() {
        flashAnim?.cancel()
        removeCallbacks(clearFlash)
        if (!Motion.enabled()) {
            flashWidth = 4f
            flashAlpha = 0.7f
            invalidate()
            postDelayed(clearFlash, 1500)
            return
        }
        flashWidth = 6f
        flashAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            interpolator = LinearInterpolator()
            addUpdateListener { flashAlpha = Motion.beat(it.animatedFraction); invalidate() }
            addListener(Motion.onEnd { flashAlpha = 0f; invalidate() })
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var w = pref * BOX_W / 300f
        if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            w = minOf(w, MeasureSpec.getSize(widthMeasureSpec) - reserve).coerceAtLeast(0f)
        }
        var h = w * BOX_H / BOX_W
        if (MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val maxH = MeasureSpec.getSize(heightMeasureSpec).toFloat()
            if (h > maxH) {
                h = maxH
                w = h * BOX_W / BOX_H
            }
        }
        setMeasuredDimension(resolveSize(w.roundToInt(), widthMeasureSpec), resolveSize(h.roundToInt(), heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        s = minOf(w / BOX_W, h / BOX_H)
        ox = (w - BOX_W * s) / 2
        oy = (h - BOX_H * s) / 2
    }

    private fun cx() = ox + CX * s
    private fun cy() = oy + CY * s

    override fun onDraw(canvas: Canvas) {
        val cx = cx()
        val cy = cy()
        val r = RADIUS * s
        oval.set(cx - r, cy - r, cx + r, cy + r)

        track.strokeWidth = 18 * s
        canvas.drawArc(oval, Dial.START, Dial.SWEEP, false, track)

        tick.strokeWidth = 2 * s
        tickZero.strokeWidth = 3 * s
        for (v in -30..30 step 10) {
            val a = Math.toRadians(Dial.angle(v).toDouble())
            val c = cos(a).toFloat()
            val sn = sin(a).toFloat()
            canvas.drawLine(cx + 136 * s * c, cy + 136 * s * sn, cx + 146 * s * c, cy + 146 * s * sn, if (v == 0) tickZero else tick)
        }
        label.textSize = 14 * s
        for ((v, t) in LABELS) {
            val a = Math.toRadians(Dial.angle(v).toDouble())
            canvas.drawText(t, cx + 166 * s * cos(a).toFloat(), cy + (166 * sin(a).toFloat() + 5) * s, label)
        }

        fill.strokeWidth = 18 * s
        fill.color = if (clipMix <= 0f) teal else argb.evaluate(clipMix, teal, danger) as Int
        val sweep = Dial.fillSweep(shown)
        if (sweep < 0.05f) {
            canvas.drawPoint(cx, cy - r, fill) // the round cap of an empty arc, as in the design
        } else {
            canvas.drawArc(oval, Dial.fillStart(shown), sweep, false, fill)
        }

        val ka = Math.toRadians(Dial.angle(shown).toDouble())
        val kx = cx + r * cos(ka).toFloat()
        val ky = cy + r * sin(ka).toFloat()
        canvas.drawCircle(kx, ky, 16 * s, knob)
        knobEdge.strokeWidth = 4 * s
        canvas.drawCircle(kx, ky, 16 * s, knobEdge)

        // Readout: value (line-height 1), 4dp gap, "dB".
        val k = 300 * s / pref
        readout.textSize = readoutSize * k
        unit.textSize = unitSize * k
        val big = readout.textSize
        val small = unit.textSize * 1.2f
        val top = cy - (big + 4 * dp * k + small) / 2
        canvas.drawText(Dial.format(value), cx, center(top, big, readout), readout)
        canvas.drawText(unitText, cx, center(top + big + 4 * dp * k, small, unit), unit)

        if (isFocused) {
            ring.color = context.getColor(R.color.focus)
            ring.alpha = 255
            ring.strokeWidth = 3 * dp
            canvas.drawCircle(cx, cy, 150 * s + 1.5f * dp, ring)
        }
        if (flashAlpha > 0f) {
            ring.color = context.getColor(R.color.cream)
            ring.alpha = (flashAlpha * 255).roundToInt()
            ring.strokeWidth = flashWidth * s
            canvas.drawCircle(cx, cy, (150 + flashWidth / 2) * s, ring)
        }
    }

    /** Baseline that vertically centres [p]'s glyphs in a line box of [height] starting at [top]. */
    private fun center(top: Float, height: Float, p: Paint): Float {
        val fm = p.fontMetrics
        return top + height / 2 - (fm.ascent + fm.descent) / 2
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        val dx = (e.x - cx()) / s
        val dy = (e.y - cy()) / s
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hypot(dx, dy) > 156f) return false
                parent?.requestDisallowInterceptTouchEvent(true)
                dragging = true
                valueAnim?.cancel()
                valueAnim = null
                follow(dx, dy)
            }
            MotionEvent.ACTION_MOVE -> if (dragging) follow(dx, dy)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                listener?.onRelease(value)
            }
        }
        return true
    }

    private fun follow(dx: Float, dy: Float) {
        if (hypot(dx, dy) < DEAD) return
        val db = Dial.dbAt(dx.toDouble(), dy.toDouble())
        shown = db.toFloat()
        if (db != value) {
            value = db
            describe()
            listener?.onDrag(db)
        }
        invalidate()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val l = listener ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> l.onStep(1)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> l.onStep(-1)
            KeyEvent.KEYCODE_PAGE_UP -> l.onSet(Dial.clamp(value + 5))
            KeyEvent.KEYCODE_PAGE_DOWN -> l.onSet(Dial.clamp(value - 5))
            KeyEvent.KEYCODE_MOVE_HOME -> l.onSet(MicSettings.MIN_GAIN_DB)
            KeyEvent.KEYCODE_MOVE_END -> l.onSet(MicSettings.MAX_GAIN_DB)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }

    /** aria-valuetext: "+6 dB". */
    private fun describe() {
        if (Build.VERSION.SDK_INT >= 30) {
            stateDescription = Dial.valueText(value)
        } else {
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED)
        }
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.SeekBar"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        @Suppress("DEPRECATION")
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(
            AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT,
            MicSettings.MIN_GAIN_DB.toFloat(), MicSettings.MAX_GAIN_DB.toFloat(), value.toFloat(),
        )
        if (Build.VERSION.SDK_INT < 30) info.contentDescription = "$contentDescription, ${Dial.valueText(value)}"
        if (isEnabled) {
            if (value < MicSettings.MAX_GAIN_DB) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (value > MicSettings.MIN_GAIN_DB) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val l = listener
        if (l != null && isEnabled) {
            when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { l.onStep(1); return true }
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { l.onStep(-1); return true }
                android.R.id.accessibilityActionSetProgress -> {
                    val v = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE) ?: return false
                    l.onSet(Dial.clamp(v.roundToInt()))
                    return true
                }
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }

    override fun onDetachedFromWindow() {
        valueAnim?.cancel()
        clipAnim?.cancel()
        flashAnim?.cancel()
        removeCallbacks(clearFlash)
        super.onDetachedFromWindow()
    }
}
