package cc.tomko.outify.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** How a runtime wants the model's four channels (left real, left imaginary, right real, right imaginary) laid out. */
enum class SpectrumLayout(val channel: Int, val bin: Int, val frame: Int) {
    /** [frames, bins, channels]: the LiteRT model. */
    CHANNELS_LAST(1, 4, Kara2Spectrum.BINS * 4),

    /** [channels, bins, frames]: the original ONNX model. */
    CHANNELS_FIRST(Kara2Spectrum.BINS * Kara2Spectrum.FRAMES, Kara2Spectrum.FRAMES, 1),
}

/**
 * Audio to and from the spectrum UVR's KARA 2 model works on. The same numbers as audio-separator's STFT class
 * (torch.stft with a periodic Hann window, centred and reflected at the ends).
 *
 * Works on one [CHUNK] of 44.1 kHz stereo at a time. The first and last [TRIM] samples of a chunk aren't reliable,
 * because the model saw nothing beyond them: only the [STEP] samples between them should be played.
 *
 * Keeps its work buffers, so one instance must not be used by two threads at once.
 */
class Kara2Spectrum(private val layout: SpectrumLayout) {
    private val window = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
    private val fft = Fft5120()
    private val re = FloatArray(FFT)
    private val im = FloatArray(FFT)

    /** What the overlapping windows add up to at each sample, to divide by after the way back. */
    private val envelope = FloatArray(CHUNK + FFT).also { sum ->
        for (f in 0 until FRAMES) for (i in 0 until FFT) sum[f * HOP + i] += window[i] * window[i]
    }
    private val sumLeft = FloatArray(CHUNK + FFT)
    private val sumRight = FloatArray(CHUNK + FFT)

    /** Fills [spectrum] ([SIZE] floats) from one chunk of audio. */
    fun analyse(left: FloatArray, right: FloatArray, spectrum: FloatArray) {
        require(left.size == CHUNK && right.size == CHUNK && spectrum.size == SIZE)
        for (f in 0 until FRAMES) {
            // Both channels in one transform: left as the real part, right as the imaginary part.
            for (i in 0 until FFT) {
                val at = reflected(f * HOP + i - TRIM)
                re[i] = left[at] * window[i]
                im[i] = right[at] * window[i]
            }
            fft.forward(re, im)
            for (k in 0 until BINS) {
                val o = k * layout.bin + f * layout.frame
                if (k < SILENT_BINS) {
                    for (c in 0 until 4) spectrum[o + c * layout.channel] = 0f
                    continue
                }
                val m = FFT - k
                spectrum[o] = (re[k] + re[m]) / 2
                spectrum[o + layout.channel] = (im[k] - im[m]) / 2
                spectrum[o + 2 * layout.channel] = (im[k] + im[m]) / 2
                spectrum[o + 3 * layout.channel] = (re[m] - re[k]) / 2
            }
        }
    }

    /** The way back: fills [left] and [right] (one chunk each) from [spectrum]. */
    fun synthesise(spectrum: FloatArray, left: FloatArray, right: FloatArray) {
        require(left.size == CHUNK && right.size == CHUNK && spectrum.size == SIZE)
        sumLeft.fill(0f)
        sumRight.fill(0f)
        for (f in 0 until FRAMES) {
            re.fill(0f)
            im.fill(0f)
            for (k in 0 until BINS) {
                val o = k * layout.bin + f * layout.frame
                val lr = spectrum[o]
                val rr = spectrum[o + 2 * layout.channel]
                if (k == 0) {
                    re[0] = lr
                    im[0] = rr
                    continue
                }
                val li = spectrum[o + layout.channel]
                val ri = spectrum[o + 3 * layout.channel]
                re[k] = lr - ri
                im[k] = li + rr
                re[FFT - k] = lr + ri
                im[FFT - k] = rr - li
            }
            fft.forward(im, re) // swapping the two parts makes it the inverse, apart from the scale
            for (i in 0 until FFT) {
                sumLeft[f * HOP + i] += re[i] * window[i]
                sumRight[f * HOP + i] += im[i] * window[i]
            }
        }
        for (i in 0 until CHUNK) {
            val scale = 1f / (FFT * envelope[i + TRIM])
            left[i] = sumLeft[i + TRIM] * scale
            right[i] = sumRight[i + TRIM] * scale
        }
    }

    private fun reflected(i: Int): Int = if (i < 0) -i else if (i >= CHUNK) 2 * (CHUNK - 1) - i else i

    companion object {
        const val SAMPLE_RATE = 44100
        const val FFT = 5120
        const val HOP = 1024
        const val BINS = 2048
        const val FRAMES = 256
        const val SIZE = 4 * BINS * FRAMES
        const val CHUNK = HOP * (FRAMES - 1)
        const val TRIM = FFT / 2
        const val STEP = CHUNK - 2 * TRIM

        /** The model's output is the karaoke track, a little too quiet by this factor. The lead is the song minus it. */
        const val COMPENSATE = 1.065f

        /** The lowest bins are left out, as UVR does. */
        private const val SILENT_BINS = 3
    }
}

/** A complex Fourier transform of 5120 = 5 x 1024 points, in place. */
internal class Fft5120 {
    private val cosines = FloatArray(N) { cos(2 * PI * it / N).toFloat() }
    private val sines = FloatArray(N) { -sin(2 * PI * it / N).toFloat() }
    private val reversed = IntArray(M) { Integer.reverse(it) ushr (32 - 10) }
    private val a = Array(5) { FloatArray(M) }
    private val b = Array(5) { FloatArray(M) }

    fun forward(re: FloatArray, im: FloatArray) {
        for (r in 0 until 5) {
            val x = a[r]
            val y = b[r]
            for (i in 0 until M) {
                val at = 5 * reversed[i] + r
                x[i] = re[at]
                y[i] = im[at]
            }
            radix2(x, y)
        }
        for (k in 0 until M) {
            for (q in 0 until 5) {
                val bin = k + q * M
                var sumRe = a[0][k]
                var sumIm = b[0][k]
                for (r in 1 until 5) {
                    val t = r * bin % N
                    val x = a[r][k]
                    val y = b[r][k]
                    sumRe += x * cosines[t] - y * sines[t]
                    sumIm += x * sines[t] + y * cosines[t]
                }
                re[bin] = sumRe
                im[bin] = sumIm
            }
        }
    }

    /** 1024 points that are already in bit-reversed order. */
    private fun radix2(x: FloatArray, y: FloatArray) {
        var half = 1
        while (half < M) {
            val stride = N / (2 * half)
            for (start in 0 until M step 2 * half) {
                for (j in 0 until half) {
                    val c = cosines[j * stride]
                    val s = sines[j * stride]
                    val p = start + j
                    val q = p + half
                    val tr = x[q] * c - y[q] * s
                    val ti = x[q] * s + y[q] * c
                    x[q] = x[p] - tr
                    y[q] = y[p] - ti
                    x[p] += tr
                    y[p] += ti
                }
            }
            half *= 2
        }
    }

    private companion object {
        const val N = 5120
        const val M = 1024
    }
}

/** How closely [other] follows [reference], in dB. Above about 40 dB the difference can't be heard. */
fun similarityDb(reference: FloatArray, other: FloatArray): Double {
    var signal = 0.0
    var error = 0.0
    for (i in reference.indices) {
        val d = (reference[i] - other[i]).toDouble()
        signal += reference[i].toDouble() * reference[i]
        error += d * d
    }
    if (!error.isFinite()) return Double.NEGATIVE_INFINITY
    return 10 * kotlin.math.log10(signal / maxOf(error, 1e-30))
}
