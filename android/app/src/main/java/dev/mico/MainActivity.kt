package dev.mico

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * The tablet screen (design/app-control/04-mute-hero-plus.html): mute hero with the sent
 * level and the saturation lamp, gain dial with ± and 0 dB, the Android effects, and the
 * «Conexión» sheet. Every control runs [Controls.command], like the PC does; changes made
 * from the PC show up live with a beat and a notice.
 *
 * Launched with `--ez autostart true` (as the desktop bridge does) it starts the service
 * and moves itself to the background.
 */
class MainActivity : Activity() {

    private companion object {
        const val TAG = "Mico"
        const val METER_MS = 66L // ~15 Hz
        const val STATE_SHEET = "sheet"
    }

    private lateinit var root: FrameLayout
    private lateinit var content: View
    private lateinit var statusDot: View
    private lateinit var statusAlert: View
    private lateinit var statusText: TextView
    private lateinit var startInline: View
    private lateinit var connBtn: View
    private lateinit var connBadge: View
    private lateinit var mute: View
    private lateinit var muteIcon: ImageView
    private lateinit var waves: List<View>
    private lateinit var heroLabel: TextView
    private lateinit var meter: LevelMeter
    private lateinit var clip: TextView
    private lateinit var speaking: TextView
    private lateinit var dial: GainDial
    private lateinit var reset: Button
    private lateinit var chips: List<EffectChip>
    private lateinit var toast: View
    private lateinit var toastIcon: View
    private lateinit var toastText: TextView
    private lateinit var scrim: View
    private lateinit var sheet: View
    private lateinit var sheetClose: View
    private lateinit var batterySec: View
    private lateinit var batteryDiv: View
    private lateinit var svcState: TextView
    private lateinit var svcDetail: TextView
    private lateinit var svcBtn: Button
    private lateinit var addrList: LinearLayout

    private lateinit var muteBg: GradientDrawable
    private lateinit var dotBg: GradientDrawable
    private lateinit var clipBg: GradientDrawable
    private lateinit var clipDot: GradientDrawable

    private var autostart = false
    private val mode by lazy { getString(R.string.layout_mode) }
    private val dp by lazy { resources.displayMetrics.density }
    private val argb = ArgbEvaluator()
    private val semibold by lazy { Typeface.create("sans-serif-medium", Typeface.NORMAL) }

    private var visible = false
    private var sheetOpen = false
    private var backCallback: Any? = null
    /** What the user last saw; a difference that the screen didn't cause came from the PC. */
    private var shown: UiSnapshot? = null
    private var shownMute: Boolean? = null
    /** Last transport seen while streaming ("OPUS/UDP"), for the «Servicio» row. */
    private var transport: String? = null
    /** A message of ours that replaces the service status while stopped. */
    private var statusNote: String? = null
    private var exempt = true
    private var addrShown: List<Pair<String, String>>? = null

    private val meterModel = MeterModel()
    private var clipOn = false
    private var speakingOn = false
    private var pulse: ObjectAnimator? = null
    private var muteAnim: ValueAnimator? = null
    private var clipAnim: ValueAnimator? = null
    /** mute: background, ring, icon. */
    private val muteColors = IntArray(3)
    /** clip lamp: background, border, text, dot. */
    private val clipColors = IntArray(4)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autostart = intent?.getBooleanExtra("autostart", false) == true
        Controls.load(this)
        setContentView(R.layout.activity_main)
        bindViews()

        if (savedInstanceState?.getBoolean(STATE_SHEET) == true) showSheet(true, animate = false)

        // A recreation (rotation, split-screen resize) is not a new launch.
        if (savedInstanceState == null) {
            if (hasMicPermission()) {
                if (autostart) startAndHide()
            } else {
                requestPerms()
            }
        }
    }

    private fun bindViews() {
        root = findViewById(R.id.root)
        content = findViewById(R.id.content)
        statusDot = findViewById(R.id.status_dot)
        statusAlert = findViewById(R.id.status_alert)
        statusText = findViewById(R.id.status_text)
        startInline = findViewById(R.id.start_inline)
        connBtn = findViewById(R.id.conn_btn)
        connBadge = findViewById(R.id.conn_badge)
        mute = findViewById(R.id.mute)
        muteIcon = findViewById(R.id.mute_icon)
        waves = listOfNotNull(findViewById(R.id.waves_left), findViewById(R.id.waves_right))
        heroLabel = findViewById(R.id.hero_label)
        meter = findViewById(R.id.meter)
        clip = findViewById(R.id.clip)
        speaking = findViewById(R.id.speaking)
        dial = findViewById(R.id.dial)
        reset = findViewById(R.id.reset)
        toast = findViewById(R.id.toast)
        toastIcon = findViewById(R.id.toast_icon)
        toastText = findViewById(R.id.toast_text)
        scrim = findViewById(R.id.scrim)
        sheet = findViewById(R.id.sheet)
        sheetClose = findViewById(R.id.sheet_close)
        batterySec = findViewById(R.id.battery_sec)
        batteryDiv = findViewById(R.id.battery_div)
        svcState = findViewById(R.id.svc_state)
        svcDetail = findViewById(R.id.svc_detail)
        svcBtn = findViewById(R.id.svc_btn)
        addrList = findViewById(R.id.addr_list)
        chips = listOf(
            EffectChip(findViewById(R.id.fx_ns), "ns", R.string.fx_ns, R.drawable.ic_ns),
            EffectChip(findViewById(R.id.fx_agc), "agc", R.string.fx_agc, R.drawable.ic_agc),
            EffectChip(findViewById(R.id.fx_aec), "aec", R.string.fx_aec, R.drawable.ic_aec),
        )

        muteBg = mute.background.mutate() as GradientDrawable
        dotBg = statusDot.background.mutate() as GradientDrawable
        clipBg = GradientDrawable().apply { cornerRadius = 16 * dp }
        clipDot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize((12 * dp).toInt(), (12 * dp).toInt())
        }
        clip.background = clipBg
        clip.setCompoundDrawablesRelativeWithIntrinsicBounds(clipDot, null, null, null)
        paintClip(clipTarget(false))

        findViewById<TextView>(R.id.token).text = Token.get(this).chunked(4).joinToString(" ")
        findViewById<TextView>(R.id.port).text = MicService.PORT.toString()

        // Controls: each one is a control-channel command.
        mute.setOnClickListener { ui("SET", "mute", "toggle") }
        @Suppress("ClickableViewAccessibility")
        mute.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f)
                    .setDuration(150).setInterpolator(DecelerateInterpolator()).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f)
                    .setDuration(150).setInterpolator(DecelerateInterpolator()).start()
            }
            false
        }
        mute.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.ToggleButton" // aria-pressed
                info.isCheckable = true
                @Suppress("DEPRECATION")
                info.isChecked = Controls.settings.mute
            }
        }
        findViewById<View>(R.id.plus).setOnClickListener { ui("STEP", "gain", "+1") }
        findViewById<View>(R.id.minus).setOnClickListener { ui("STEP", "gain", "-1") }
        reset.setOnClickListener { ui("SET", "gain", "0") }
        reset.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isEnabled = Controls.settings.gainDb != 0 // aria-disabled at 0 dB
            }
        }
        dial.listener = object : GainDial.Listener {
            override fun onDrag(db: Int) = ui("SET", "gain", db.toString(), persist = false)
            override fun onRelease(db: Int) = ui("SET", "gain", db.toString())
            override fun onStep(delta: Int) = ui("STEP", "gain", if (delta > 0) "+$delta" else "$delta")
            override fun onSet(db: Int) = ui("SET", "gain", db.toString())
        }
        for (chip in chips) {
            chip.view.setOnClickListener {
                val v = chip.state?.tapValue() ?: return@setOnClickListener
                ui("SET", chip.key, v)
            }
        }

        // Service and connection.
        startInline.setOnClickListener { onToggle() }
        svcBtn.setOnClickListener { onToggle() }
        connBtn.setOnClickListener { showSheet(true) }
        sheetClose.setOnClickListener { showSheet(false) }
        scrim.setOnClickListener { showSheet(false) }
        findViewById<View>(R.id.battery_btn).setOnClickListener { requestBatteryExemption() }
        findViewById<View>(R.id.copy_btn).setOnClickListener { copyToken() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("autostart", false) && hasMicPermission()) startAndHide()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        MicService.onStatus = { runOnUiThread { render(full = true) } }
        // Commands from this screen run on the main thread and render themselves;
        // anything else is the PC.
        Controls.onChange = {
            if (Looper.myLooper() != Looper.getMainLooper()) runOnUiThread { onExternalChange() }
        }
        shown = snapshot()
        render(full = true, animate = false)
        MicService.level.take() // drop what piled up while hidden
        root.postOnAnimation(meterTick)
    }

    override fun onPause() {
        visible = false
        MicService.onStatus = null
        Controls.onChange = null
        root.removeCallbacks(meterTick)
        setPulse(false)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SHEET, sheetOpen)
    }

    // ---- commands ---------------------------------------------------------------

    private fun snapshot() = UiSnapshot(Controls.settings, Controls.explicitEffects)

    /** Runs a command from this screen; [persist] false applies it live without saving. */
    private fun ui(verb: String, key: String, value: String, persist: Boolean = true) {
        try {
            Controls.command(this, verb, key, value, persist)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "command refused: $verb $key $value", e)
        }
        shown = snapshot()
        render()
    }

    /** A change that didn't come from this screen: show it, beat the control, say where it came from. */
    private fun onExternalChange() {
        if (!visible) return
        val now = snapshot()
        val changes = PcChange.between(shown ?: now, now, Effects.available)
        shown = now
        render()
        if (changes.isEmpty()) return
        val parts = changes.map { c ->
            when (c) {
                is PcChange.Mute -> {
                    Motion.flash(root, mute, 0f, oval = true)
                    getString(if (c.on) R.string.pc_muted else R.string.pc_open)
                }
                is PcChange.Gain -> {
                    dial.flash()
                    getString(R.string.pc_gain, Dial.format(c.db))
                }
                is PcChange.Effect -> {
                    chips.firstOrNull { it.key == c.key }?.flash(root)
                    val name = getString(
                        when (c.key) {
                            "ns" -> R.string.pc_ns
                            "agc" -> R.string.pc_agc
                            else -> R.string.pc_aec
                        }
                    )
                    getString(if (c.on) R.string.pc_fx_on else R.string.pc_fx_off, name)
                }
            }
        }
        showToast(getString(R.string.pc_prefix, parts.joinToString(getString(R.string.pc_separator))), fromPc = true)
    }

    // ---- render -----------------------------------------------------------------

    /**
     * Draws the current state. [full] also refreshes what needs a system call (battery
     * exemption, addresses); the controls' own renders skip it.
     */
    private fun render(full: Boolean = false, animate: Boolean = true) {
        val status = MicService.status
        val running = MicService.running
        val svc = Svc.of(status, running)
        if (svc == Svc.STREAMING) transport = Svc.transport(status)
        if (running) statusNote = null
        val s = Controls.settings
        val motion = animate && Motion.enabled()
        if (full) exempt = batteryExempt()

        // Header.
        val silenced = svc == Svc.SILENCED
        statusText.text = statusNote ?: status
        statusText.setTextColor(getColor(if (silenced) R.color.warn else R.color.text))
        statusText.typeface = if (silenced) semibold else Typeface.DEFAULT
        statusDot.visibility = if (silenced) View.GONE else View.VISIBLE
        statusAlert.visibility = if (silenced) View.VISIBLE else View.GONE
        dotBg.setColor(
            getColor(
                when (svc) {
                    Svc.STREAMING -> R.color.teal
                    Svc.WAITING -> R.color.warn
                    else -> R.color.off
                }
            )
        )
        setPulse(svc == Svc.WAITING)
        startInline.visibility = if (svc == Svc.STOPPED) View.VISIBLE else View.GONE
        connBadge.visibility = if (exempt) View.GONE else View.VISIBLE
        connBtn.contentDescription = getString(if (exempt) R.string.connection else R.string.connection_missing_battery)

        // Hero.
        val live = svc == Svc.STREAMING
        setMute(s.mute, motion)
        heroLabel.setText(if (s.mute) R.string.hero_muted else R.string.hero_open)
        val wavesAlpha = if (live && !s.mute) 1f else 0.18f
        for (w in waves) {
            w.animate().cancel()
            if (motion && w.alpha != wavesAlpha) {
                w.animate().alpha(wavesAlpha).setDuration(160).setInterpolator(LinearInterpolator()).start()
            } else {
                w.alpha = wavesAlpha
            }
        }

        // Gain and effects.
        dial.setValue(s.gainDb, motion)
        reset.setTextColor(getColor(if (s.gainDb == 0) R.color.off else R.color.text))
        for (chip in chips) chip.bind(FxState.of(chip.key, s, Controls.explicitEffects, Effects.available), motion)

        // «Conexión».
        batterySec.visibility = if (exempt) View.GONE else View.VISIBLE
        batteryDiv.visibility = batterySec.visibility
        svcState.setText(if (svc == Svc.STOPPED) R.string.service_stopped else R.string.service_active)
        val detail = when (svc) {
            Svc.STOPPED -> ""
            Svc.WAITING -> getString(R.string.service_port, MicService.PORT)
            else -> transport.orEmpty()
        }
        svcDetail.text = detail
        svcDetail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        svcBtn.setText(if (svc == Svc.STOPPED) R.string.start else R.string.stop)
        if (full || sheetOpen) renderAddresses()
    }

    private fun renderAddresses() {
        val addrs = Net.addresses()
        if (addrs == addrShown) return
        addrShown = addrs
        addrList.removeAllViews()
        for ((kind, ip) in addrs) {
            val row = layoutInflater.inflate(R.layout.part_addr_row, addrList, false)
            val tailscale = kind == "Tailscale"
            row.findViewById<ImageView>(R.id.addr_icon).setImageResource(if (tailscale) R.drawable.ic_globe else R.drawable.ic_wifi)
            row.findViewById<TextView>(R.id.addr_kind).setText(if (tailscale) R.string.addr_tailscale else R.string.addr_lan)
            row.findViewById<TextView>(R.id.addr_ip).text = ip
            addrList.addView(row)
        }
    }

    /** Mute: colours 160 ms, mic → crossed-out mic 200 ms (AVD). */
    private fun setMute(muted: Boolean, animate: Boolean) {
        if (shownMute == muted) return
        val first = shownMute == null
        shownMute = muted
        val target = intArrayOf(
            getColor(if (muted) R.color.danger else R.color.surface_2),
            getColor(if (muted) R.color.danger else R.color.teal),
            getColor(if (muted) R.color.danger_ink else R.color.teal),
        )
        muteAnim?.cancel()
        if (first || !animate) {
            muteIcon.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
            paintMute(target)
            return
        }
        val avd = getDrawable(if (muted) R.drawable.avd_mute else R.drawable.avd_unmute) as AnimatedVectorDrawable
        muteIcon.setImageDrawable(avd)
        avd.start()
        val from = muteColors.copyOf()
        val mixed = IntArray(3)
        muteAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                for (i in 0 until 3) mixed[i] = argb.evaluate(a.animatedFraction, from[i], target[i]) as Int
                paintMute(mixed)
            }
            start()
        }
    }

    private fun paintMute(c: IntArray) {
        c.copyInto(muteColors)
        muteBg.setColor(c[0])
        muteBg.setStroke(resources.getDimensionPixelSize(R.dimen.mute_stroke), c[1])
        muteIcon.imageTintList = ColorStateList.valueOf(c[2])
    }

    /** «Esperando a la PC»: the status dot breathes 1 → 0.4, 1200 ms per cycle. */
    private fun setPulse(on: Boolean) {
        if (on && visible && Motion.enabled()) {
            if (pulse == null) {
                pulse = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.4f).apply {
                    duration = 600
                    repeatMode = ValueAnimator.REVERSE
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            pulse?.cancel()
            pulse = null
            statusDot.alpha = 1f
        }
    }

    // ---- level meter --------------------------------------------------------------

    /** ~15 Hz while visible: takes the capture level, holds the peak and the clip lamp. */
    private val meterTick = object : Runnable {
        override fun run() {
            if (!visible) return
            val now = SystemClock.uptimeMillis()
            val muted = Controls.settings.mute
            val announce = meterModel.update(MicService.level.take(), muted, now)
            meter.show(meterModel.lit, meterModel.peakSegment, muted)
            setClip(meterModel.clipHeld(now))
            val live = Svc.of(MicService.status, MicService.running) == Svc.STREAMING
            val talking = muted && live && meterModel.speaking(now)
            if (talking != speakingOn) {
                speakingOn = talking
                speaking.text = if (talking) getString(R.string.speaking_muted) else ""
                if (mode == "third") speaking.visibility = if (talking) View.VISIBLE else View.GONE
            }
            @Suppress("DEPRECATION")
            if (announce) meter.announceForAccessibility(getString(R.string.clip_announce))
            root.postOnAnimationDelayed(this, METER_MS)
        }
    }

    private fun clipTarget(on: Boolean) = intArrayOf(
        if (on) getColor(R.color.danger) else 0,
        getColor(if (on) R.color.danger else R.color.line),
        getColor(if (on) R.color.danger_ink else R.color.text_2),
        getColor(if (on) R.color.danger_ink else R.color.unlit),
    )

    /** "Saturación": on at once (the dial arc in 120 ms), off with a 300 ms fade. */
    private fun setClip(on: Boolean) {
        dial.setClipping(on)
        if (on == clipOn) return
        clipOn = on
        clipAnim?.cancel()
        val target = clipTarget(on)
        if (on || !Motion.enabled()) {
            paintClip(target)
            return
        }
        val from = clipColors.copyOf()
        val mixed = IntArray(4)
        clipAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                for (i in 0 until 4) mixed[i] = argb.evaluate(a.animatedFraction, from[i], target[i]) as Int
                paintClip(mixed)
            }
            start()
        }
    }

    private fun paintClip(c: IntArray) {
        c.copyInto(clipColors)
        clipBg.setColor(c[0])
        clipBg.setStroke(dp.toInt().coerceAtLeast(1), c[1])
        clip.setTextColor(c[2])
        clipDot.setColor(c[3])
    }

    // ---- notice -----------------------------------------------------------------

    private val hideToast = Runnable {
        if (Motion.enabled()) {
            toast.animate().alpha(0f).translationY(16 * dp).setDuration(200)
                .setInterpolator(DecelerateInterpolator())
                .withEndAction { toast.visibility = View.INVISIBLE }.start()
        } else {
            toast.alpha = 0f
            toast.visibility = View.INVISIBLE
        }
    }

    /** Notice: in 200 ms (rises 16dp and fades in), stays 2.4 s, out 200 ms. */
    private fun showToast(message: String, fromPc: Boolean) {
        root.removeCallbacks(hideToast)
        toast.animate().cancel()
        toast.visibility = View.VISIBLE
        toastIcon.visibility = if (fromPc) View.VISIBLE else View.GONE
        toastText.text = message
        if (Motion.enabled()) {
            if (toast.alpha == 0f) toast.translationY = 16 * dp
            toast.animate().alpha(1f).translationY(0f).setDuration(200)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            toast.alpha = 1f
            toast.translationY = 0f
        }
        root.postDelayed(hideToast, 200 + 2400)
    }

    // ---- «Conexión» sheet -------------------------------------------------------

    private fun offscreen() {
        if (mode == "port") sheet.translationY = root.height.toFloat() else sheet.translationX = root.width.toFloat()
    }

    /** In 240 ms, out 200 ms; from the side, from the bottom in portrait, full window in one-third. */
    private fun showSheet(open: Boolean, animate: Boolean = true) {
        if (open == sheetOpen && sheet.visibility == (if (open) View.VISIBLE else View.GONE)) return
        sheetOpen = open
        val motion = animate && Motion.enabled() && root.width > 0
        sheet.animate().cancel()
        scrim.animate().cancel()
        if (open) {
            renderAddresses()
            sheet.visibility = View.VISIBLE
            scrim.visibility = View.VISIBLE
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (motion) {
                offscreen()
                sheet.animate().translationX(0f).translationY(0f).setDuration(240)
                    .setInterpolator(PathInterpolator(0.2f, 0.8f, 0.2f, 1f)).start()
                scrim.animate().alpha(1f).setDuration(240).setInterpolator(LinearInterpolator()).start()
            } else {
                sheet.translationX = 0f
                sheet.translationY = 0f
                scrim.alpha = 1f
            }
            sheetClose.post { moveFocus(sheetClose) }
            registerBack()
        } else {
            content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            val hide = Runnable {
                sheet.visibility = View.GONE
                scrim.visibility = View.GONE
            }
            if (motion) {
                sheet.animate().apply { if (mode == "port") translationY(root.height.toFloat()) else translationX(root.width.toFloat()) }
                    .setDuration(200).setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f)).withEndAction(hide).start()
                scrim.animate().alpha(0f).setDuration(200).setInterpolator(LinearInterpolator()).start()
            } else {
                scrim.alpha = 0f
                hide.run()
            }
            moveFocus(connBtn)
            unregisterBack()
        }
    }

    private fun moveFocus(v: View) {
        if (!v.isInTouchMode) v.requestFocus()
        v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    private fun registerBack() {
        if (Build.VERSION.SDK_INT < 33 || backCallback != null) return
        val cb = OnBackInvokedCallback { showSheet(false) }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
        backCallback = cb
    }

    private fun unregisterBack() {
        if (Build.VERSION.SDK_INT < 33) return
        (backCallback as? OnBackInvokedCallback)?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        backCallback = null
    }

    @Deprecated("Used below Android 13 and when predictive back is off")
    override fun onBackPressed() {
        if (sheetOpen) showSheet(false) else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (sheetOpen && event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) showSheet(false)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun copyToken() {
        val clip = ClipData.newPlainText("Mico token", Token.get(this))
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        showToast(getString(R.string.token_copied), fromPc = false)
    }

    // ---- service, permissions, battery (unchanged behaviour) ---------------------

    private fun batteryExempt() =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        startActivity(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        )
    }

    private fun onToggle() {
        if (MicService.running) {
            MicService.stop(this)
        } else if (hasMicPermission()) {
            statusNote = null
            MicService.start(this)
        } else {
            requestPerms()
        }
        render(full = true)
    }

    private fun startAndHide() {
        MicService.start(this)
        moveTaskToBack(true)
    }

    private fun hasMicPermission() =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(perms.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (hasMicPermission()) {
            statusNote = null
            MicService.start(this)
            if (autostart) moveTaskToBack(true)
        } else {
            statusNote = getString(R.string.need_mic_permission)
            render(full = true)
        }
    }
}
