package dev.mico

import android.content.res.AssetManager
import android.util.Log

/** Denoises 16-bit little-endian mono PCM in place, one or more whole frames at a time. */
interface Denoiser : AutoCloseable {
    /** Denoises the first [frames] frames ([RnNoise.FRAME_SAMPLES] samples each) of [pcm]. */
    fun process(pcm: ByteArray, frames: Int)
}

/**
 * RNNoise (xiph.org, BSD-3-Clause), built into the app as `libmico_rnnoise.so`: one
 * denoiser state per instance, created by [create] and freed by [close]. Not thread-safe;
 * [process] neither allocates nor copies (the array is pinned for the native call).
 *
 * The network weights are not compiled in: they ship as the binary asset [MODEL_ASSET]
 * (about 0.8 MB, see cpp/rnnoise/README.md) and are loaded with [install], so the native
 * library builds without the 14.9 MB of C arrays.
 */
class RnNoise private constructor(private var handle: Long) : Denoiser {

    companion object {
        /** 10 ms at 48 kHz: RNNoise's fixed frame. */
        const val FRAME_SAMPLES = 480
        const val FRAME_BYTES = FRAME_SAMPLES * 2

        /** The vendored v0.2 "little" model, stored uncompressed in the APK. */
        const val MODEL_ASSET = "rnnoise/little.rnn"
        private const val TAG = "Mico"

        /** The model bytes, read once by [install]; null when the asset is missing. */
        @Volatile private var model: ByteArray? = null
        @Volatile private var installed = false

        /**
         * Reads [MODEL_ASSET] from the app's assets once; later calls do nothing. Called
         * from [Controls.load], before anything asks [available].
         */
        @Synchronized
        fun install(assets: AssetManager) {
            if (installed) return
            installed = true
            model = readModel(assets)
        }

        /**
         * The model bytes, or null when the asset is missing or unreadable (logged). The
         * asset is stored uncompressed so [AssetManager.openFd] works; a normal read is the
         * fallback if it does not.
         */
        private fun readModel(assets: AssetManager): ByteArray? = try {
            assets.openFd(MODEL_ASSET).use { it.createInputStream().use { s -> s.readBytes() } }
        } catch (e: Exception) { // FileNotFoundException when the asset is compressed
            Log.w(TAG, "RNNoise model $MODEL_ASSET is not stored uncompressed", e)
            try {
                assets.open(MODEL_ASSET).use { it.readBytes() }
            } catch (e2: Exception) {
                Log.w(TAG, "RNNoise model $MODEL_ASSET unavailable: noise suppression is off", e2)
                null
            }
        }

        /** Whether the native library loaded, which only [available] needs. */
        private val libraryLoaded: Boolean by lazy {
            try {
                System.loadLibrary("mico_rnnoise")
                true
            } catch (e: Throwable) { // UnsatisfiedLinkError, SecurityException
                Log.w(TAG, "RNNoise unavailable", e)
                false
            }
        }

        /**
         * Whether noise suppression can run: the library loaded and its model is there.
         * Without the model there is no denoiser, so ns is reported as unavailable
         * (`has_ns=0`, the chip shows "No disponible") and the stream keeps running.
         */
        val available: Boolean get() = libraryLoaded && model != null

        /** A new denoiser, or null when the library or the native state is unavailable. */
        fun create(): RnNoise? {
            if (!available) return null
            val bytes = model ?: return null
            val h = nativeCreateWithModel(bytes)
            if (h == 0L) {
                // A readable but unusable model stays unusable: report ns as unavailable.
                Log.w(TAG, "RNNoise could not load its model: noise suppression is off")
                model = null
                return null
            }
            return RnNoise(h)
        }

        /**
         * Whole RNNoise frames in a chunk of [len] bytes, or 0 when the chunk is not an exact
         * multiple of [FRAME_BYTES] (such a chunk is sent without denoising).
         */
        fun frames(len: Int): Int = if (len > 0 && len % FRAME_BYTES == 0) len / FRAME_BYTES else 0

        /** Builds a denoiser from [model], a weights blob; the bytes live on in native memory. */
        @JvmStatic private external fun nativeCreateWithModel(model: ByteArray): Long
        @JvmStatic private external fun nativeDestroy(handle: Long)
        @JvmStatic private external fun nativeProcess(handle: Long, pcm: ByteArray, frames: Int)
    }

    override fun process(pcm: ByteArray, frames: Int) {
        if (handle == 0L || frames <= 0 || frames * FRAME_BYTES > pcm.size) return
        nativeProcess(handle, pcm, frames)
    }

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }
}

/**
 * Noise suppression of one stream: holds a [Denoiser] only while ns is on, so the state
 * is created when ns turns on, freed when it turns off ([update]) or the stream ends
 * ([close]). Used by the capture thread only.
 */
class NoiseSuppression(private val create: () -> Denoiser?) : AutoCloseable {

    companion object {
        /** Denoise only when the user turned ns on (an effect never set stays off) and it is available. */
        fun wanted(s: MicSettings, explicit: Set<String>, available: Effects.Availability): Boolean =
            available.ns && s.ns && "ns" in explicit
    }

    private var denoiser: Denoiser? = null

    /** Whether a denoiser state is currently held. */
    val active: Boolean get() = denoiser != null

    /** Follows the switch: creates the state on [on] (retrying if creation failed), frees it on off. */
    fun update(on: Boolean) {
        if (on) {
            if (denoiser == null) denoiser = create()
        } else {
            denoiser?.close()
            denoiser = null
        }
    }

    /**
     * Denoises a captured chunk of [len] bytes in place. Returns false (chunk untouched)
     * when off or when [len] is not a whole number of frames.
     */
    fun process(buf: ByteArray, len: Int): Boolean {
        val d = denoiser ?: return false
        val frames = RnNoise.frames(len)
        if (frames == 0) return false
        d.process(buf, frames)
        return true
    }

    override fun close() = update(false)
}
