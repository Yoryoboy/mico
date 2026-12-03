package dev.mico

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.log10
import kotlin.math.roundToInt

/*
 * Plain-Kotlin logic behind the tablet screen (no Android types), unit-tested on the JVM.
 */

/**
 * Level meter: 24 segments over -48..0 dBFS. The peak marker holds 1 s and then falls one
 * segment per refresh; the "Saturación" lamp holds 1.5 s after the last clip.
 */
class MeterModel {
    enum class Zone { SAFE, HOT, CLIP }

    companion object {
        const val SEGMENTS = 24
        private const val FLOOR_DB = -48.0
        const val PEAK_HOLD_MS = 1000L
        const val CLIP_HOLD_MS = 1500L
        const val SPEAKING_HOLD_MS = 1500L
        private const val ANNOUNCE_EVERY_MS = 10_000L
        /** Input level that counts as talking into a muted microphone. */
        private const val SPEAKING_DB = -34.0

        fun segmentsFor(peak: Int): Int {
            if (peak <= 0) return 0
            val n = ((dbfs(peak) - FLOOR_DB) / -FLOOR_DB * SEGMENTS).roundToInt()
            return n.coerceIn(0, SEGMENTS)
        }

        /** Colour zone of segment [i]: yellow above -12 dBFS, red above -3 dBFS. */
        fun zone(i: Int): Zone {
            val db = FLOOR_DB - FLOOR_DB * (i + 1) / SEGMENTS
            return when {
                db > -3 -> Zone.CLIP
                db > -12 -> Zone.HOT
                else -> Zone.SAFE
            }
        }

        private fun dbfs(peak: Int) = 20 * log10(peak / 32768.0)
    }

    /** Segments lit now. */
    var lit = 0
        private set
    private var peak = 0
    private var peakAt = 0L
    private var clipAt = Long.MIN_VALUE / 2
    private var speakAt = Long.MIN_VALUE / 2
    private var saidAt = Long.MIN_VALUE / 2

    /** Index of the held peak segment, or -1 when it is inside the lit bar. */
    val peakSegment: Int get() = if (peak > lit) peak - 1 else -1

    /**
     * Feeds one level (see [Pcm.scale]) taken at [nowMs]. Muted levels are the mic input:
     * they never clip. Returns true when the clip should be announced (at most every 10 s).
     */
    fun update(level: Int, muted: Boolean, nowMs: Long): Boolean {
        val p = Pcm.peak(level)
        val n = segmentsFor(p)
        lit = n
        if (n >= peak) {
            peak = n
            peakAt = nowMs
        } else if (nowMs - peakAt > PEAK_HOLD_MS) {
            peak = maxOf(n, peak - 1)
        }
        if (muted && p > 0 && dbfs(p) > SPEAKING_DB) speakAt = nowMs
        if (!muted && Pcm.clipped(level)) {
            clipAt = nowMs
            if (nowMs - saidAt > ANNOUNCE_EVERY_MS) {
                saidAt = nowMs
                return true
            }
        }
        return false
    }

    fun clipHeld(nowMs: Long): Boolean = nowMs - clipAt < CLIP_HOLD_MS

    /** "Estás hablando con el micrófono silenciado" stays 1.5 s after the last loud input. */
    fun speaking(nowMs: Long): Boolean = nowMs - speakAt <= SPEAKING_HOLD_MS
}

/** Gain dial geometry: 270° sweep, 0 dB at the top (270°), 4.5° per dB (canvas angles). */
object Dial {
    private const val DEG_PER_DB = 4.5f
    const val TOP = 270f
    const val START = 135f
    const val SWEEP = 270f

    fun clamp(db: Int): Int = db.coerceIn(MicSettings.MIN_GAIN_DB, MicSettings.MAX_GAIN_DB)

    fun angle(db: Int): Float = TOP + db * DEG_PER_DB
    fun angle(db: Float): Float = TOP + db * DEG_PER_DB

    /** Gain under a touch at ([dx], [dy]) from the centre (y down); the bottom gap snaps to the ends. */
    fun dbAt(dx: Double, dy: Double): Int {
        var a = Math.toDegrees(atan2(dy, dx))
        if (a < 0) a += 360
        if (a < 90) a += 360 // 90..450
        a = a.coerceIn(START.toDouble(), (START + SWEEP).toDouble())
        return clamp(Math.round((a - TOP) / DEG_PER_DB).toInt())
    }

    fun fillStart(db: Float): Float = minOf(angle(db), TOP)
    fun fillSweep(db: Float): Float = abs(angle(db) - TOP)
    fun fillStart(db: Int): Float = fillStart(db.toFloat())
    fun fillSweep(db: Int): Float = fillSweep(db.toFloat())

    /** On-screen value: "+6", "−6" (minus sign), "0". */
    fun format(db: Int): String = when {
        db > 0 -> "+$db"
        db < 0 -> "−${-db}"
        else -> "0"
    }

    /** Spoken value: "+6 dB", "-6 dB", "0 dB". */
    fun valueText(db: Int): String = (if (db > 0) "+$db" else "$db") + " dB"
}

/** What an effect chip shows. */
enum class FxState {
    ON, OFF,
    /** Never set from Mico: the recorder keeps Android's default ("Según Android"). */
    ANDROID,
    /** The tablet lacks the effect ("No disponible"). */
    UNAVAILABLE;

    /** Value for `SET <key> <value>` when the chip is tapped; null when it can't change. */
    fun tapValue(): String? = when (this) {
        ON -> "off"
        OFF, ANDROID -> "on"
        UNAVAILABLE -> null
    }

    companion object {
        fun of(key: String, s: MicSettings, explicit: Set<String>, available: Effects.Availability): FxState {
            val (has, on) = when (key) {
                "ns" -> available.ns to s.ns
                "agc" -> available.agc to s.agc
                "aec" -> available.aec to s.aec
                else -> throw IllegalArgumentException(key)
            }
            return when {
                !has -> UNAVAILABLE
                key !in explicit -> ANDROID
                on -> ON
                else -> OFF
            }
        }
    }
}

/** Service state as the screen shows it, from [MicService.status] and [MicService.running]. */
enum class Svc {
    STREAMING, WAITING,
    /** Streaming, but Android feeds silence (another app has the mic, or no background access). */
    SILENCED,
    STOPPED,
    /** Running with another message (errors). */
    OTHER;

    companion object {
        fun of(status: String, running: Boolean): Svc = when {
            !running -> STOPPED
            status.startsWith("Transmitiendo") -> STREAMING
            status.startsWith("Esperando") -> WAITING
            status.startsWith("Micrófono silenciado por Android") -> SILENCED
            else -> OTHER
        }

        /** "OPUS/UDP" from "Transmitiendo a la PC (OPUS/UDP)"; null for v1 or other states. */
        fun transport(status: String): String? {
            if (!status.startsWith("Transmitiendo")) return null
            val open = status.lastIndexOf('(')
            val close = status.lastIndexOf(')')
            return if (open in 0 until close) status.substring(open + 1, close) else null
        }
    }
}

/** What the screen last showed. */
data class UiSnapshot(val settings: MicSettings, val explicit: Set<String>)

/** A setting that changed without the screen asking (from the PC). */
sealed class PcChange {
    data class Mute(val on: Boolean) : PcChange()
    data class Gain(val db: Int) : PcChange()
    data class Effect(val key: String, val on: Boolean) : PcChange()

    companion object {
        fun between(old: UiSnapshot, new: UiSnapshot, available: Effects.Availability): List<PcChange> {
            val out = ArrayList<PcChange>(3)
            if (old.settings.mute != new.settings.mute) out += Mute(new.settings.mute)
            if (old.settings.gainDb != new.settings.gainDb) out += Gain(new.settings.gainDb)
            for (k in listOf("ns", "agc", "aec")) {
                val was = FxState.of(k, old.settings, old.explicit, available)
                val now = FxState.of(k, new.settings, new.explicit, available)
                if (was != now && (now == FxState.ON || now == FxState.OFF)) out += Effect(k, now == FxState.ON)
            }
            return out
        }
    }
}
