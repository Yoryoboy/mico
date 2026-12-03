package dev.mico

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ControlsTest {
    private val all = Effects.Availability(ns = true, agc = true, aec = false)

    @Test fun defaultsAreNeutral() {
        val s = MicSettings()
        assertEquals(1f, s.factor())
        assertEquals("STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=0", s.line(all))
    }

    @Test fun setBooleansAcceptAllSpellings() {
        val s = MicSettings()
        assertEquals(true, s.with("mute", "1").mute)
        assertEquals(true, s.with("ns", "on").ns)
        assertEquals(true, s.with("agc", "true").agc)
        assertEquals(true, s.with("aec", "toggle").aec)
        assertEquals(false, s.with("aec", "toggle").with("aec", "toggle").aec)
        assertEquals(false, s.with("mute", "1").with("mute", "off").mute)
    }

    @Test fun setGainIsAbsoluteAndBounded() {
        val s = MicSettings()
        assertEquals(6, s.with("gain", "6").gainDb)
        assertEquals(6, s.with("gain", "+6").gainDb)
        assertEquals(-30, s.with("gain", "-30").gainDb)
        assertEquals(30, s.with("gain", "30").gainDb)
        assertThrows(IllegalArgumentException::class.java) { s.with("gain", "31") }
        assertThrows(IllegalArgumentException::class.java) { s.with("gain", "-31") }
        assertThrows(IllegalArgumentException::class.java) { s.with("gain", "loud") }
    }

    @Test fun stepGainIsRelativeAndClamped() {
        val s = MicSettings(gainDb = 28)
        assertEquals(25, s.step("gain", "-3").gainDb)
        assertEquals(30, s.step("gain", "+3").gainDb)
        assertEquals(-30, MicSettings(gainDb = -29).step("gain", "-5").gainDb)
        assertEquals(30, s.step("gain", Int.MAX_VALUE.toString()).gainDb)
        assertEquals(-30, s.step("gain", Int.MIN_VALUE.toString()).gainDb)
        assertThrows(IllegalArgumentException::class.java) { s.step("ns", "1") }
        assertThrows(IllegalArgumentException::class.java) { s.step("gain", "x") }
        assertThrows(IllegalArgumentException::class.java) { s.step("gain", "") }
        // Beyond Int and Long: still clamped, as documented.
        assertEquals(30, s.step("gain", "+99999999999").gainDb)
        assertEquals(30, s.step("gain", "999999999999999999999999").gainDb)
        assertEquals(-30, s.step("gain", "-999999999999999999999999").gainDb)
    }

    @Test fun badInputLeavesSettingsUnchanged() {
        val s = MicSettings(mute = true, gainDb = 4, ns = true)
        assertThrows(IllegalArgumentException::class.java) { s.with("volume", "1") }
        assertThrows(IllegalArgumentException::class.java) { s.with("mute", "maybe") }
        assertEquals(MicSettings(mute = true, gainDb = 4, ns = true), s)
    }

    @Test fun muteZeroesAndGainScales() {
        assertEquals(0f, MicSettings(mute = true, gainDb = 12).factor())
        assertEquals(2f, MicSettings(gainDb = 6).factor(), 0.01f)
        assertEquals(0.5f, MicSettings(gainDb = -6).factor(), 0.01f)
    }

    private fun pcm(vararg samples: Int): ByteArray =
        samples.flatMap { listOf(it.toByte(), (it shr 8).toByte()) }.toByteArray()

    @Test fun scaleAppliesFactorAndClips() {
        val buf = pcm(1000, -1000, 20000, -20000)
        Pcm.scale(buf, buf.size, 2f)
        assertArrayEquals(pcm(2000, -2000, 32767, -32768), buf)
    }

    @Test fun scaleZeroSilencesOnlyTheGivenLength() {
        val buf = pcm(1234, -1234, 555)
        Pcm.scale(buf, 4, 0f)
        assertArrayEquals(pcm(0, 0, 555), buf)
    }
}
