package dev.seeksoul.slsk.fake

import kotlin.random.Random

/**
 * Deterministic "music-like" test audio: a few tones plus full-band noise, optionally low-pass
 * filtered the way a lossy encoder would. Uses StrictMath so the JVM and Android produce
 * bit-identical samples (the FLAC fixtures are encoded on Android and checked on the JVM).
 */
object TestSignals {
    /** Interleaved integer PCM. */
    class Pcm(val sampleRate: Int, val channels: Int, val bits: Int, val samples: IntArray) {
        val frames: Int get() = samples.size / channels
    }

    fun music(
        seconds: Double,
        sampleRate: Int = 44_100,
        channels: Int = 2,
        bits: Int = 16,
        lowpassHz: Int? = null,
        seed: Int = 7,
    ): Pcm {
        val frames = (seconds * sampleRate).toInt()
        val rnd = Random(seed)
        val tones = doubleArrayOf(110.0, 220.0, 330.5, 440.0, 1234.5, 3000.0, 7777.0)
        val chans = Array(channels) { c ->
            val noise = DoubleArray(frames) { rnd.nextDouble(-1.0, 1.0) }
            DoubleArray(frames) { i ->
                val t = i.toDouble() / sampleRate
                var v = 0.0
                for ((k, f) in tones.withIndex()) {
                    val am = 0.6 + 0.4 * StrictMath.sin(2 * Math.PI * (0.3 + 0.1 * k) * t)
                    v += 0.06 * am * StrictMath.sin(2 * Math.PI * f * t + c * 0.7 + k)
                }
                v + 0.05 * noise[i]
            }
        }
        val filtered = if (lowpassHz != null) {
            val taps = lowpass(lowpassHz.toDouble() / sampleRate, 511)
            Array(channels) { convolve(chans[it], taps) }
        } else chans
        val full = (1 shl (bits - 1)) - 1
        val out = IntArray(frames * channels)
        for (i in 0 until frames) for (c in 0 until channels) {
            val v = Math.round(filtered[c][i] * full).toInt()
            out[i * channels + c] = v.coerceIn(-full - 1, full)
        }
        return Pcm(sampleRate, channels, bits, out)
    }

    /** Windowed-sinc (Blackman-Harris) low-pass FIR; [cutoff] as a fraction of the sample rate. */
    private fun lowpass(cutoff: Double, n: Int): DoubleArray {
        val m = n - 1
        val h = DoubleArray(n) { i ->
            val x = i - m / 2.0
            val sinc = if (x == 0.0) 2 * cutoff else StrictMath.sin(2 * Math.PI * cutoff * x) / (Math.PI * x)
            val w = 0.35875 - 0.48829 * StrictMath.cos(2 * Math.PI * i / m) +
                0.14128 * StrictMath.cos(4 * Math.PI * i / m) - 0.01168 * StrictMath.cos(6 * Math.PI * i / m)
            sinc * w
        }
        val sum = h.sum()
        return DoubleArray(n) { h[it] / sum }
    }

    private fun convolve(x: DoubleArray, h: DoubleArray): DoubleArray {
        val half = h.size / 2
        return DoubleArray(x.size) { i ->
            var s = 0.0
            for (k in h.indices) {
                val j = i + half - k
                if (j in x.indices) s += x[j] * h[k]
            }
            s
        }
    }

    /** MD5 of the PCM in FLAC's layout (interleaved, little-endian, (bits+7)/8 bytes per sample). */
    fun flacMd5(pcm: Pcm): ByteArray {
        val bytes = (pcm.bits + 7) / 8
        val md = java.security.MessageDigest.getInstance("MD5")
        val buf = ByteArray(pcm.samples.size * bytes)
        var p = 0
        for (s in pcm.samples) { var v = s; repeat(bytes) { buf[p++] = v.toByte(); v = v shr 8 } }
        md.update(buf)
        return md.digest()
    }
}
