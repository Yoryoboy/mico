package dev.mico

import dev.mico.Protocol.Hello
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    private val good: (String) -> Boolean = { it == "tok" }

    @Test fun streamHelloKeepsItsPreviousBehavior() {
        assertEquals(Hello.STREAM, Protocol.hello("MICO1 tok", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO1 nope", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO1", loopback = false, good))
        assertEquals(Hello.STREAM, Protocol.hello("MICO1 -", loopback = true, good))
        assertEquals(Hello.STREAM, Protocol.hello("MICO1 tok\r", loopback = false, good))
    }

    @Test fun pairOnlyOverLoopback() {
        assertEquals(Hello.PAIR, Protocol.hello("MICO1 PAIR", loopback = true, good))
        assertEquals(Hello.INVALID, Protocol.hello("MICO1 PAIR", loopback = false, good))
    }

    @Test fun controlHelloUsesTheSameTokenRule() {
        assertEquals(Hello.CONTROL, Protocol.hello("MICO1 CTRL tok", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO1 CTRL nope", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO1 CTRL", loopback = false, good))
        assertEquals(Hello.CONTROL, Protocol.hello("MICO1 CTRL -", loopback = true, good))
    }

    @Test fun networkNeverAcceptedWithoutToken() {
        for (line in listOf("MICO1 PAIR", "MICO1 CTRL PAIR", "MICO1 -", "MICO1", "MICO1 CTRL",
                            "MICO1 CTRL -", "MICO1  tok", "MICO1 tok\u0000",
                            "MICO2 PAIR", "MICO2 - opus udp 32", "MICO2 -", "MICO2")) {
            val r = Protocol.hello(line, loopback = false, good)
            assertTrue(line, r == Hello.INVALID || r == Hello.BAD_TOKEN)
        }
        assertEquals(Hello.PAIR, Protocol.hello("MICO1 CTRL PAIR", loopback = true, good))
    }

    @Test fun v2StreamHello() {
        assertEquals(Hello.STREAM_V2, Protocol.hello("MICO2 tok opus udp 32", loopback = false, good))
        assertEquals(Hello.STREAM_V2, Protocol.hello("MICO2 - pcm tcp 0", loopback = true, good))
        assertEquals(Hello.STREAM_V2, Protocol.hello("MICO2 tok pcm tcp", loopback = false, good))
        assertEquals(Hello.STREAM_V2, Protocol.hello("MICO2 tok opus tcp 32\r", loopback = false, good))
    }

    @Test fun v2NetworkNeedsTheTokenBeforeAnythingElse() {
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO2 nope opus udp 32", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO2 - opus udp 32", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO2", loopback = false, good))
        // A bad token wins over bad parameters: no protocol hints for unauthenticated peers.
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO2 nope flac udp 32", loopback = false, good))
        assertEquals(Hello.BAD_TOKEN, Protocol.hello("MICO2 CTRL tok", loopback = false, good))
    }

    @Test fun v2MalformedParametersAreErrProto() {
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 tok flac udp 32", loopback = false, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 tok opus quic 32", loopback = false, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 tok opus", loopback = false, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 -", loopback = true, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2", loopback = true, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 CTRL tok", loopback = true, good))
    }

    @Test fun v2PairOnlyOverLoopbackAndControlIsV1Only() {
        assertEquals(Hello.PAIR, Protocol.hello("MICO2 PAIR", loopback = true, good))
        assertEquals(Hello.INVALID, Protocol.hello("MICO2 PAIR", loopback = false, good))
        assertEquals(Hello.BAD_PROTO, Protocol.hello("MICO2 CTRL -", loopback = true, good))
    }

    @Test fun v2StreamSpec() {
        assertEquals(Protocol.StreamSpec("opus", true, 32), Protocol.streamSpec("MICO2 tok opus udp 32"))
        assertEquals(Protocol.StreamSpec("pcm", false, 32), Protocol.streamSpec("MICO2 - pcm tcp"))
        assertEquals(Protocol.StreamSpec("opus", true, 32), Protocol.streamSpec("MICO2 - opus udp abc"))
        assertEquals(Protocol.StreamSpec("opus", false, 6), Protocol.streamSpec("MICO2 - opus tcp 1"))
        assertEquals(Protocol.StreamSpec("opus", false, 256), Protocol.streamSpec("MICO2 - opus tcp 9999"))
        assertEquals(Protocol.StreamSpec("opus", false, 6), Protocol.streamSpec("MICO2 - opus tcp -5"))
        assertNull(Protocol.streamSpec("MICO2 - mp3 tcp 32"))
        assertNull(Protocol.streamSpec("MICO1 - opus tcp 32"))
    }

    @Test fun unknownHellosAreInvalid() {
        assertEquals(Hello.INVALID, Protocol.hello("HELLO tok", loopback = true, good))
        assertEquals(Hello.INVALID, Protocol.hello("", loopback = true, good))
    }

    private val calls = mutableListOf<String>()
    private fun reply(line: String) = Protocol.control(line, { v, k, x ->
        if (x == "bad") throw IllegalArgumentException("valor inválido: $x")
        calls += "$v $k $x"
    }, { "STATE n=${calls.size}" })

    @Test fun controlDispatch() {
        assertEquals("STATE n=0", reply("GET"))
        assertEquals("STATE n=1", reply("SET mute 1"))
        assertEquals("STATE n=2", reply("  STEP   gain  -3 "))
        assertEquals(listOf("SET mute 1", "STEP gain -3"), calls)
        assertNull(reply("QUIT"))
    }

    @Test fun controlErrorsRunNothing() {
        assertEquals("ERR valor inválido: bad", reply("SET mute bad"))
        assertEquals("ERR comando inválido", reply("SET mute"))
        assertEquals("ERR comando inválido", reply("DROP mute 1"))
        assertEquals("ERR comando inválido", reply("GET extra"))
        assertEquals("ERR comando inválido", reply(""))
        assertEquals(emptyList<String>(), calls)
    }
}
