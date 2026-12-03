package dev.mico

/** Pure parsing of the wire protocol, kept free of sockets so it can be unit-tested. */
object Protocol {
    enum class Hello { STREAM, STREAM_V2, CONTROL, PAIR, BAD_TOKEN, BAD_PROTO, INVALID }

    /** Parameters of a v2 stream request. */
    data class StreamSpec(val codec: String, val udp: Boolean, val kbps: Int)

    /**
     * Parses `MICO2 <token|-> <opus|pcm> <udp|tcp> [kbps]`; null when the codec or
     * transport is unknown. A missing or non-numeric bitrate is 32; it is clamped to 6..256.
     */
    fun streamSpec(line: String): StreamSpec? {
        val parts = line.trim().split(" ")
        if (parts.firstOrNull() != "MICO2") return null
        val codec = parts.getOrNull(2)
        val transport = parts.getOrNull(3)
        if (codec != "opus" && codec != "pcm") return null
        if (transport != "udp" && transport != "tcp") return null
        val kbps = parts.getOrNull(4)?.toIntOrNull() ?: 32
        return StreamSpec(codec, transport == "udp", kbps.coerceIn(6, 256))
    }

    /**
     * Classifies a client hello. `MICO1 <token>` streams (v1 PCM), `MICO2 <token> ...`
     * streams (v2), `MICO1 CTRL <token>` opens a control session, `MICO1|MICO2 PAIR`
     * pairs (loopback only). Loopback peers need no token; the token rule is checked
     * before the v2 parameters, so a network peer without it never learns more than
     * [Hello.BAD_TOKEN].
     */
    fun hello(line: String, loopback: Boolean, tokenMatches: (String) -> Boolean): Hello {
        val parts = line.trim().split(" ")
        val version = parts.firstOrNull()
        if (version != "MICO1" && version != "MICO2") return Hello.INVALID
        val control = version == "MICO1" && parts.getOrNull(1) == "CTRL"
        val arg = parts.getOrNull(if (control) 2 else 1).orEmpty()
        if (arg == "PAIR") return if (loopback) Hello.PAIR else Hello.INVALID
        if (!loopback && !tokenMatches(arg)) return Hello.BAD_TOKEN
        if (version == "MICO2") return if (streamSpec(line) != null) Hello.STREAM_V2 else Hello.BAD_PROTO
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
