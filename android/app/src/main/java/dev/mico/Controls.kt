package dev.mico

import android.content.Context
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import kotlin.math.pow
import kotlin.math.roundToInt

/** Microphone settings the PC can change through the control channel. */
data class MicSettings(
    val mute: Boolean = false,
    /** Software gain in dB applied on the tablet, [MIN_GAIN_DB]..[MAX_GAIN_DB]. */
    val gainDb: Int = 0,
    /** Android noise suppressor. */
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
    /** Scales little-endian s16 samples in place, clipping to the 16-bit range. */
    fun scale(buf: ByteArray, len: Int, factor: Float) {
        if (factor == 1f) return
        var i = 0
        while (i + 1 < len) {
            val s = (buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)
            val v = (s * factor).roundToInt().coerceIn(-32768, 32767)
            buf[i] = v.toByte()
            buf[i + 1] = (v shr 8).toByte()
            i += 2
        }
    }
}

/**
 * Android's built-in capture effects, bound to the recorder of the current stream.
 * Toggled live from the control channel; released when the stream ends.
 */
class Effects {
    data class Availability(val ns: Boolean, val agc: Boolean, val aec: Boolean)

    companion object {
        private const val TAG = "Mico"
        val available: Availability by lazy {
            Availability(
                ns = NoiseSuppressor.isAvailable(),
                agc = AutomaticGainControl.isAvailable(),
                aec = AcousticEchoCanceler.isAvailable(),
            )
        }
    }

    private var ns: AudioEffect? = null
    private var agc: AudioEffect? = null
    private var aec: AudioEffect? = null

    /** Binds the effects to a new recorder and applies [s] (see [apply]). */
    @Synchronized
    fun attach(sessionId: Int, s: MicSettings, explicit: Set<String>) {
        release()
        if (available.ns) ns = create("ns") { NoiseSuppressor.create(sessionId) }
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
        if ("ns" in explicit) enable(ns, s.ns)
        if ("agc" in explicit) enable(agc, s.agc)
        if ("aec" in explicit) enable(aec, s.aec)
    }

    @Synchronized
    fun release() {
        listOf(ns, agc, aec).forEach { e -> try { e?.release() } catch (_: Exception) {} }
        ns = null; agc = null; aec = null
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
    fun command(ctx: Context, verb: String, key: String, value: String): MicSettings {
        val s = when (verb) {
            "SET" -> settings.with(key, value)
            "STEP" -> settings.step(key, value)
            else -> throw IllegalArgumentException("comando desconocido: $verb")
        }
        val explicit = if (verb == "SET" && key in MicSettings.EFFECT_KEYS) explicitEffects + key else explicitEffects
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putStringSet("fx_explicit", explicit)
            .putBoolean("mute", s.mute)
            .putInt("gain_db", s.gainDb)
            .putBoolean("ns", s.ns)
            .putBoolean("agc", s.agc)
            .putBoolean("aec", s.aec)
            .apply()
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
