package dev.seeksoul

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.seeksoul.slsk.fake.TestSignals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Makes the FLAC files in core/src/test/resources/flac with Android's libFLAC-based encoder, so the
 * decoder is tested against real encoder output (LPC, stereo decorrelation, Rice partitions).
 * Not part of the normal run; regenerate with:
 *
 *   ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.seeksoul.FlacFixtureGenerator \
 *       -Pandroid.testInstrumentationRunnerArguments.generateFlac=true
 *   adb pull /sdcard/Android/data/dev.seeksoul/files/flac-fixtures/. core/src/test/resources/flac/
 */
@RunWith(AndroidJUnit4::class)
class FlacFixtureGenerator {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun generate() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("generateFlac") == "true")
        val dir = File(context.getExternalFilesDir(null), "flac-fixtures").apply { mkdirs() }
        // Keep the files small: they live in the repository.
        write(dir, "stereo16-level5.flac", TestSignals.music(1.5), level = 5)
        write(dir, "stereo16-level8.flac", TestSignals.music(1.5, seed = 8), level = 8)
        write(dir, "mono16-level0.flac", TestSignals.music(1.5, channels = 1, seed = 9), level = 0)
        write(dir, "stereo16-lowpass16k.flac", TestSignals.music(1.5, lowpassHz = 16_000, seed = 10), level = 5)
        write(dir, "stereo24-level5.flac", TestSignals.music(1.0, bits = 24, seed = 11), level = 5)
    }

    private fun write(dir: File, name: String, pcm: TestSignals.Pcm, level: Int) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_FLAC, pcm.sampleRate, pcm.channels).apply {
            setInteger(MediaFormat.KEY_FLAC_COMPRESSION_LEVEL, level)
            if (pcm.bits == 24) setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
        }
        val codecName = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
        assumeTrue("No FLAC encoder for $name", codecName != null)
        val input = if (pcm.bits == 24) {
            ByteBuffer.allocate(pcm.samples.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
                pcm.samples.forEach { putFloat(it / 8_388_608f) }
            }.array()
        } else {
            ByteBuffer.allocate(pcm.samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                pcm.samples.forEach { putShort(it.toShort()) }
            }.array()
        }

        val codec = MediaCodec.createByCodecName(codecName!!)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val out = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var offset = 0
        var inputDone = false
        while (true) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = codec.getInputBuffer(i)!!
                    val n = minOf(buf.remaining(), input.size - offset)
                    buf.put(input, offset, n)
                    offset += n
                    inputDone = offset >= input.size
                    codec.queueInputBuffer(i, 0, n, 0, if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            if (o >= 0) {
                val buf = codec.getOutputBuffer(o)!!
                val bytes = ByteArray(info.size).also { buf.position(info.offset); buf.get(it) }
                out.write(bytes)
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        }
        codec.stop(); codec.release()

        val flac = out.toByteArray()
        check(String(flac, 0, 4, Charsets.ISO_8859_1) == "fLaC") { "Encoder output doesn't start with fLaC" }
        // STREAMINFO starts at offset 8. The encoder wrote it before it knew the length and the MD5.
        val total = pcm.frames.toLong()
        flac[21] = ((flac[21].toInt() and 0xF0) or ((total ushr 32).toInt() and 0x0F)).toByte()
        for (k in 0 until 4) flac[22 + k] = (total ushr (24 - 8 * k)).toByte()
        TestSignals.flacMd5(pcm).copyInto(flac, 26)
        File(dir, name).writeBytes(flac)
    }
}
