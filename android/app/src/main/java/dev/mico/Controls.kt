package dev.mico

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.util.Log
import kotlin.math.pow
import kotlin.math.roundToInt

/** Microphone settings the PC can change through the control channel. */
data class MicSettings(
    val mute: Boolean = false,
    /** Software gain in dB applied on the tablet, [MIN_GAIN_DB]..[MAX_GAIN_DB]. */
    val gainDb: Int = 0,
    /** Noise suppression: RNNoise, run on the tablet (see [NoiseSuppression]). */
    val ns: Boolean = false,
    /** Android automatic gain control. */
    val agc: Boolean = false,
    /** Android acoustic echo canceler. */
    val aec: Boolean = false,
) {
    companion object {
        const val MIN_GAIN_DB = -30
        const val MAX_GAIN_DB = 30
        val EFFECT_KEYS = setOf("ns", "agc", "aec")
        private val INTEGER = Regex("-?[0-9]+")
    }

    /**
     * Returns a copy with [key] set to [value]. Keys: mute, gain, ns, agc, aec.
     * Booleans accept 1/0, on/off, true/false and "toggle"; gain is in whole dB.
     */
    fun with(key: String, value: String): MicSettings = when (key) {
        "mute" -> copy(mute = parseBool(value, mute))
        "ns" -> copy(ns = parseBool(value, ns))
        "agc" -> copy(agc = parseBool(value, agc))
        "aec" -> copy(aec = parseBool(value, aec))
        "gain" -> copy(gainDb = parseGain(value))
        else -> throw IllegalArgumentException("clave desconocida: $key")
    }

    private fun parseBool(v: String, current: Boolean): Boolean = when (v.lowercase()) {
        "1", "on", "true" -> true
        "0", "off", "false" -> false
        "toggle" -> !current
        else -> throw IllegalArgumentException("valor inválido: $v")
    }

    private fun parseGain(v: String): Int {
        val db = v.removePrefix("+").toIntOrNull()
            ?: throw IllegalArgumentException("ganancia inválida: $v")
        if (db !in MIN_GAIN_DB..MAX_GAIN_DB) {
            throw IllegalArgumentException("ganancia fuera de rango ($MIN_GAIN_DB..$MAX_GAIN_DB): $v")
        }
        return db
    }

    /** Returns a copy with [key] changed by [delta]; only "gain" supports it, clamped to range. */
    fun step(key: String, delta: String): MicSettings {
        if (key != "gain") throw IllegalArgumentException("STEP solo admite gain")
        val digits = delta.removePrefix("+")
        if (!INTEGER.matches(digits)) throw IllegalArgumentException("paso inválido: $delta")
        // Any integer is accepted: saturate the delta first so the sum never overflows.
        val span = (MAX_GAIN_DB - MIN_GAIN_DB).toBigInteger()
        val d = digits.toBigInteger().coerceIn(-span, span).toInt()
        return copy(gainDb = (gainDb + d).coerceIn(MIN_GAIN_DB, MAX_GAIN_DB))
    }

    /** Linear factor for 16-bit samples: 0 when muted. */
    fun factor(): Float = if (mute) 0f else 10f.pow(gainDb / 20f)

    /** Wire form: `STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=1`. */
    fun line(available: Effects.Availability): String =
        "STATE mute=${b(mute)} gain=$gainDb ns=${b(ns)} agc=${b(agc)} aec=${b(aec)} " +
            "has_ns=${b(available.ns)} has_agc=${b(available.agc)} has_aec=${b(available.aec)}"

    private fun b(v: Boolean) = if (v) "1" else "0"
}

object Pcm {
    /** Flag in a level result: a sample hit the 16-bit limit. */
    const val CLIP = 1 shl 16
    private const val PEAK_MASK = CLIP - 1

    /**
     * Scales little-endian s16 samples in place, clipping to the 16-bit range.
     * Returns the level of the result: peak (0..32768, see [peak]) plus [CLIP] if any
     * sample sits at the limit (see [clipped]). Allocation-free.
     */
    fun scale(buf: ByteArray, len: Int, factor: Float): Int {
        if (factor == 1f) return level(buf, len)
        var peak = 0
        var clip = false
        var i = 0
        while (i + 1 < len) {
            val s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
            val v = (s * factor).roundToInt().coerceIn(-32768, 32767)
            buf[i] = v.toByte()
            buf[i + 1] = (v shr 8).toByte()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            if (v == 32767 || v == -32768) clip = true
            i += 2
        }
        return if (clip) peak or CLIP else peak
    }

    /** Level of little-endian s16 samples without changing them (same result as [scale]). */
    fun level(buf: ByteArray, len: Int): Int {
        var peak = 0
        var clip = false
        var i = 0
        while (i + 1 < len) {
            val v = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            if (v == 32767 || v == -32768) clip = true
            i += 2
        }
        return if (clip) peak or CLIP else peak
    }

    fun peak(level: Int): Int = level and PEAK_MASK
    fun clipped(level: Int): Boolean = level and CLIP != 0
}

/**
 * Hands the capture level to the UI: the audio thread [publish]es one level per chunk,
 * the UI [take]s the highest peak (and any clip) since its last look. Lock- and
 * allocation-free.
 */
class LevelTap {
    private val acc = java.util.concurrent.atomic.AtomicInteger()

    fun publish(level: Int) {
        while (true) {
            val old = acc.get()
            val peak = maxOf(Pcm.peak(old), Pcm.peak(level))
            val new = peak or ((old or level) and Pcm.CLIP)
            if (new == old || acc.compareAndSet(old, new)) return
        }
    }

    fun take(): Int = acc.getAndSet(0)
}

/**
 * Android's built-in capture effects (AGC and AEC), bound to the recorder of the current
 * stream. Toggled live from the control channel; released when the stream ends. Noise
 * suppression is not an Android effect: RNNoise runs in the app ([NoiseSuppression]).
 */
class Effects {
    data class Availability(val ns: Boolean, val agc: Boolean, val aec: Boolean)

    companion object {
        private const val TAG = "Mico"

        /** ns follows the bundled RNNoise library; agc and aec what Android offers. */
        fun availability(rnnoise: Boolean, agc: Boolean, aec: Boolean): Availability =
            Availability(ns = rnnoise, agc = agc, aec = aec)

        val available: Availability by lazy {
            availability(
                rnnoise = RnNoise.available,
                agc = AutomaticGainControl.isAvailable(),
                aec = AcousticEchoCanceler.isAvailable(),
            )
        }
    }

    private var agc: AudioEffect? = null
    private var aec: AudioEffect? = null

    /** Binds the effects to a new recorder and applies [s] (see [apply]). */
    @Synchronized
    fun attach(sessionId: Int, s: MicSettings, explicit: Set<String>) {
        release()
        if (available.agc) agc = create("agc") { AutomaticGainControl.create(sessionId) }
        if (available.aec) aec = create("aec") { AcousticEchoCanceler.create(sessionId) }
        apply(s, explicit)
    }

    /**
     * Applies the settings to the effects the user has set at least once ([explicit]);
     * an effect never set keeps Android's default for the recorder.
     */
    @Synchronized
    fun apply(s: MicSettings, explicit: Set<String>) {
        if ("agc" in explicit) enable(agc, s.agc)
        if ("aec" in explicit) enable(aec, s.aec)
    }

    @Synchronized
    fun release() {
        listOf(agc, aec).forEach { e -> try { e?.release() } catch (_: Exception) {} }
        agc = null; aec = null
    }

    private fun create(name: String, make: () -> AudioEffect?): AudioEffect? = try {
        make()
    } catch (e: Exception) {
        Log.w(TAG, "effect $name unavailable", e)
        null
    }

    private fun enable(e: AudioEffect?, on: Boolean) {
        try { e?.enabled = on } catch (ex: Exception) { Log.w(TAG, "effect toggle failed", ex) }
    }
}

/**
 * Capture path for the recorder. Qualcomm HALs run their echo canceller (Fluence) only on
 * the voice-call path, so explicitly turning AEC on moves the capture to
 * VOICE_COMMUNICATION; everything else stays on MIC, including noise suppression (RNNoise
 * runs in the app on any path) and AGC.
 */
enum class Capture {
    MIC, VOICE;

    companion object {
        fun of(s: MicSettings, explicit: Set<String>, available: Effects.Availability): Capture =
            if (available.aec && s.aec && "aec" in explicit) VOICE else MIC
    }
}

/** Process-wide settings, persisted so they survive reconnects and restarts. */
object Controls {
    private const val PREFS = "mico"

    @Volatile var settings = MicSettings()
        private set
    /** Effects of the recorder currently streaming, if any. */
    @Volatile var effects: Effects? = null
    /** Effects the user has set at least once (on or off); the others keep Android's default. */
    @Volatile var explicitEffects: Set<String> = emptySet()
        private set
    @Volatile var onChange: (() -> Unit)? = null

    /** Synchronized with [command] so a reload never overwrites a just-acknowledged change. */
    @Synchronized
    fun load(ctx: Context) {
        // First per-process init point (Activity and Service): the RNNoise model is read
        // from assets here, so [Effects.available] never reports ns before it was loaded.
        RnNoise.install(ctx.assets)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        settings = MicSettings(
            mute = p.getBoolean("mute", false),
            gainDb = p.getInt("gain_db", 0).coerceIn(MicSettings.MIN_GAIN_DB, MicSettings.MAX_GAIN_DB),
            ns = p.getBoolean("ns", false),
            agc = p.getBoolean("agc", false),
            aec = p.getBoolean("aec", false),
        )
        explicitEffects = p.getStringSet("fx_explicit", null).orEmpty() intersect MicSettings.EFFECT_KEYS
    }

    /**
     * Runs one control command (`SET <key> <value>` or `STEP gain <delta>`) and persists
     * the result. Throws IllegalArgumentException on bad input, leaving settings unchanged.
     */
    @Synchronized
    fun command(ctx: Context, verb: String, key: String, value: String): MicSettings =
        command(ctx, verb, key, value, persist = true)

    /**
     * Same as [command]; with [persist] false the change applies live but is not written
     * (the tablet's gain dial while dragging, committed with a persisted call on release).
     */
    @Synchronized
    fun command(ctx: Context, verb: String, key: String, value: String, persist: Boolean): MicSettings {
        val s = when (verb) {
            "SET" -> settings.with(key, value)
            "STEP" -> settings.step(key, value)
            else -> throw IllegalArgumentException("comando desconocido: $verb")
        }
        val explicit = if (verb == "SET" && key in MicSettings.EFFECT_KEYS) explicitEffects + key else explicitEffects
        if (persist) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet("fx_explicit", explicit)
                .putBoolean("mute", s.mute)
                .putInt("gain_db", s.gainDb)
                .putBoolean("ns", s.ns)
                .putBoolean("agc", s.agc)
                .putBoolean("aec", s.aec)
                .apply()
        }
        settings = s
        explicitEffects = explicit
        effects?.apply(s, explicit)
        onChange?.invoke()
        return s
    }

    fun line(): String = settings.line(Effects.available)

    /** One-line summary for the tablet UI. */
    fun summary(): String {
        val s = settings
        val fx = listOfNotNull(
            "supresión de ruido".takeIf { s.ns },
            "ganancia automática".takeIf { s.agc },
            "cancelación de eco".takeIf { s.aec },
        ).ifEmpty { listOf("sin efectos") }.joinToString(", ")
        val gain = if (s.gainDb > 0) "+${s.gainDb}" else "${s.gainDb}"
        return (if (s.mute) "SILENCIADO · " else "") + "Ganancia $gain dB · $fx"
    }
}
