package dev.mico

/** Pure parsing of the wire protocol, kept free of sockets so it can be unit-tested. */
object Protocol {
    enum class Hello { STREAM, CONTROL, PAIR, BAD_TOKEN, INVALID }

    /**
     * Classifies a client hello. `MICO1 <token>` streams, `MICO1 CTRL <token>` opens a
     * control session, `MICO1 PAIR` pairs (loopback only). Loopback peers need no token.
     */
    fun hello(line: String, loopback: Boolean, tokenMatches: (String) -> Boolean): Hello {
        val parts = line.trim().split(" ")
        if (parts.firstOrNull() != "MICO1") return Hello.INVALID
        val control = parts.getOrNull(1) == "CTRL"
        val arg = parts.getOrNull(if (control) 2 else 1).orEmpty()
        if (arg == "PAIR") return if (loopback) Hello.PAIR else Hello.INVALID
        if (!loopback && !tokenMatches(arg)) return Hello.BAD_TOKEN
        return if (control) Hello.CONTROL else Hello.STREAM
    }

    /**
     * Answers one control request. [command] runs `SET`/`STEP` and throws
     * IllegalArgumentException on bad input; [state] renders the STATE line.
     * Returns null for `QUIT` (close the session).
     */
    fun control(line: String, command: (String, String, String) -> Unit, state: () -> String): String? {
        val p = line.trim().split(Regex("\\s+"))
        return when {
            p.size == 1 && p[0] == "GET" -> state()
            p.size == 1 && p[0] == "QUIT" -> null
            p.size == 3 && (p[0] == "SET" || p[0] == "STEP") -> try {
                command(p[0], p[1], p[2])
                state()
            } catch (e: IllegalArgumentException) {
                "ERR ${e.message}"
            }
            else -> "ERR comando inválido"
        }
    }
}
