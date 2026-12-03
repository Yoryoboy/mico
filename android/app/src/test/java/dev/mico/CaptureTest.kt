package dev.mico

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureTest {
    private val tablet = Effects.Availability(ns = true, agc = false, aec = true)
    private val all = Effects.Availability(ns = true, agc = true, aec = true)

    @Test fun micUntilEchoCancellationIsExplicitlyOn() {
        assertEquals(Capture.MIC, Capture.of(MicSettings(), emptySet(), tablet))
        // Values the user never set follow Android: no switch.
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = true, aec = true), emptySet(), tablet))
        assertEquals(Capture.VOICE, Capture.of(MicSettings(aec = true), setOf("aec"), tablet))
        assertEquals(Capture.VOICE, Capture.of(MicSettings(ns = false, aec = true), setOf("ns", "aec"), tablet))
        assertEquals(Capture.VOICE, Capture.of(MicSettings(ns = true, aec = true), setOf("ns", "aec"), tablet))
    }

    @Test fun noiseSuppressionAloneKeepsMic() {
        // RNNoise runs in the app on any capture path: it no longer needs the voice-call path.
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = true), setOf("ns"), tablet))
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = true, aec = false), setOf("ns", "aec"), all))
    }

    @Test fun explicitlyOffStaysOnMic() {
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = false, aec = false), setOf("ns", "aec"), tablet))
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = false, aec = true), setOf("ns"), tablet))
    }

    @Test fun automaticGainControlAloneKeepsMic() {
        assertEquals(Capture.MIC, Capture.of(MicSettings(agc = true), setOf("agc"), all))
    }

    @Test fun unavailableEffectsDoNotSwitch() {
        val none = Effects.Availability(ns = false, agc = false, aec = false)
        assertEquals(Capture.MIC, Capture.of(MicSettings(ns = true, aec = true), setOf("ns", "aec"), none))
        val nsOnly = Effects.Availability(ns = true, agc = false, aec = false)
        assertEquals(Capture.MIC, Capture.of(MicSettings(aec = true), setOf("aec"), nsOnly))
    }
}
