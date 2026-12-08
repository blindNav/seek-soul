package dev.seeksoul.slsk.flac

import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

/** Is the file complete and undamaged? */
sealed interface FlacIntegrity {
    /** Every frame checksum matched, and the audio matches the MD5 signature when the file has one. */
    data class Ok(val md5Verified: Boolean) : FlacIntegrity
    data class Damaged(val reason: String, val atSeconds: Double?) : FlacIntegrity
    data class Truncated(val atSeconds: Double, val totalSeconds: Double?) : FlacIntegrity
    /** All frames look fine, but the decoded audio differs from what the encoder recorded. */
    data object Md5Mismatch : FlacIntegrity
    data class NotFlac(val reason: String) : FlacIntegrity
}

data class FlacReport(
    val info: FlacStreamInfo?,
    val integrity: FlacIntegrity,
    /** Null when the file couldn't be decoded far enough, or spectrum analysis was off. */
    val spectrum: SpectrumVerdict?,
) {
    /** One line for the UI. */
    val summary: String get() = when (val i = integrity) {
        is FlacIntegrity.Ok -> spectrum?.takeIf {
            it.kind == SpectrumVerdict.Kind.LIKELY_LOSSY || it.kind == SpectrumVerdict.Kind.POSSIBLY_LOSSY ||
                it.kind == SpectrumVerdict.Kind.UPSAMPLED
        }?.message ?: if (i.md5Verified) "Verified: audio matches its MD5 signature" else "Verified: all frame checksums match"
        is FlacIntegrity.Damaged -> "Damaged${i.atSeconds?.let { " at ${time(it)}" } ?: ""}: ${i.reason}"
        is FlacIntegrity.Truncated -> "Incomplete: audio ends at ${time(i.atSeconds)}" +
            (i.totalSeconds?.let { " of ${time(it)}" } ?: "")
        FlacIntegrity.Md5Mismatch -> "Damaged: audio doesn't match its MD5 signature"
        is FlacIntegrity.NotFlac -> "Not a real FLAC file: ${i.reason}"
    }

    companion object {
        fun time(seconds: Double): String {
            val s = seconds.toLong()
            return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        }
    }
}

/** Decodes a whole FLAC file once, checking integrity and (optionally) looking for signs of a lossy source. */
object FlacChecker {
    fun check(input: InputStream, analyzeSpectrum: Boolean = true, isCancelled: () -> Boolean = { false }): FlacReport {
        val decoder = try {
            FlacDecoder(input)
        } catch (e: FlacFormatException) {
            return FlacReport(null, FlacIntegrity.NotFlac(e.message ?: "unknown format"), null)
        } catch (_: java.io.EOFException) {
            return FlacReport(null, FlacIntegrity.NotFlac("file is empty or cut off"), null)
        }
        val info = decoder.info
        val rate = info.sampleRate.takeIf { it > 0 } ?: 44_100
        val md5 = MessageDigest.getInstance("MD5")
        val bytesPerSample = (info.bitsPerSample + 7) / 8
        val scale = 1.0 / (1L shl (info.bitsPerSample - 1)) / info.channels
        // Aim for at most ~800 analyzed windows (a few seconds of CPU on a phone).
        val stride = if (info.totalSamples > 0) maxOf(1, (info.totalSamples / SpectrumAnalyzer.FFT_SIZE / 800).toInt()) else 1
        val analyzer = if (analyzeSpectrum) SpectrumAnalyzer(rate, stride) else null
        var pcm = ByteArray(0)
        var decoded = 0L

        fun seconds(sample: Long?) = sample?.let { it.toDouble() / rate }
        fun partialSpectrum() = analyzer?.verdict()?.takeIf { it.kind != SpectrumVerdict.Kind.INCONCLUSIVE }

        while (true) {
            if (isCancelled()) throw java.util.concurrent.CancellationException()
            val frame = try {
                decoder.readFrame() ?: break
            } catch (e: FlacTruncatedException) {
                return FlacReport(info, FlacIntegrity.Truncated(seconds(e.sample)!!, info.durationSeconds.takeIf { it > 0 }), partialSpectrum())
            } catch (e: FlacFormatException) {
                return FlacReport(info, FlacIntegrity.Damaged(e.message ?: "damaged", seconds(e.sample)), partialSpectrum())
            }
            val n = frame.blockSize
            val ch = frame.samples
            val need = n * info.channels * bytesPerSample
            if (pcm.size < need) pcm = ByteArray(need)
            var p = 0
            for (i in 0 until n) {
                var mix = 0L
                for (c in ch.indices) {
                    var v = ch[c][i]
                    mix += v
                    for (b in 0 until bytesPerSample) { pcm[p++] = v.toByte(); v = v shr 8 }
                }
                analyzer?.add(mix * scale)
            }
            md5.update(pcm, 0, need)
            decoded += n
        }

        val integrity = when {
            info.totalSamples > 0 && decoded < info.totalSamples ->
                FlacIntegrity.Truncated(seconds(decoded)!!, info.durationSeconds)
            info.totalSamples > 0 && decoded > info.totalSamples ->
                FlacIntegrity.Damaged("more audio than the header says", seconds(info.totalSamples))
            info.hasMd5 && !md5.digest().contentEquals(info.md5) -> FlacIntegrity.Md5Mismatch
            else -> FlacIntegrity.Ok(md5Verified = info.hasMd5)
        }
        return FlacReport(info, integrity, analyzer?.verdict())
    }
}
