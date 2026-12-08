package dev.seeksoul.slsk.flac

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What the frequency content says about a lossless file.
 *
 * Lossy encoders (MP3, AAC, …) throw away the highest frequencies with a steep low-pass filter,
 * at about 16 kHz for 128 kbps MP3 and 19–20 kHz for 256–320 kbps. Converting such a file to
 * FLAC can't bring that content back, so a "FLAC" whose spectrum falls off a cliff well below
 * 20 kHz was almost certainly made from a lossy file. This is a heuristic: a cut at ~20 kHz or
 * above can't be told apart from a real CD, and some genuine masters are filtered too.
 */
data class SpectrumVerdict(val kind: Kind, val cutoffHz: Int?, val message: String) {
    enum class Kind { GENUINE, LIKELY_LOSSY, POSSIBLY_LOSSY, UPSAMPLED, INCONCLUSIVE }
}

/** Averages the power spectrum of a mono signal ([add] samples in -1..1), then looks for a lossy cut-off. */
class SpectrumAnalyzer(
    private val sampleRate: Int,
    /** Analyze one window out of this many (to bound the work on long files). */
    private val windowStride: Int = 1,
) {
    private val n = FFT_SIZE
    private val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) }
    private val power = DoubleArray(n / 2)
    private val buf = DoubleArray(n)
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private var fill = 0
    private var windowIndex = 0
    var windowsUsed = 0; private set

    fun add(sample: Double) {
        buf[fill++] = sample
        if (fill == n) {
            if (windowIndex++ % windowStride == 0) analyze()
            fill = 0
        }
    }

    private fun analyze() {
        var sumSq = 0.0
        for (i in 0 until n) sumSq += buf[i] * buf[i]
        if (sqrt(sumSq / n) < SILENCE_RMS) return // skip silence and fades: they'd hide the spectrum
        for (i in 0 until n) { re[i] = buf[i] * window[i]; im[i] = 0.0 }
        fft(re, im)
        for (k in 0 until n / 2) power[k] += re[k] * re[k] + im[k] * im[k]
        windowsUsed++
    }

    fun verdict(): SpectrumVerdict {
        if (windowsUsed < MIN_WINDOWS) {
            return SpectrumVerdict(SpectrumVerdict.Kind.INCONCLUSIVE, null, "Not enough audio to judge")
        }
        val nyquist = sampleRate / 2
        val binHz = sampleRate.toDouble() / n
        val bands = (nyquist / BAND_HZ)
        val level = DoubleArray(bands) { b ->
            val from = (b * BAND_HZ / binHz).toInt()
            val to = max(from + 1, ((b + 1) * BAND_HZ / binHz).toInt())
            var sum = 0.0
            for (k in from until min(to, n / 2)) sum += power[k]
            10 * log10(sum / (to - from) / windowsUsed + 1e-30)
        }

        // Find the steepest drop between the 1.5 kHz below a band edge and the 1.5 kHz above it,
        // where everything above stays low up to Nyquist.
        var bestDrop = 0.0
        var bestEdge = -1
        for (edge in (MIN_CUTOFF_HZ / BAND_HZ) until bands - 2) {
            val below = mean(level, edge - 6, edge)
            val above = mean(level, edge + 1, min(edge + 7, bands))
            var ceiling = Double.NEGATIVE_INFINITY
            for (b in edge + 1 until bands) ceiling = max(ceiling, level[b])
            val drop = below - above
            if (drop > bestDrop && ceiling < below - CEILING_MARGIN_DB) { bestDrop = drop; bestEdge = edge }
        }
        val cutoff = if (bestDrop >= CLIFF_DB) bestEdge * BAND_HZ else null
        return classify(cutoff)
    }

    private fun classify(cutoff: Int?): SpectrumVerdict {
        val k = SpectrumVerdict.Kind.entries
        fun khz(hz: Int) = String.format(java.util.Locale.US, "%.1f kHz", hz / 1000.0)
        return when {
            cutoff == null -> SpectrumVerdict(k[0], null, "No sign of lossy encoding")
            cutoff < 16_500 -> SpectrumVerdict(SpectrumVerdict.Kind.LIKELY_LOSSY, cutoff,
                "Sound stops at ${khz(cutoff)}: probably made from a ≈128 kbps MP3 or lower")
            cutoff < 19_000 -> SpectrumVerdict(SpectrumVerdict.Kind.LIKELY_LOSSY, cutoff,
                "Sound stops at ${khz(cutoff)}: probably made from a ≈160–256 kbps lossy file")
            cutoff < 20_000 -> SpectrumVerdict(SpectrumVerdict.Kind.POSSIBLY_LOSSY, cutoff,
                "Sound stops at ${khz(cutoff)}: possibly made from a ≈256–320 kbps lossy file")
            sampleRate >= 88_200 && cutoff <= 24_000 -> SpectrumVerdict(SpectrumVerdict.Kind.UPSAMPLED, cutoff,
                "Nothing above ${khz(cutoff)}: probably upsampled from CD quality, not real hi-res")
            else -> SpectrumVerdict(SpectrumVerdict.Kind.GENUINE, cutoff, "No sign of lossy encoding")
        }
    }

    private fun mean(a: DoubleArray, from: Int, to: Int): Double {
        var s = 0.0
        for (i in from until to) s += a[i]
        return s / (to - from)
    }

    companion object {
        const val FFT_SIZE = 4096
        private const val BAND_HZ = 250
        private const val MIN_CUTOFF_HZ = 11_000
        private const val CLIFF_DB = 25.0
        private const val CEILING_MARGIN_DB = 15.0
        private const val SILENCE_RMS = 1e-3 // -60 dBFS
        private const val MIN_WINDOWS = 10

        /** In-place iterative radix-2 FFT. */
        fun fft(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
                j = j xor bit
                if (i < j) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var len = 2
            while (len <= n) {
                val ang = -2 * PI / len
                val wr = cos(ang); val wi = sin(ang)
                var i = 0
                while (i < n) {
                    var cr = 1.0; var ci = 0.0
                    for (k in 0 until len / 2) {
                        val a = i + k; val b = a + len / 2
                        val xr = re[b] * cr - im[b] * ci
                        val xi = re[b] * ci + im[b] * cr
                        re[b] = re[a] - xr; im[b] = im[a] - xi
                        re[a] += xr; im[a] += xi
                        val ncr = cr * wr - ci * wi
                        ci = cr * wi + ci * wr; cr = ncr
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
