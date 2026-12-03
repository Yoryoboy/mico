package dev.mico

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LevelTest {
    private fun pcm(vararg samples: Int): ByteArray =
        ByteArray(samples.size * 2).also { b -> samples.forEachIndexed { i, s -> b[2 * i] = s.toByte(); b[2 * i + 1] = (s shr 8).toByte() } }

    @Test fun scaleReportsThePeakOfWhatItProduces() {
        val buf = pcm(1000, -2000, 300)
        val r = Pcm.scale(buf, buf.size, 2f)
        assertArrayEquals(pcm(2000, -4000, 600), buf)
        assertEquals(4000, Pcm.peak(r))
        assertFalse(Pcm.clipped(r))
    }

    @Test fun scaleFlagsClippingWhenASampleSaturates() {
        val up = pcm(20000, 100)
        val r = Pcm.scale(up, up.size, 2f)
        assertEquals(32767, Pcm.peak(r))
        assertTrue(Pcm.clipped(r))

        val down = pcm(-20000)
        val d = Pcm.scale(down, down.size, 2f)
        assertArrayEquals(pcm(-32768), down)
        assertEquals(32768, Pcm.peak(d))
        assertTrue(Pcm.clipped(d))
    }

    @Test fun unityGainLeavesSamplesAndStillMeasures() {
        val buf = pcm(-1200, 900)
        val r = Pcm.scale(buf, buf.size, 1f)
        assertArrayEquals(pcm(-1200, 900), buf)
        assertEquals(1200, Pcm.peak(r))
        assertFalse(Pcm.clipped(r))
        // A sample already at the 16-bit limit is a clip.
        assertTrue(Pcm.clipped(Pcm.scale(pcm(32767), 2, 1f)))
        assertTrue(Pcm.clipped(Pcm.scale(pcm(-32768), 2, 1f)))
    }

    @Test fun levelMeasuresWithoutChangingTheBuffer() {
        val buf = pcm(5, -32768, 7)
        val r = Pcm.level(buf, buf.size)
        assertArrayEquals(pcm(5, -32768, 7), buf)
        assertEquals(32768, Pcm.peak(r))
        assertTrue(Pcm.clipped(r))
        assertEquals(0, Pcm.level(buf, 0))
    }

    @Test fun mutingProducesSilenceAndOnlyTheGivenLengthCounts() {
        val buf = pcm(3000, 30000)
        val r = Pcm.scale(buf, 2, 0f)
        assertArrayEquals(pcm(0, 30000), buf)
        assertEquals(0, Pcm.peak(r))
        assertFalse(Pcm.clipped(r))
        // An odd trailing byte is ignored.
        assertEquals(0, Pcm.peak(Pcm.level(pcm(30000), 1)))
    }

    @Test fun tapKeepsTheHighestPeakAndAnyClipUntilTaken() {
        val tap = LevelTap()
        assertEquals(0, tap.take())
        tap.publish(Pcm.scale(pcm(1000), 2, 1f))
        tap.publish(Pcm.scale(pcm(20000), 2, 2f)) // clips
        tap.publish(Pcm.scale(pcm(500), 2, 1f))
        val r = tap.take()
        assertEquals(32767, Pcm.peak(r))
        assertTrue(Pcm.clipped(r))
        assertEquals(0, tap.take())
        tap.publish(Pcm.scale(pcm(800), 2, 1f))
        assertEquals(800, Pcm.peak(tap.take()))
    }
}
