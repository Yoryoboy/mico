package dev.mico

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** Motion switches: everything honours the system "remove animations" setting. */
object Motion {
    fun enabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    /** Two beats over t = 0..1: 0 → .55 → 0 → .55 → 0 (the design's flash keyframes). */
    fun beat(t: Float): Float = 0.55f * abs(sin(2 * PI * t)).toFloat()

    fun onEnd(block: () -> Unit) = object : AnimatorListenerAdapter() {
        private var cancelled = false
        override fun onAnimationCancel(animation: Animator) { cancelled = true }
        override fun onAnimationEnd(animation: Animator) { if (!cancelled) block() }
    }

    /**
     * Rings [target] with a cream glow drawn on [root]'s overlay (the design's box-shadow
     * flash): beats twice in 600 ms, or stays 1.5 s without motion.
     */
    fun flash(root: ViewGroup, target: View, cornerRadius: Float, oval: Boolean) {
        if (!target.isShown || target.width == 0) return
        val motion = enabled()
        val dp = root.resources.displayMetrics.density
        val spread = (if (motion) 6 else 4) * dp
        val at = IntArray(2)
        val base = IntArray(2)
        target.getLocationInWindow(at)
        root.getLocationInWindow(base)
        val x = at[0] - base[0]
        val y = at[1] - base[1]
        val ring = GradientDrawable().apply {
            if (oval) shape = GradientDrawable.OVAL else this.cornerRadius = cornerRadius + spread
            setColor(Color.TRANSPARENT)
            setStroke(spread.roundToInt(), root.context.getColor(R.color.cream))
            setBounds(
                (x - spread).roundToInt(), (y - spread).roundToInt(),
                (x + target.width + spread).roundToInt(), (y + target.height + spread).roundToInt(),
            )
        }
        val overlay = root.overlay
        overlay.add(ring)
        if (!motion) {
            ring.alpha = (0.7f * 255).roundToInt()
            root.postDelayed({ overlay.remove(ring) }, 1500)
            return
        }
        ring.alpha = 0
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            interpolator = LinearInterpolator()
            addUpdateListener { ring.alpha = (beat(it.animatedFraction) * 255).roundToInt() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { overlay.remove(ring) }
            })
            start()
        }
    }
}

/**
 * Level meter of 04 (.meter): 24 segments, teal / yellow / red by zone, the held peak in
 * cream, grey while muted. No interpolation: it draws what [show] got.
 */
class LevelMeter @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val gap = resources.getDimension(R.dimen.meter_gap)
    private val radius = 3 * resources.displayMetrics.density
    private val unlit = ctx.getColor(R.color.unlit)
    private val peakColor = ctx.getColor(R.color.cream)
    private val mutedColor = ctx.getColor(R.color.off)
    private val zones = IntArray(MeterModel.SEGMENTS) { i ->
        ctx.getColor(
            when (MeterModel.zone(i)) {
                MeterModel.Zone.SAFE -> R.color.teal
                MeterModel.Zone.HOT -> R.color.warn
                MeterModel.Zone.CLIP -> R.color.danger
            }
        )
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private var lit = 0
    private var peak = -1
    private var muted = false

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun show(lit: Int, peak: Int, muted: Boolean) {
        if (lit == this.lit && peak == this.peak && muted == this.muted) return
        this.lit = lit
        this.peak = peak
        this.muted = muted
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val n = MeterModel.SEGMENTS
        val left = paddingLeft.toFloat()
        val w = (width - paddingLeft - paddingRight - gap * (n - 1)) / n
        if (w <= 0f) return
        for (i in 0 until n) {
            paint.color = when {
                i < lit -> if (muted) mutedColor else zones[i]
                i == peak -> peakColor
                else -> unlit
            }
            val x = left + i * (w + gap)
            rect.set(x, paddingTop.toFloat(), x + w, (height - paddingBottom).toFloat())
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    override fun getAccessibilityClassName(): CharSequence = ImageView::class.java.name
}

/** The «Conexión» sheet: scrolls, and in portrait stops at 78% of the window (max-height). */
class SheetView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : ScrollView(ctx, attrs) {
    private val maxPercent = resources.getInteger(R.integer.sheet_max_percent)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var spec = heightMeasureSpec
        if (maxPercent < 100 && MeasureSpec.getMode(spec) != MeasureSpec.UNSPECIFIED) {
            spec = MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(spec) * maxPercent / 100, MeasureSpec.AT_MOST)
        }
        super.onMeasure(widthMeasureSpec, spec)
    }
}

/**
 * One effect chip (.chip, role=switch): on, off, "Según Android" (thumb in the middle) or
 * "No disponible" (dashed, disabled). Colours fade 150 ms and the thumb slides 150 ms.
 */
class EffectChip(val view: View, val key: String, nameRes: Int, iconRes: Int) {
    private val ctx = view.context
    private val res = ctx.resources
    private val dp = res.displayMetrics.density
    private val travel = res.getDimension(R.dimen.mini_travel)
    private val ic = view.findViewById<View>(R.id.chip_ic)
    private val icon = view.findViewById<ImageView>(R.id.chip_icon)
    private val name = view.findViewById<TextView>(R.id.chip_name)
    private val stateText = view.findViewById<TextView>(R.id.chip_state)
    private val mini = view.findViewById<View>(R.id.chip_mini)
    private val thumb = view.findViewById<View>(R.id.chip_thumb)
    private val bg = GradientDrawable().apply { cornerRadius = res.getDimension(R.dimen.chip_radius) }
    private val icBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val track = GradientDrawable()
    private val thumbBg = GradientDrawable().apply { shape = GradientDrawable.OVAL }
    private val argb = ArgbEvaluator()
    private var anim: ValueAnimator? = null

    /** bg, border, icon circle, icon, track. */
    private val now = IntArray(5)
    private var unavailableStyled = false

    var state: FxState? = null
        private set

    init {
        name.setText(nameRes)
        icon.setImageResource(iconRes)
        view.background = bg
        ic.background = icBg
        mini.background = track
        thumb.background = thumbBg
        view.contentDescription = ctx.getString(nameRes)
        mini.post { track.cornerRadius = mini.height / 2f }
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val s = state
                info.className = "android.widget.Switch"
                info.isCheckable = s != FxState.UNAVAILABLE
                @Suppress("DEPRECATION")
                info.isChecked = s == FxState.ON
                if (Build.VERSION.SDK_INT < 30) {
                    describe(s)?.let { info.contentDescription = "${host.contentDescription}, $it" }
                }
            }
        }
    }

    private fun describe(s: FxState?): String? = when (s) {
        FxState.ANDROID -> ctx.getString(R.string.fx_android)
        FxState.UNAVAILABLE -> ctx.getString(R.string.fx_unavailable_long)
        else -> null
    }

    private fun c(id: Int) = ctx.getColor(id)

    fun bind(s: FxState, animate: Boolean) {
        if (s == state) return
        val first = state == null
        state = s
        view.isEnabled = s != FxState.UNAVAILABLE
        if (Build.VERSION.SDK_INT >= 30) view.stateDescription = describe(s)

        stateText.visibility = if (s == FxState.ON || s == FxState.OFF) View.GONE else View.VISIBLE
        stateText.setText(if (s == FxState.UNAVAILABLE) R.string.fx_unavailable else R.string.fx_android)

        if (s == FxState.UNAVAILABLE) {
            // Dashed, transparent, no switch: static, availability never changes.
            anim?.cancel()
            bg.setColor(Color.TRANSPARENT)
            bg.setStroke((2 * dp).roundToInt(), c(R.color.off), 6 * dp, 4 * dp)
            icBg.setColor(c(R.color.bg))
            icon.imageTintList = android.content.res.ColorStateList.valueOf(c(R.color.text_2))
            mini.visibility = View.GONE
            name.setTextColor(c(R.color.text_2))
            stateText.setTextColor(c(R.color.off))
            unavailableStyled = true
            return
        }
        if (unavailableStyled) {
            unavailableStyled = false
            mini.visibility = View.VISIBLE
            name.setTextColor(c(R.color.text))
            stateText.setTextColor(c(R.color.text_2))
        }

        val on = s == FxState.ON
        val target = intArrayOf(
            c(if (on) R.color.teal_soft else R.color.surface_2),
            c(if (on) R.color.teal else R.color.line),
            c(if (on) R.color.teal else R.color.bg),
            c(if (on) R.color.teal_ink else R.color.text_2),
            c(if (on) R.color.teal else R.color.mini_track),
        )
        thumbBg.setColor(
            when (s) {
                FxState.ON -> Color.WHITE
                FxState.ANDROID -> c(R.color.off)
                else -> c(R.color.mini_thumb)
            }
        )
        val x = when (s) {
            FxState.ON -> travel
            FxState.ANDROID -> travel / 2
            else -> 0f
        }
        anim?.cancel()
        if (first || !animate || !Motion.enabled()) {
            paint(target)
            thumb.animate().cancel()
            thumb.translationX = x
            return
        }
        val from = now.copyOf()
        val mixed = IntArray(5)
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 150
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                val f = a.animatedFraction
                for (i in 0 until 5) mixed[i] = argb.evaluate(f, from[i], target[i]) as Int
                paint(mixed)
            }
            start()
        }
        thumb.animate().translationX(x).setDuration(150).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun paint(colors: IntArray) {
        colors.copyInto(now)
        bg.setColor(colors[0])
        bg.setStroke((2 * dp).roundToInt(), colors[1])
        icBg.setColor(colors[2])
        icon.imageTintList = android.content.res.ColorStateList.valueOf(colors[3])
        track.setColor(colors[4])
    }

    fun flash(root: ViewGroup) = Motion.flash(root, view, res.getDimension(R.dimen.chip_radius), oval = false)
}
