package dev.mico

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow
import kotlin.math.roundToInt

class UiModelTest {
    /** 16-bit peak for a level in dBFS. */
    private fun peakAt(db: Double): Int = (32768 * 10.0.pow(db / 20)).roundToInt()
    private fun level(db: Double, clip: Boolean = false) = peakAt(db) or (if (clip) Pcm.CLIP else 0)

    // ---- meter -------------------------------------------------------------------

    @Test fun meterMapsMinus48To0DbfsOnto24Segments() {
        assertEquals(0, MeterModel.segmentsFor(0))
        assertEquals(0, MeterModel.segmentsFor(peakAt(-48.0)))
        assertEquals(0, MeterModel.segmentsFor(peakAt(-60.0)))
        assertEquals(12, MeterModel.segmentsFor(peakAt(-24.0)))
        assertEquals(22, MeterModel.segmentsFor(peakAt(-4.0)))
        assertEquals(24, MeterModel.segmentsFor(32767))
        assertEquals(24, MeterModel.segmentsFor(32768))
    }

    @Test fun meterLightsRealisticPeaksOnThe04Scale() {
        // 04: 24 segments over -48..0 dBFS of the sample peak.
        assertEquals(18, MeterModel.segmentsFor(8000))   // -12.2 dBFS: three quarters
        assertEquals(24, MeterModel.segmentsFor(32767))  // full scale: all of them
        assertEquals(21, MeterModel.segmentsFor(16000))  // -6.2 dBFS
        assertEquals(12, MeterModel.segmentsFor(2048))   // -24 dBFS
        assertEquals(1, MeterModel.segmentsFor(164))     // -46 dBFS: a quiet room
    }

    @Test fun loudSpeechFillsTheMeterEndToEnd() {
        // A 20 ms chunk of a 440 Hz tone with RMS ~8000 (peak ~11300), gain +1 dB, as
        // MicService publishes it, read once by the UI after three chunks.
        val chunk = ByteArray(1920)
        val tap = LevelTap()
        repeat(3) {
            for (i in 0 until 960) {
                val v = (11300 * Math.sin(2 * Math.PI * 440 * i / 48000.0)).roundToInt()
                chunk[2 * i] = v.toByte()
                chunk[2 * i + 1] = (v shr 8).toByte()
            }
            tap.publish(Pcm.scale(chunk, chunk.size, MicSettings(gainDb = 1).factor()))
        }
        val m = MeterModel()
        m.update(tap.take(), muted = false, nowMs = 0)
        assertEquals(20, m.lit)
        assertEquals(-1, m.peakSegment)
    }

    @Test fun meterColorsByZone() {
        // Segment i stands for -48 + 2 * (i + 1) dBFS: yellow above -12, red above -3.
        assertEquals(MeterModel.Zone.SAFE, MeterModel.zone(17))  // -12
        assertEquals(MeterModel.Zone.HOT, MeterModel.zone(18))   // -10
        assertEquals(MeterModel.Zone.HOT, MeterModel.zone(21))   // -4
        assertEquals(MeterModel.Zone.CLIP, MeterModel.zone(22))  // -2
        assertEquals(MeterModel.Zone.CLIP, MeterModel.zone(23))  // 0
        assertEquals(MeterModel.Zone.SAFE, MeterModel.zone(0))
    }

    @Test fun peakHoldsOneSecondThenFallsOneSegmentPerFrame() {
        val m = MeterModel()
        m.update(level(-8.0), muted = false, nowMs = 0)          // 20 segments
        assertEquals(20, m.lit)
        assertEquals(-1, m.peakSegment)                          // the peak is inside the lit bar
        m.update(level(-38.0), muted = false, nowMs = 66)         // 5 segments
        assertEquals(5, m.lit)
        assertEquals(19, m.peakSegment)
        m.update(level(-38.0), muted = false, nowMs = 1000)
        assertEquals(19, m.peakSegment)                          // still held at exactly 1 s
        m.update(level(-38.0), muted = false, nowMs = 1066)
        assertEquals(18, m.peakSegment)                          // falls one segment
        m.update(level(-38.0), muted = false, nowMs = 1132)
        assertEquals(17, m.peakSegment)
        m.update(level(-12.0), muted = false, nowMs = 1198)       // 18 segments reach the peak again
        assertEquals(18, m.lit)
        assertEquals(-1, m.peakSegment)
        m.update(0, muted = false, nowMs = 1264)
        assertEquals(17, m.peakSegment)                          // held again for 1 s from 1198
        m.update(0, muted = false, nowMs = 2198)
        assertEquals(17, m.peakSegment)
        m.update(0, muted = false, nowMs = 2264)
        assertEquals(16, m.peakSegment)
    }

    @Test fun peakNeverFallsBelowTheLitBar() {
        val m = MeterModel()
        m.update(level(-8.0), muted = false, nowMs = 0)
        m.update(level(-10.0), muted = false, nowMs = 2000)      // 19 lit, peak 20 decays to 19
        assertEquals(19, m.lit)
        assertEquals(-1, m.peakSegment)
    }

    @Test fun clipLampHoldsOneAndAHalfSecondsAfterTheLastClip() {
        val m = MeterModel()
        assertFalse(m.clipHeld(0))
        m.update(level(0.0, clip = true), muted = false, nowMs = 100)
        assertTrue(m.clipHeld(100))
        m.update(level(-20.0), muted = false, nowMs = 700)
        assertTrue(m.clipHeld(1599))
        assertFalse(m.clipHeld(1600))
        m.update(level(0.0, clip = true), muted = false, nowMs = 1500) // a new clip restarts the hold
        assertTrue(m.clipHeld(2999))
        assertFalse(m.clipHeld(3000))
    }

    @Test fun clipWhileMutedIsIgnored() {
        val m = MeterModel()
        m.update(level(0.0, clip = true), muted = true, nowMs = 0)
        assertFalse(m.clipHeld(0))
    }

    @Test fun clipIsAnnouncedAtMostEveryTenSeconds() {
        val m = MeterModel()
        assertTrue(m.update(level(0.0, clip = true), muted = false, nowMs = 0))
        assertFalse(m.update(level(0.0, clip = true), muted = false, nowMs = 5000))
        assertFalse(m.update(level(-30.0), muted = false, nowMs = 10_001))
        assertTrue(m.update(level(0.0, clip = true), muted = false, nowMs = 10_001))
    }

    @Test fun speakingWhileMutedShowsForOneAndAHalfSeconds() {
        val m = MeterModel()
        m.update(level(-20.0), muted = false, nowMs = 0)
        assertFalse(m.speaking(0))                               // not muted
        m.update(level(-40.0), muted = true, nowMs = 100)
        assertFalse(m.speaking(100))                             // too quiet
        m.update(level(-20.0), muted = true, nowMs = 200)
        assertTrue(m.speaking(200))
        m.update(level(-40.0), muted = true, nowMs = 1000)
        assertTrue(m.speaking(1700))
        assertFalse(m.speaking(1701))
    }

    // ---- dial --------------------------------------------------------------------

    @Test fun dialAngleSweeps270DegreesWithZeroAtTheTop() {
        assertEquals(270f, Dial.angle(0), 0f)
        assertEquals(135f, Dial.angle(-30), 0f)
        assertEquals(405f, Dial.angle(30), 0f)
        assertEquals(297f, Dial.angle(6), 0f)
    }

    @Test fun dialPointMapsToDb() {
        assertEquals(0, Dial.dbAt(0.0, -1.0))     // top
        assertEquals(20, Dial.dbAt(1.0, 0.0))     // right: 360 deg
        assertEquals(-20, Dial.dbAt(-1.0, 0.0))   // left: 180 deg
        val a = Math.toRadians(279.0)
        assertEquals(2, Dial.dbAt(Math.cos(a), Math.sin(a)))
    }

    @Test fun dialClampsTheBottomGapToTheEnds() {
        assertEquals(-30, Dial.dbAt(0.0, 1.0))    // straight down: 90 deg
        assertEquals(-30, Dial.dbAt(-1.0, 1.0))   // 135 deg
        assertEquals(30, Dial.dbAt(1.0, 1.0))     // 45 deg -> 405
        assertEquals(30, Dial.dbAt(0.1, 1.0))     // just right of the bottom
        assertEquals(-30, Dial.dbAt(-0.1, 1.0))   // just left of the bottom
    }

    @Test fun dialValuesClampToTheGainRange() {
        assertEquals(30, Dial.clamp(31))
        assertEquals(-30, Dial.clamp(-99))
        assertEquals(7, Dial.clamp(7))
    }

    @Test fun dialFillRunsFromZeroToTheValue() {
        assertEquals(270f, Dial.fillStart(6), 0f)
        assertEquals(27f, Dial.fillSweep(6), 0f)
        assertEquals(243f, Dial.fillStart(-6), 0f)
        assertEquals(27f, Dial.fillSweep(-6), 0f)
        assertEquals(0f, Dial.fillSweep(0), 0f)
    }

    @Test fun gainFormatting() {
        assertEquals("+6", Dial.format(6))
        assertEquals("−6", Dial.format(-6))
        assertEquals("0", Dial.format(0))
        assertEquals("+6 dB", Dial.valueText(6))
        assertEquals("-6 dB", Dial.valueText(-6))
        assertEquals("0 dB", Dial.valueText(0))
    }

    // ---- effects -----------------------------------------------------------------

    private val tablet = Effects.Availability(ns = true, agc = false, aec = true)

    @Test fun effectStateMapping() {
        val s = MicSettings(ns = true, agc = true, aec = false)
        assertEquals(FxState.ON, FxState.of("ns", s, setOf("ns"), tablet))
        assertEquals(FxState.OFF, FxState.of("aec", s, setOf("aec"), tablet))
        assertEquals(FxState.ANDROID, FxState.of("aec", s, emptySet(), tablet))
        assertEquals(FxState.ANDROID, FxState.of("ns", s, emptySet(), tablet))
        assertEquals(FxState.UNAVAILABLE, FxState.of("agc", s, setOf("agc"), tablet))
        assertEquals(FxState.UNAVAILABLE, FxState.of("agc", s, emptySet(), tablet))
    }

    @Test fun tappingAnEffect() {
        assertEquals("on", FxState.ANDROID.tapValue())
        assertEquals("off", FxState.ON.tapValue())
        assertEquals("on", FxState.OFF.tapValue())
        assertNull(FxState.UNAVAILABLE.tapValue())
    }

    // ---- service status ----------------------------------------------------------

    @Test fun serviceStatusMapsToTheDesignStates() {
        assertEquals(Svc.STREAMING, Svc.of("Transmitiendo a la PC (OPUS/UDP)", running = true))
        assertEquals(Svc.STREAMING, Svc.of("Transmitiendo a la PC", running = true))
        assertEquals(Svc.WAITING, Svc.of("Esperando a la PC (puerto 28200)", running = true))
        assertEquals(Svc.SILENCED, Svc.of("Micrófono silenciado por Android (otra app lo usa o falta permiso)", running = true))
        assertEquals(Svc.OTHER, Svc.of("Error leyendo micrófono (-3)", running = true))
        assertEquals(Svc.STOPPED, Svc.of("Detenido", running = false))
        assertEquals(Svc.STOPPED, Svc.of("Transmitiendo a la PC (OPUS/UDP)", running = false))
    }

    @Test fun transportComesFromTheStreamingStatus() {
        assertEquals("OPUS/UDP", Svc.transport("Transmitiendo a la PC (OPUS/UDP)"))
        assertEquals("PCM/TCP", Svc.transport("Transmitiendo a la PC (PCM/TCP)"))
        assertNull(Svc.transport("Transmitiendo a la PC"))
        assertNull(Svc.transport("Esperando a la PC (puerto 28200)"))
    }

    // ---- changes from the PC -----------------------------------------------------

    @Test fun pcChangesListWhatTheUserSees() {
        val before = UiSnapshot(MicSettings(gainDb = 6), setOf("agc"))
        assertEquals(emptyList<PcChange>(), PcChange.between(before, before, tablet))
        val after = UiSnapshot(MicSettings(gainDb = 9, ns = true, mute = true), setOf("agc", "ns"))
        assertEquals(
            listOf(PcChange.Mute(true), PcChange.Gain(9), PcChange.Effect("ns", true)),
            PcChange.between(before, after, tablet),
        )
        // Explicitly setting an effect to the value it had still moves it off "Según Android".
        val explicitOff = UiSnapshot(MicSettings(gainDb = 6), setOf("agc", "aec"))
        assertEquals(listOf(PcChange.Effect("aec", false)), PcChange.between(before, explicitOff, tablet))
        // Unavailable effects never change on screen.
        val agc = UiSnapshot(MicSettings(gainDb = 6, agc = true), setOf("agc"))
        assertEquals(emptyList<PcChange>(), PcChange.between(before, agc, tablet))
    }
}
