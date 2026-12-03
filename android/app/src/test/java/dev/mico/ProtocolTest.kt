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
                            "MICO1 CTRL -", "MICO1  tok", "MICO1 tok\u0000")) {
            val r = Protocol.hello(line, loopback = false, good)
            assertTrue(line, r == Hello.INVALID || r == Hello.BAD_TOKEN)
        }
        assertEquals(Hello.PAIR, Protocol.hello("MICO1 CTRL PAIR", loopback = true, good))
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
