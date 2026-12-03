package dev.mico

import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The RNNoise model ships as a binary asset (assets/rnnoise/little.rnn) instead of the
 * 14.9 MB of C arrays it is generated from, so it can be code-reviewed and loaded at
 * runtime with rnnoise_model_from_buffer. See cpp/rnnoise/README.md for the conversion.
 *
 * Unit tests run with the app module as the working directory, so the asset is a plain
 * file. The size and SHA-256 below are the ones recorded in that README: if the asset is
 * regenerated they must be updated together.
 */
class RnNoiseModelTest {

    private companion object {
        const val HEADER = 64 // sizeof(WeightHead): magic, version, type, size, block size, name[44]
        const val NAME_OFFSET = 20

        /** Bytes of the committed little.rnn (see cpp/rnnoise/README.md). */
        const val MODEL_BYTES = 804864

        /** SHA-256 of the committed little.rnn. */
        const val MODEL_SHA256 = "363d6451f525333d0ba3c704830e63be8c3bd1a688e0b723216e37e0730dc2d9"
    }

    private val asset = File("src/main/assets/${RnNoise.MODEL_ASSET}")

    /** One record of the weights blob, as rnnoise_model_from_buffer parses it. */
    private data class Record(val name: String, val type: Int, val size: Int, val block: Int)

    private fun i32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xff) or
            ((b[at + 1].toInt() and 0xff) shl 8) or
            ((b[at + 2].toInt() and 0xff) shl 16) or
            ((b[at + 3].toInt() and 0xff) shl 24)

    private fun records(bytes: ByteArray): List<Record> {
        val out = mutableListOf<Record>()
        var at = 0
        while (at < bytes.size) {
            assertTrue("record header at byte $at is inside the file", at + HEADER <= bytes.size)
            assertEquals("record at byte $at starts with the model magic", "RNNV", String(bytes, at, 4, Charsets.US_ASCII))
            assertEquals("record at byte $at has the current blob version", 0, i32(bytes, at + 4))
            val type = i32(bytes, at + 8)
            val size = i32(bytes, at + 12)
            val block = i32(bytes, at + 16)
            val nameBytes = (0 until 44).takeWhile { bytes[at + NAME_OFFSET + it] != 0.toByte() }
            assertEquals("record at byte $at has a terminated name", true, nameBytes.size < 44)
            val name = String(bytes, at + NAME_OFFSET, nameBytes.size, Charsets.US_ASCII)
            assertTrue("record at byte $at has a name", name.isNotEmpty())
            assertTrue("$name: size $size fits block $block", size in 1..block)
            assertEquals("$name: the block is padded to 64 bytes", 0, block % HEADER)
            out += Record(name, type, size, block)
            at += HEADER + block
        }
        assertEquals("the last record ends exactly at the end of the file", bytes.size, at)
        return out
    }

    @Test
    fun theAssetShipsAsABinaryModelOfTheDocumentedSizeAndHash() {
        assertTrue("missing asset: run cpp/test/dump_model.sh", asset.isFile)
        val bytes = asset.readBytes()
        assertEquals("little.rnn size (documented in cpp/rnnoise/README.md)", MODEL_BYTES, bytes.size)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("little.rnn SHA-256 (documented in cpp/rnnoise/README.md)", MODEL_SHA256, sha)
    }

    @Test
    fun theAssetWalksAsWeightsRecordsThatEndAtTheLastByte() {
        val found = records(asset.readBytes())
        val names = found.map { it.name }
        assertEquals("every array appears once", names.size, names.toSet().size)
        // The layers rnnoise_data_little.c's init_rnnoise() reads; the int8 ones are the
        // quantized weights and the float ones the debug copies, which the app does not ship.
        val required = listOf(
            "conv1_bias", "conv1_weights_float", "conv2_bias", "conv2_subias", "conv2_weights_int8",
            "conv2_scale", "gru1_input_weights_int8", "gru1_input_weights_idx", "gru1_input_bias",
            "gru1_recurrent_weights_int8", "gru1_recurrent_weights_idx", "gru1_recurrent_weights_diag",
            "gru2_input_weights_int8", "gru2_recurrent_weights_int8", "gru3_input_weights_int8",
            "gru3_recurrent_weights_int8", "gru3_recurrent_scale", "dense_out_weights_float",
            "dense_out_bias", "vad_dense_weights_float", "vad_dense_bias",
        )
        for (name in required) assertTrue("$name is in the model", name in names)
        assertTrue("no debug float copies of the int8 weights", names.none { it.endsWith("_weights_float") && it.startsWith("gru") })
        assertTrue("the model is a few hundred KB, not the 14.9 MB C source", asset.length() < 1_000_000)
    }
}
