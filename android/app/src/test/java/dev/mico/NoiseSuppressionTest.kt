package dev.mico

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseSuppressionTest {

    /** Records what the stream does with the native state; marks processed frames. */
    private class Fake : Denoiser {
        var processed = mutableListOf<Int>()
        var closed = 0
        override fun process(pcm: ByteArray, frames: Int) {
            processed += frames
            for (i in 0 until frames * RnNoise.FRAME_BYTES) pcm[i] = 7
        }
        override fun close() { closed++ }
    }

    private class Factory(private val fail: Boolean = false) : () -> Denoiser? {
        val made = mutableListOf<Fake>()
        override fun invoke(): Denoiser? = if (fail) null else Fake().also { made += it }
    }

    private val on = Effects.Availability(ns = true, agc = false, aec = true)

    // ---- frame-size guard ----------------------------------------------------------

    @Test fun onlyWholeTenMillisecondFramesAreDenoised() {
        assertEquals(960, RnNoise.FRAME_BYTES)
        assertEquals(1, RnNoise.frames(960))   // PCM chunk: 10 ms
        assertEquals(2, RnNoise.frames(1920))  // Opus chunk: 20 ms
        assertEquals(0, RnNoise.frames(0))
        assertEquals(0, RnNoise.frames(-2))
        assertEquals(0, RnNoise.frames(958))   // short read
        assertEquals(0, RnNoise.frames(962))
        assertEquals(0, RnNoise.frames(1440))  // 15 ms
    }

    @Test fun aChunkThatIsNotWholeFramesGoesOutUntouched() {
        val f = Factory()
        val ns = NoiseSuppression(f).apply { update(true) }
        val buf = ByteArray(1920) { 1 }
        assertFalse(ns.process(buf, 958))
        assertFalse(ns.process(buf, 0))
        assertArrayEquals(ByteArray(1920) { 1 }, buf)
        assertEquals(emptyList<Int>(), f.made.single().processed)

        assertTrue(ns.process(buf, 960))
        assertTrue(ns.process(buf, 1920))
        assertEquals(listOf(1, 2), f.made.single().processed)
        assertTrue(buf.all { it == 7.toByte() })
    }

    // ---- state lifecycle -------------------------------------------------------------

    @Test fun stateExistsOnlyWhileOn() {
        val f = Factory()
        val ns = NoiseSuppression(f)
        assertFalse(ns.active)
        assertFalse(ns.process(ByteArray(960), 960)) // off: nothing runs

        ns.update(true)
        ns.update(true) // unchanged: the same state keeps running
        assertTrue(ns.active)
        assertEquals(1, f.made.size)

        ns.update(false)
        assertFalse(ns.active)
        assertEquals(1, f.made[0].closed)
        ns.update(false)
        assertEquals(1, f.made[0].closed) // freed once

        ns.update(true) // back on during the same stream: a fresh state
        assertEquals(2, f.made.size)
        ns.close() // stream ends
        assertFalse(ns.active)
        assertEquals(1, f.made[1].closed)
    }

    @Test fun failedCreationMeansNoDenoiseAndIsRetried() {
        val f = Factory(fail = true)
        val ns = NoiseSuppression(f)
        ns.update(true)
        assertFalse(ns.active)
        val buf = ByteArray(960) { 3 }
        assertFalse(ns.process(buf, 960))
        assertArrayEquals(ByteArray(960) { 3 }, buf)
        ns.close()
    }

    @Test fun denoiseOnlyWhenTheUserTurnedItOnAndItIsAvailable() {
        assertTrue(NoiseSuppression.wanted(MicSettings(ns = true), setOf("ns"), on))
        assertFalse(NoiseSuppression.wanted(MicSettings(ns = false), setOf("ns"), on))
        // Never set from Mico ("Según Android"): no RNNoise.
        assertFalse(NoiseSuppression.wanted(MicSettings(ns = true), emptySet(), on))
        val noLib = Effects.Availability(ns = false, agc = false, aec = true)
        assertFalse(NoiseSuppression.wanted(MicSettings(ns = true), setOf("ns"), noLib))
        // Other effects do not matter.
        assertTrue(NoiseSuppression.wanted(MicSettings(ns = true, aec = true, agc = true), setOf("ns", "aec"), on))
    }

    // ---- availability ------------------------------------------------------------------

    @Test fun noiseSuppressionIsAvailableExactlyWhenTheLibraryLoaded() {
        val loaded = Effects.availability(rnnoise = true, agc = false, aec = true)
        assertEquals(Effects.Availability(ns = true, agc = false, aec = true), loaded)
        val missing = Effects.availability(rnnoise = false, agc = true, aec = false)
        assertEquals(Effects.Availability(ns = false, agc = true, aec = false), missing)

        val s = MicSettings(ns = true)
        assertEquals("STATE mute=0 gain=0 ns=1 agc=0 aec=0 has_ns=1 has_agc=0 has_aec=1", s.line(loaded))
        assertEquals("STATE mute=0 gain=0 ns=1 agc=0 aec=0 has_ns=0 has_agc=1 has_aec=0", s.line(missing))
        // The UI shows "No disponible" for ns when the library failed to load.
        assertEquals(FxState.ON, FxState.of("ns", s, setOf("ns"), loaded))
        assertEquals(FxState.UNAVAILABLE, FxState.of("ns", s, setOf("ns"), missing))
        assertEquals(null, FxState.UNAVAILABLE.tapValue())
    }
}
