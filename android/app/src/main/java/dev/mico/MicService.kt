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
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Foreground service that listens on [PORT] and streams raw PCM from the microphone
 * to one client. A new client replaces the current one.
 *
 * Accepted peers: loopback (USB via `adb forward`), local network (private ranges)
 * and Tailscale. Network peers must present the pairing token; public IPs are refused.
 *
 * Wire protocol (v1):
 *   client -> "MICO1 <token>\n"  stream request (token optional on loopback)
 *   client -> "MICO1 PAIR\n"     loopback only; server answers "OK <token>\n" and closes
 *   client -> "MICO1 CTRL <token>\n"  control session (token optional on loopback), see
 *                                     [control]; does not replace the streaming client
 *   server -> 12-byte header, then raw little-endian PCM forever:
 *     "MICO" | u8 version | u8 channels | u8 bits | u8 reserved | u32 LE sample rate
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

        @Volatile var status: String = "Detenido"
            private set
        @Volatile var running = false
            private set
        var onStatus: ((String) -> Unit)? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, MicService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, MicService::class.java))
        }
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    private var worker: Thread? = null
    private var streamer: Thread? = null
    private val controlClients = java.util.concurrent.atomic.AtomicInteger()
    private val controlSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    private enum class Hello { STREAM, CONTROL, NONE }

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
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        foreground = false
        closeQuietly(client)
        closeQuietly(server)
        controlSockets.forEach(::closeQuietly) // unblocks idle control sessions
        worker?.interrupt()
        worker = null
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
                setStatus("Esperando a la PC (puerto $PORT)")
                while (running) {
                    val s = try { ss.accept() } catch (e: IOException) { break }
                    when (handshake(s)) {
                        Hello.NONE -> { closeQuietly(s); continue }
                        Hello.CONTROL -> { startControl(s); continue }
                        Hello.STREAM -> {}
                    }
                    // Replace the current client: on a network link a dead peer may
                    // take minutes to surface as a write error.
                    closeQuietly(client)
                    streamer?.join(1000)
                    client = s
                    streamer = Thread({
                        stream(s)
                        closeQuietly(s)
                        if (client === s) {
                            client = null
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

    /**
     * Reads the client hello and decides what the socket is for. Pairing requests are
     * answered here and return [Hello.NONE].
     */
    private fun handshake(s: Socket): Hello {
        val remote = s.inetAddress
        val loopback = remote.isLoopbackAddress && s.localAddress.isLoopbackAddress
        if (!loopback && !Net.isPrivateOrTailscale(remote)) {
            Log.w(TAG, "rejected public peer $remote")
            return Hello.NONE
        }
        val line = try {
            s.soTimeout = 3000
            readLine(s, 128)
        } catch (e: IOException) {
            null
        } ?: return Hello.NONE
        s.soTimeout = 0
        val parts = line.trim().split(" ")
        if (parts.firstOrNull() != "MICO1") return Hello.NONE
        val control = parts.getOrNull(1) == "CTRL"
        val arg = parts.getOrNull(if (control) 2 else 1).orEmpty()
        val token = Token.get(this)
        if (arg == "PAIR") {
            if (loopback) {
                try {
                    s.getOutputStream().apply { write("OK $token\n".toByteArray()); flush() }
                } catch (_: IOException) {}
                Log.i(TAG, "paired over USB")
            }
            return Hello.NONE
        }
        if (!loopback && !Token.matches(token, arg)) {
            Log.w(TAG, "bad token from $remote")
            try {
                s.getOutputStream().apply { write("ERR token\n".toByteArray()); flush() }
            } catch (_: IOException) {}
            return Hello.NONE
        }
        return if (control) Hello.CONTROL else Hello.STREAM
    }

    private fun startControl(s: Socket) {
        if (controlClients.incrementAndGet() > MAX_CONTROL_CLIENTS) {
            controlClients.decrementAndGet()
            try {
                s.getOutputStream().apply { write("ERR busy\n".toByteArray()); flush() }
            } catch (_: IOException) {}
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
        }, "mico-control").start()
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
            fun reply(line: String) { out.write("$line\n".toByteArray()); out.flush() }
            reply(Controls.line())
            while (running) {
                val line = readLine(s, 128) ?: break
                val p = line.trim().split(Regex("\\s+"))
                when {
                    p.size == 1 && p[0] == "GET" -> reply(Controls.line())
                    p.size == 3 && (p[0] == "SET" || p[0] == "STEP") -> try {
                        Controls.command(this, p[0], p[1], p[2])
                        reply(Controls.line())
                    } catch (e: IllegalArgumentException) {
                        reply("ERR ${e.message}")
                    }
                    p.size == 1 && p[0] == "QUIT" -> break
                    else -> reply("ERR comando inválido")
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "control client gone: ${e.message}")
        }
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

    private fun stream(s: Socket) {
        Log.i(TAG, "client ${s.inetAddress}")
        s.tcpNoDelay = true
        s.sendBufferSize = 8192
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelMask, encoding)
        // 10 ms chunks keep latency low; internal buffer gives headroom against hiccups.
        val chunkBytes = SAMPLE_RATE / 100 * CHANNELS * (BITS / 8)
        val rec = try {
            @Suppress("MissingPermission")
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE, channelMask, encoding,
                maxOf(minBuf, chunkBytes * 8),
            )
        } catch (e: Exception) {
            setStatus("No se pudo abrir el micrófono: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            setStatus("Micrófono no disponible (¿permiso?)")
            rec.release()
            return
        }
        val effects = Effects().also { it.attach(rec.audioSessionId, Controls.settings) }
        Controls.effects = effects
        effects.apply(Controls.settings) // a SET may have landed before publishing
        try {
            val out = s.getOutputStream()
            val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .put("MICO".toByteArray(Charsets.US_ASCII))
                .put(1).put(CHANNELS.toByte()).put(BITS.toByte()).put(0)
                .putInt(SAMPLE_RATE)
            out.write(header.array())
            out.flush()

            rec.startRecording()
            setStatus("Transmitiendo a la PC")
            val buf = ByteArray(chunkBytes)
            var silenced = false
            var chunks = 0
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) {
                    setStatus("Error leyendo micrófono ($n)")
                    break
                }
                if (n > 0) {
                    Pcm.scale(buf, n, Controls.settings.factor())
                    out.write(buf, 0, n)
                }
                // Android silently feeds zeros when another app takes the mic or we
                // lost background access; check about once per second.
                if (Build.VERSION.SDK_INT >= 29 && ++chunks % 100 == 0) {
                    val now = rec.activeRecordingConfiguration?.isClientSilenced == true
                    if (now != silenced) {
                        silenced = now
                        setStatus(
                            if (now) "Micrófono silenciado por Android (otra app lo usa o falta permiso)"
                            else "Transmitiendo a la PC"
                        )
                    }
                }
            }
        } catch (e: IOException) {
            Log.i(TAG, "client disconnected: ${e.message}")
        } finally {
            if (Controls.effects === effects) Controls.effects = null
            effects.release()
            try { rec.stop() } catch (_: Exception) {}
            rec.release()
        }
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
