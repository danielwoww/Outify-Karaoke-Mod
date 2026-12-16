package cc.tomko.outify.karaoke

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Music is worked on one piece at a time: 44.1 kHz stereo, the length every MDX-Net model takes. */
object Piece {
    const val SAMPLE_RATE = 44100
    const val HOP = 1024
    const val FRAMES = 256
    const val LENGTH = HOP * (FRAMES - 1)

    /**
     * The first and last samples of a piece aren't reliable, because the model saw nothing beyond them. Only what's
     * between them should be played. This is half the longest [MdxFormat.fft].
     */
    const val TRIM = 3840
    const val STEP = LENGTH - 2 * TRIM
}

/**
 * The spectrum an MDX-Net model works on. [compensate]: its output is too quiet by this factor. The numbers are UVR's
 * (model_data_new.json).
 */
enum class MdxFormat(val fft: Int, val bins: Int, val compensate: Float) {
    KARA_2(5120, 2048, 1.065f),
    KIM_VOCAL_2(7680, 3072, 1.009f);

    /** The number of values in a spectrum. */
    val size = 4 * bins * Piece.FRAMES
}

/** How a runtime wants a model's four channels: left real, left imaginary, right real, right imaginary. */
enum class SpectrumLayout {
    /** [frames, bins, channels]: the LiteRT models. */
    CHANNELS_LAST,

    /** [channels, bins, frames]: the original ONNX models. */
    CHANNELS_FIRST,
}

/**
 * Audio to and from the spectrum an MDX-Net model works on. The same numbers as audio-separator's STFT class
 * (torch.stft with a periodic Hann window, centred and reflected at the ends).
 *
 * Keeps its work buffers, so one instance must not be used by two threads at once.
 */
class MdxSpectrum(private val format: MdxFormat, layout: SpectrumLayout) {
    private val n = format.fft
    private val edge = n / 2
    private val toChannel = if (layout == SpectrumLayout.CHANNELS_LAST) 1 else format.bins * Piece.FRAMES
    private val toBin = if (layout == SpectrumLayout.CHANNELS_LAST) 4 else Piece.FRAMES
    private val toFrame = if (layout == SpectrumLayout.CHANNELS_LAST) 4 * format.bins else 1

    private val window = FloatArray(n) { (0.5 - 0.5 * cos(2 * PI * it / n)).toFloat() }
    private val fft = Fft(n)
    private val re = FloatArray(n)
    private val im = FloatArray(n)

    /** What the overlapping windows add up to at each sample, to divide by after the way back. */
    private val envelope = FloatArray(Piece.LENGTH + n).also { sum ->
        for (f in 0 until Piece.FRAMES) for (i in 0 until n) sum[f * Piece.HOP + i] += window[i] * window[i]
    }
    private val sumLeft = FloatArray(Piece.LENGTH + n)
    private val sumRight = FloatArray(Piece.LENGTH + n)

    /** Fills [spectrum] ([MdxFormat.size] values) from one piece of audio. */
    fun analyse(left: FloatArray, right: FloatArray, spectrum: FloatArray) {
        require(left.size == Piece.LENGTH && right.size == Piece.LENGTH && spectrum.size == format.size)
        for (f in 0 until Piece.FRAMES) {
            // Both channels in one transform: left as the real part, right as the imaginary part.
            for (i in 0 until n) {
                val at = reflected(f * Piece.HOP + i - edge)
                re[i] = left[at] * window[i]
                im[i] = right[at] * window[i]
            }
            fft.forward(re, im)
            for (k in 0 until format.bins) {
                val o = k * toBin + f * toFrame
                if (k < SILENT_BINS) {
                    for (c in 0 until 4) spectrum[o + c * toChannel] = 0f
                    continue
                }
                val m = n - k
                spectrum[o] = (re[k] + re[m]) / 2
                spectrum[o + toChannel] = (im[k] - im[m]) / 2
                spectrum[o + 2 * toChannel] = (im[k] + im[m]) / 2
                spectrum[o + 3 * toChannel] = (re[m] - re[k]) / 2
            }
        }
    }

    /** The way back: fills [left] and [right] (one piece each) from [spectrum], made louder by [gain]. */
    fun synthesise(spectrum: FloatArray, left: FloatArray, right: FloatArray, gain: Float = 1f) {
        require(left.size == Piece.LENGTH && right.size == Piece.LENGTH && spectrum.size == format.size)
        sumLeft.fill(0f)
        sumRight.fill(0f)
        for (f in 0 until Piece.FRAMES) {
            re.fill(0f)
            im.fill(0f)
            for (k in 0 until format.bins) {
                val o = k * toBin + f * toFrame
                val lr = spectrum[o]
                val rr = spectrum[o + 2 * toChannel]
                if (k == 0) {
                    re[0] = lr
                    im[0] = rr
                    continue
                }
                val li = spectrum[o + toChannel]
                val ri = spectrum[o + 3 * toChannel]
                re[k] = lr - ri
                im[k] = li + rr
                re[n - k] = lr + ri
                im[n - k] = rr - li
            }
            fft.forward(im, re) // swapping the two parts makes it the inverse, apart from the scale
            for (i in 0 until n) {
                sumLeft[f * Piece.HOP + i] += re[i] * window[i]
                sumRight[f * Piece.HOP + i] += im[i] * window[i]
            }
        }
        for (i in 0 until Piece.LENGTH) {
            val scale = gain / (n * envelope[i + edge])
            left[i] = sumLeft[i + edge] * scale
            right[i] = sumRight[i + edge] * scale
        }
    }

    private fun reflected(i: Int): Int = if (i < 0) -i else if (i >= Piece.LENGTH) 2 * (Piece.LENGTH - 1) - i else i

    private companion object {
        /** The lowest bins are left out, as UVR does. */
        const val SILENT_BINS = 3
    }
}

/** A complex Fourier transform of [n] points, in place. [n] is a power of two times a small odd number. */
internal class Fft(private val n: Int) {
    private val m = Integer.lowestOneBit(n)
    private val odd = n / m
    private val cosines = FloatArray(n) { cos(2 * PI * it / n).toFloat() }
    private val sines = FloatArray(n) { -sin(2 * PI * it / n).toFloat() }
    private val reversed = IntArray(m) { Integer.reverse(it) ushr (Integer.numberOfLeadingZeros(m) + 1) }
    private val a = Array(odd) { FloatArray(m) }
    private val b = Array(odd) { FloatArray(m) }

    fun forward(re: FloatArray, im: FloatArray) {
        for (r in 0 until odd) {
            val x = a[r]
            val y = b[r]
            for (i in 0 until m) {
                val at = odd * reversed[i] + r
                x[i] = re[at]
                y[i] = im[at]
            }
            radix2(x, y)
        }
        for (bin in 0 until n) {
            val k = bin % m
            var sumRe = a[0][k]
            var sumIm = b[0][k]
            var t = bin
            for (r in 1 until odd) {
                val x = a[r][k]
                val y = b[r][k]
                sumRe += x * cosines[t] - y * sines[t]
                sumIm += x * sines[t] + y * cosines[t]
                t += bin
                if (t >= n) t -= n
            }
            re[bin] = sumRe
            im[bin] = sumIm
        }
    }

    /** [m] points that are already in bit-reversed order. */
    private fun radix2(x: FloatArray, y: FloatArray) {
        var half = 1
        while (half < m) {
            val stride = n / (2 * half)
            for (start in 0 until m step 2 * half) {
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
