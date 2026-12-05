package dev.mico

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Foreground service that listens on [PORT] (TCP control + UDP audio) and streams the
 * microphone to one client. A new client replaces the current one.
 *
 * Accepted peers: loopback (USB via `adb forward`), local network (private ranges)
 * and Tailscale. Network peers must present the pairing token; public IPs are refused.
 *
 * Wire protocol v2 (see README):
 *   client -> "MICO2 <token|-> <opus|pcm> <udp|tcp> <kbps>\n"
 *   server -> "OK <codec> <transport> <rate> <channels> <session hex16>\n"
 *   tcp: frames "u16 LE length | u32 LE seq | payload" on the same socket.
 *   udp: client sends "MICOU" + 8-byte session to UDP [PORT] about once per second;
 *        server sends datagrams "session[0..4] | u32 LE seq | payload" to that address.
 *   The stream ends when the TCP socket closes or UDP keepalives stop for 5 s.
 * Protocol v1 (raw PCM after a 12-byte header) is still served for old bridges:
 *   client -> "MICO1 <token>\n"; "MICO1 PAIR\n" (loopback only) -> "OK <token>\n".
 * Control session, same port and same peer/token rules (see [control]):
 *   client -> "MICO1 CTRL <token>\n" (token optional on loopback); it does not
 *   replace the streaming client.
 *
 * The microphone is only opened while a client is streaming.
 */
class MicService : Service() {

    companion object {
        const val PORT = 28200
        const val SAMPLE_RATE = 48000
        const val CHANNELS = 1
        const val BITS = 16
        private const val TAG = "Mico"
        private const val CHANNEL_ID = "mico"
        private const val NOTIF_ID = 1
        private const val ALERT_CHANNEL_ID = "mico_alert"
        private const val ALERT_ID = 2
        private const val MAX_CONTROL_CLIENTS = 4
        private const val CONTROL_IDLE_MS = 10 * 60 * 1000
        private const val UDP_HELLO = "MICOU"
        private const val UDP_TIMEOUT_MS = 5000L

        @Volatile var status: String = "Detenido"
            private set
        @Volatile var running = false
            private set
        var onStatus: ((String) -> Unit)? = null
        /**
         * Level of each captured chunk for the tablet's meter: what is sent (after gain),
         * or the mic input while muted. The UI takes it only while visible.
         */
        val level = LevelTap()

        fun start(ctx: Context) {
            val i = Intent(ctx, MicService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MicService::class.java))
        }
    }

    /** One accepted client. v1 clients get raw PCM over TCP. */
    private class Session(
        val socket: Socket,
        val v2: Boolean,
        var codec: String,
        val udp: Boolean,
        val kbps: Int,
    ) {
        val id = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val loopback = socket.inetAddress.isLoopbackAddress
        @Volatile var closed = false
        @Volatile var peer: InetSocketAddress? = null
        @Volatile var lastHello = 0L

        fun close() {
            closed = true
            try { socket.close() } catch (_: Exception) {}
        }
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null
    @Volatile private var session: Session? = null
    private var worker: Thread? = null
    private var udpWorker: Thread? = null
    private var streamer: Thread? = null
    private val controlClients = java.util.concurrent.atomic.AtomicInteger()
    private val controlSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    /** What a freshly accepted socket turned out to be. */
    private sealed class Accepted {
        object None : Accepted()
        object Control : Accepted()
        class Stream(val session: Session) : Accepted()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startInForeground()) {
            // Android 14+ refuses a microphone service started from the background
            // (e.g. the system restarting us after a kill). Ask the user to reopen.
            setStatus("Sin acceso al micrófono: abrí Mico para reactivarlo")
            showAlert()
            stopSelf()
            return START_NOT_STICKY
        }
        getSystemService(NotificationManager::class.java).cancel(ALERT_ID)
        Controls.load(this)
        if (worker == null) {
            running = true
            worker = Thread(::serveLoop, "mico-server").also { it.start() }
            udpWorker = Thread(::udpLoop, "mico-udp").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        foreground = false
        unannounce()
        session?.close()
        closeQuietly(server)
        controlSockets.forEach(::closeQuietly) // unblocks idle control sessions
        closeQuietly(udp)
        worker?.interrupt()
        worker = null
        udpWorker = null
        streamer = null
        setStatus("Detenido")
        super.onDestroy()
    }

    private fun serveLoop() {
        try {
            ServerSocket().use { ss ->
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(PORT), 4)
                server = ss
                announce()
                setStatus("Esperando a la PC (puerto $PORT)")
                while (running) {
                    val s = try { ss.accept() } catch (e: IOException) { break }
                    val sess = when (val a = handshake(s)) {
                        Accepted.None -> { closeQuietly(s); continue }
                        Accepted.Control -> { startControl(s); continue }
                        is Accepted.Stream -> a.session
                    }
                    // Replace the current client: on a network link a dead peer may
                    // take minutes to surface as a write error.
                    session?.close()
                    streamer?.join(1000)
                    session = sess
                    streamer = Thread({
                        stream(sess)
                        sess.close()
                        if (session === sess) {
                            session = null
                            if (running) setStatus("Esperando a la PC (puerto $PORT)")
                        }
                    }, "mico-stream").also { it.start() }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "server error", e)
            setStatus("Error: ${e.message}")
        }
    }

    @Volatile private var nsdListener: NsdManager.RegistrationListener? = null

    /**
     * Announces the server on the local network as `_mico._tcp` (mDNS), so the PC finds
     * the tablet with `mico-bridge --host lan` even when its DHCP address changes.
     * Only presence and port are published; the pairing token still guards access.
     */
    @Synchronized
    private fun announce() {
        if (!running || nsdListener != null) return // stopped meanwhile, or already announced
        val info = NsdServiceInfo().apply {
            serviceName = "Mico ${Build.MODEL}"
            serviceType = "_mico._tcp"
            port = PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) { Log.i(TAG, "mDNS: ${i.serviceName}") }
            override fun onRegistrationFailed(i: NsdServiceInfo, code: Int) { Log.w(TAG, "mDNS failed: $code") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, code: Int) {}
        }
        try {
            getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdListener = listener
        } catch (e: RuntimeException) {
            Log.w(TAG, "mDNS unavailable", e)
        }
    }

    @Synchronized
    private fun unannounce() {
        val l = nsdListener ?: return
        nsdListener = null
        try { getSystemService(NsdManager::class.java).unregisterService(l) } catch (_: RuntimeException) {}
    }

    /** Receives UDP keepalives and learns where to send the current session's audio. */
    private fun udpLoop() {
        try {
            DatagramSocket(null).use { ds ->
                ds.reuseAddress = true
                ds.bind(InetSocketAddress(PORT))
                udp = ds
                val buf = ByteArray(64)
                val p = DatagramPacket(buf, buf.size)
                val magic = UDP_HELLO.toByteArray(Charsets.US_ASCII)
                while (running) {
                    p.length = buf.size
                    try { ds.receive(p) } catch (e: IOException) { break }
                    val sess = session ?: continue
                    if (!sess.udp || p.length != magic.size + 8) continue
                    if (!buf.copyOfRange(0, magic.size).contentEquals(magic)) continue
                    // Only the TCP client that owns the session may redirect its audio.
                    if (p.address != sess.socket.inetAddress) continue
                    if (!MessageDigest.isEqual(sess.id, buf.copyOfRange(magic.size, magic.size + 8))) continue
                    sess.peer = InetSocketAddress(p.address, p.port)
                    sess.lastHello = SystemClock.elapsedRealtime()
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "udp error", e)
        }
    }

    /**
     * Reads the client hello and decides what the socket is for. Pairing requests are
     * answered here and return [Accepted.None].
     */
    private fun handshake(s: Socket): Accepted {
        val remote = s.inetAddress
        val loopback = remote.isLoopbackAddress && s.localAddress.isLoopbackAddress
        if (!loopback && !Net.isPrivateOrTailscale(remote)) {
            Log.w(TAG, "rejected public peer $remote")
            return Accepted.None
        }
        val line = try {
            s.soTimeout = 3000
            readLine(s, 128)
        } catch (e: IOException) {
            null
        } ?: return Accepted.None
        s.soTimeout = 0
        val token = Token.get(this)
        return when (Protocol.hello(line, loopback) { Token.matches(token, it) }) {
            Protocol.Hello.STREAM -> Accepted.Stream(Session(s, v2 = false, codec = "pcm", udp = false, kbps = 0))
            Protocol.Hello.STREAM_V2 -> {
                val spec = Protocol.streamSpec(line)!!
                Accepted.Stream(Session(s, v2 = true, codec = spec.codec, udp = spec.udp, kbps = spec.kbps))
            }
            Protocol.Hello.CONTROL -> Accepted.Control
            Protocol.Hello.INVALID -> Accepted.None
            Protocol.Hello.PAIR -> {
                reply(s, "OK $token\n")
                Log.i(TAG, "paired over USB")
                Accepted.None
            }
            Protocol.Hello.BAD_TOKEN -> {
                Log.w(TAG, "bad token from $remote")
                reply(s, "ERR token\n")
                Accepted.None
            }
            Protocol.Hello.BAD_PROTO -> {
                reply(s, "ERR proto\n")
                Accepted.None
            }
        }
    }

    private fun startControl(s: Socket) {
        if (controlClients.incrementAndGet() > MAX_CONTROL_CLIENTS) {
            controlClients.decrementAndGet()
            reply(s, "ERR busy\n")
            closeQuietly(s)
            return
        }
        controlSockets += s
        Thread({
            try {
                control(s)
            } finally {
                controlSockets -= s
                closeQuietly(s)
                controlClients.decrementAndGet()
            }
        }, "mico-control-session").start()
    }

    /**
     * Control session: line-based, one reply line per request.
     *   server -> "STATE mute=0 gain=0 ns=0 agc=0 aec=0 has_ns=1 has_agc=1 has_aec=1" on connect
     *   client -> "GET"                 -> STATE line
     *   client -> "SET <key> <value>"   mute|ns|agc|aec 1/0/on/off/toggle, gain -30..30 (dB)
     *   client -> "STEP gain <delta>"   relative gain in dB, clamped
     *   server -> STATE line on success, "ERR <reason>" otherwise
     */
    private fun control(s: Socket) {
        Log.i(TAG, "control client ${s.inetAddress}")
        try {
            s.soTimeout = CONTROL_IDLE_MS
            val out = s.getOutputStream()
            fun send(line: String) { out.write("$line\n".toByteArray()); out.flush() }
            send(Controls.line())
            while (running) {
                val line = readLine(s, 128) ?: break
                val answer = Protocol.control(
                    line,
                    { verb, key, value -> Controls.command(this, verb, key, value) },
                    Controls::line,
                ) ?: break
                send(answer)
            }
        } catch (e: IOException) {
            Log.i(TAG, "control client gone: ${e.message}")
        }
    }

    private fun reply(s: Socket, text: String) {
        try {
            s.getOutputStream().apply { write(text.toByteArray()); flush() }
        } catch (_: IOException) {}
    }

    private fun readLine(s: Socket, max: Int): String? {
        val input = s.getInputStream()
        val sb = StringBuilder()
        while (sb.length < max) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString()
            sb.append(c.toChar())
        }
        return null
    }

    private fun stream(sess: Session) {
        val s = sess.socket
        Log.i(TAG, "client ${s.inetAddress} codec=${sess.codec} udp=${sess.udp}")
        s.tcpNoDelay = true
        s.sendBufferSize = 8192

        var encoder: OpusEncoder? = null
        if (sess.codec == "opus") {
            encoder = try {
                if (OpusEncoder.available(SAMPLE_RATE, CHANNELS)) {
                    OpusEncoder(SAMPLE_RATE, CHANNELS, sess.kbps * 1000)
                } else null
            } catch (e: Exception) {
                Log.w(TAG, "opus encoder unavailable", e)
                null
            }
            if (encoder == null) sess.codec = "pcm" // the client decodes whatever we announce
        }

        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, encoding)
        // Small chunks keep latency low: 10 ms PCM, 20 ms per Opus packet (its default
        // frame). The internal buffer gives headroom against hiccups.
        val frameMs = if (encoder != null) 20 else 10
        val chunkBytes = SAMPLE_RATE * frameMs / 1000 * CHANNELS * (BITS / 8)
        val recBytes = maxOf(minBuf, chunkBytes * 8)
        var openError: Exception? = null
        /** An initialized recorder on [source], or null (logged) when Android refuses it. */
        fun open(source: Capture): AudioRecord? {
            val r = try {
                @Suppress("MissingPermission")
                AudioRecord(
                    if (source == Capture.VOICE) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    else MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE, channelMask, encoding, recBytes,
                )
            } catch (e: Exception) {
                Log.w(TAG, "recorder $source refused", e)
                openError = e
                return null
            }
            if (r.state == AudioRecord.STATE_INITIALIZED) return r
            Log.w(TAG, "recorder $source not initialized")
            r.release()
            return null
        }
        /** [want], or MIC when the voice-call path fails at 48 kHz. */
        fun openOrMic(want: Capture): Pair<AudioRecord, Capture>? {
            open(want)?.let { return it to want }
            if (want == Capture.MIC) return null
            Log.w(TAG, "VOICE_COMMUNICATION capture unavailable at $SAMPLE_RATE Hz: using MIC")
            return open(Capture.MIC)?.let { it to Capture.MIC }
        }
        fun attachEffects(r: AudioRecord): Effects {
            val fx = Effects().also { it.attach(r.audioSessionId, Controls.settings, Controls.explicitEffects) }
            Controls.effects = fx
            fx.apply(Controls.settings, Controls.explicitEffects) // a SET may have landed before publishing
            return fx
        }

        // AEC only works on the voice-call path on Qualcomm HALs (see [Capture]).
        var seenSettings = Controls.settings
        var seenExplicit = Controls.explicitEffects
        var wanted = Capture.of(seenSettings, seenExplicit, Effects.available)
        val first = openOrMic(wanted)
        if (first == null) {
            encoder?.close()
            setStatus(openError?.let { "No se pudo abrir el micrófono: ${it.message}" } ?: "Micrófono no disponible (¿permiso?)")
            return
        }
        var rec = first.first
        var source = first.second
        var effects = attachEffects(rec)
        // RNNoise state exists only while ns is on; freed when it turns off or the stream ends.
        val noise = NoiseSuppression(RnNoise::create)
        noise.update(NoiseSuppression.wanted(seenSettings, seenExplicit, Effects.available))
        // Wi-Fi power saving batches packets (tens to hundreds of ms); keep the radio awake.
        val wifiLock = if (sess.loopback) null else wifiLock()
        val streaming = "Transmitiendo a la PC" +
            if (sess.v2) " (${sess.codec.uppercase()}/${if (sess.udp) "UDP" else "TCP"})" else ""
        try {
            val out = s.getOutputStream()
            if (sess.v2) {
                val hex = sess.id.joinToString("") { "%02x".format(it) }
                val transport = if (sess.udp) "udp" else "tcp"
                out.write("OK ${sess.codec} $transport $SAMPLE_RATE $CHANNELS $hex\n".toByteArray())
            } else {
                val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .put("MICO".toByteArray(Charsets.US_ASCII))
                    .put(1).put(CHANNELS.toByte()).put(BITS.toByte()).put(0)
                    .putInt(SAMPLE_RATE)
                out.write(header.array())
            }
            out.flush()
            if (sess.udp) {
                // The control socket carries nothing more; EOF means the PC left.
                Thread({
                    try { while (s.getInputStream().read() >= 0) {} } catch (_: IOException) {}
                    sess.closed = true
                }, "mico-control").start()
            }

            val packet = ByteArray(8 + 4000)
            val pb = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            var seq = 0
            val emit: (ByteArray, Int) -> Unit = { data, n ->
                when {
                    !sess.v2 -> out.write(data, 0, n)
                    sess.udp -> {
                        val peer = sess.peer
                        if (peer != null) {
                            pb.clear()
                            pb.put(sess.id, 0, 4).putInt(seq).put(data, 0, n)
                            // A lost or unreachable network must not stop or delay capture.
                            try { udp?.send(DatagramPacket(packet, 8 + n, peer)) } catch (_: IOException) {}
                        }
                    }
                    else -> {
                        pb.clear()
                        pb.putShort((4 + n).toShort()).putInt(seq).put(data, 0, n)
                        out.write(packet, 0, 6 + n)
                    }
                }
                seq++
            }

            rec.startRecording()
            setStatus(streaming)
            val started = SystemClock.elapsedRealtime()
            val buf = ByteArray(chunkBytes)
            var silenced = false
            var chunks = 0
            while (running && !sess.closed) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) {
                    setStatus("Error leyendo micrófono ($n)")
                    break
                }
                if (n > 0) {
                    val settings = Controls.settings
                    val explicit = Controls.explicitEffects
                    // Reference checks only: settings objects change only on a command.
                    if (settings !== seenSettings || explicit !== seenExplicit) {
                        seenSettings = settings
                        seenExplicit = explicit
                        noise.update(NoiseSuppression.wanted(settings, explicit, Effects.available))
                        val want = Capture.of(settings, explicit, Effects.available)
                        if (want != wanted) {
                            wanted = want
                            if (want != source) {
                                // The source of a live AudioRecord is fixed: swap the recorder,
                                // keeping the client, the session, the encoder and the buffer.
                                Log.i(TAG, "capture source $source -> $want")
                                if (Controls.effects === effects) Controls.effects = null
                                effects.release()
                                try { rec.stop() } catch (_: Exception) {}
                                rec.release()
                                val next = openOrMic(want)
                                if (next == null) {
                                    setStatus("Micrófono no disponible (¿permiso?)")
                                    break
                                }
                                rec = next.first
                                source = next.second
                                effects = attachEffects(rec)
                                rec.startRecording()
                                // buf still holds the old recorder's last chunk: send it below.
                            }
                        }
                    }
                    // Denoise first (int16 domain, before the gain); a chunk that is not
                    // whole 10 ms frames goes out as captured.
                    noise.process(buf, n)
                    if (settings.mute) {
                        // The meter shows the input in grey while muted; never a clip.
                        level.publish(Pcm.peak(Pcm.level(buf, n)))
                        Pcm.scale(buf, n, 0f)
                    } else {
                        level.publish(Pcm.scale(buf, n, settings.factor()))
                    }
                    if (encoder != null) encoder.encode(buf, n, emit) else emit(buf, n)
                }
                if (sess.udp) {
                    val last = maxOf(sess.lastHello, started)
                    if (SystemClock.elapsedRealtime() - last > UDP_TIMEOUT_MS) {
                        Log.i(TAG, "udp keepalives stopped")
                        break
                    }
                }
                // Android silently feeds zeros when another app takes the mic or we
                // lost background access; check about once per second.
                if (Build.VERSION.SDK_INT >= 29 && ++chunks % (1000 / frameMs) == 0) {
                    val now = rec.activeRecordingConfiguration?.isClientSilenced == true
                    if (now != silenced) {
                        silenced = now
                        setStatus(
                            if (now) "Micrófono silenciado por Android (otra app lo usa o falta permiso)"
                            else streaming
                        )
                    }
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "client disconnected: ${e.message}")
        } catch (e: RuntimeException) {
            // MediaCodec throws IllegalStateException/CodecException (e.g. the system
            // reclaimed the codec); end this session instead of crashing the app.
            Log.w(TAG, "stream failed", e)
        } finally {
            noise.close()
            if (Controls.effects === effects) Controls.effects = null
            effects.release()
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
            encoder?.close()
            try { wifiLock?.release() } catch (_: Exception) {}
        }
    }

    private fun wifiLock(): WifiManager.WifiLock? = try {
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
        applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(mode, "mico:stream")
            .apply { setReferenceCounted(false); acquire() }
    } catch (e: Exception) {
        Log.w(TAG, "wifi lock unavailable", e)
        null
    }

    private fun ongoing(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mico)
            .setContentTitle("Mico")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    /** Returns false when Android refuses the microphone foreground service. */
    private fun startInForeground(): Boolean {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Mico", NotificationManager.IMPORTANCE_LOW)
        )
        return try {
            val n = ongoing("Esperando a la PC")
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, n)
            }
            foreground = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "foreground start refused", e)
            false
        }
    }

    private fun showAlert() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "Avisos de Mico", NotificationManager.IMPORTANCE_HIGH)
        )
        val pi = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).putExtra("autostart", true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            ALERT_ID,
            Notification.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_mico)
                .setContentTitle("Mico se detuvo")
                .setContentText("Tocá para reactivar el micrófono")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }

    @Volatile private var foreground = false

    private fun setStatus(s: String) {
        status = s
        Log.i(TAG, s)
        onStatus?.invoke(s)
        if (foreground && running) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, ongoing(s))
        }
    }

    private fun closeQuietly(c: AutoCloseable?) {
        try { c?.close() } catch (_: Exception) {}
    }
}
