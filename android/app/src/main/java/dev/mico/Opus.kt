package dev.mico

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/**
 * Opus encoder on top of the platform MediaCodec (`c2.android.opus.encoder`, Android 10+).
 *
 * Feed 20 ms PCM chunks to [encode]; every encoded packet is handed to `emit`
 * (codec-config buffers such as OpusHead are skipped: the PC decoder does not need them).
 * The emitted array is reused between calls.
 */
class OpusEncoder(rate: Int, channels: Int, bitrate: Int) : AutoCloseable {

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_OPUS

        private fun format(rate: Int, channels: Int) =
            MediaFormat.createAudioFormat(MIME, rate, channels)

        fun available(rate: Int, channels: Int): Boolean = Build.VERSION.SDK_INT >= 29 && try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findEncoderForFormat(format(rate, channels)) != null
        } catch (e: Exception) {
            false
        }
    }

    private val codec = MediaCodec.createEncoderByType(MIME)
    private val info = MediaCodec.BufferInfo()
    private val bytesPerSecond = rate * channels * 2
    private val packet = ByteArray(4000)
    private var ptsUs = 0L

    init {
        val fmt = format(rate, channels).apply { setInteger(MediaFormat.KEY_BIT_RATE, bitrate) }
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    fun encode(pcm: ByteArray, len: Int, emit: (ByteArray, Int) -> Unit) {
        var off = 0
        // Input buffers may be smaller than the chunk: queue it in pieces.
        while (off < len) {
            val idx = codec.dequeueInputBuffer(20_000)
            if (idx < 0) break // encoder is behind: drop the rest rather than add latency
            val buf = codec.getInputBuffer(idx)
            if (buf == null) {
                codec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                break
            }
            buf.clear()
            val n = minOf(len - off, buf.remaining())
            if (n == 0) { // zero-capacity buffer: give it back and drop the rest
                codec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                break
            }
            buf.put(pcm, off, n)
            codec.queueInputBuffer(idx, 0, n, ptsUs, 0)
            ptsUs += n * 1_000_000L / bytesPerSecond
            off += n
        }
        drain(emit)
    }

    private fun drain(emit: (ByteArray, Int) -> Unit) {
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 0)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (idx < 0) continue // output format changed
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                val buf = codec.getOutputBuffer(idx)
                if (buf != null) {
                    buf.position(info.offset)
                    val n = minOf(info.size, packet.size)
                    buf.get(packet, 0, n)
                    emit(packet, n)
                }
            }
            codec.releaseOutputBuffer(idx, false)
        }
    }

    override fun close() {
        try { codec.stop() } catch (_: Exception) {}
        codec.release()
    }
}
