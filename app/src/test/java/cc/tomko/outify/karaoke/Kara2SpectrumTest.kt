package cc.tomko.outify.karaoke

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class Kara2SpectrumTest {
    @Test
    fun `fft matches the definition`() {
        val n = 5120
        val random = Random(1)
        val x = FloatArray(n) { random.nextFloat() - 0.5f }
        val y = FloatArray(n) { random.nextFloat() - 0.5f }
        val re = x.copyOf()
        val im = y.copyOf()
        Fft5120().forward(re, im)
        for (k in listOf(0, 1, 7, 1023, 1024, 2560, 4097, 5119)) {
            var a = 0.0
            var b = 0.0
            for (i in 0 until n) {
                val t = -2 * PI * ((i.toLong() * k) % n) / n
                a += x[i] * cos(t) - y[i] * sin(t)
                b += x[i] * sin(t) + y[i] * cos(t)
            }
            assertEquals(a, re[k].toDouble(), 1e-3)
            assertEquals(b, im[k].toDouble(), 1e-3)
        }
    }

    @Test
    fun `audio survives the way there and back in both layouts`() {
        // Tones inside the model's range: above the bins left out, below 17.6 kHz.
        fun tone(hz: Double, gain: Double) = FloatArray(Kara2Spectrum.CHUNK) {
            (gain * sin(2 * PI * hz * it / Kara2Spectrum.SAMPLE_RATE)).toFloat()
        }

        val left = tone(440.0, 0.5)
        val right = tone(3000.0, 0.2)
        for (layout in SpectrumLayout.entries) {
            val spectrum = Kara2Spectrum(layout)
            val values = FloatArray(Kara2Spectrum.SIZE)
            val outLeft = FloatArray(Kara2Spectrum.CHUNK)
            val outRight = FloatArray(Kara2Spectrum.CHUNK)
            spectrum.analyse(left, right, values)
            spectrum.synthesise(values, outLeft, outRight)
            val kept = Kara2Spectrum.TRIM until Kara2Spectrum.CHUNK - Kara2Spectrum.TRIM
            assertTrue(similarityDb(left.sliceArray(kept), outLeft.sliceArray(kept)) > 60)
            assertTrue(similarityDb(right.sliceArray(kept), outRight.sliceArray(kept)) > 60)
        }
    }

    /** The whole path against audio-separator's own code. Needs the files tools/kara2/make_reference.py writes. */
    @Test
    fun `separates like audio-separator`() {
        val folder = System.getenv("KARA2_REFERENCE")?.let(::File)
        assumeTrue("KARA2_REFERENCE isn't set", folder != null)
        val left = floats(File(folder, "left.f32"))
        val right = floats(File(folder, "right.f32"))
        val spectrum = Kara2Spectrum(SpectrumLayout.CHANNELS_FIRST)
        val values = FloatArray(Kara2Spectrum.SIZE)
        spectrum.analyse(left, right, values)
        assertTrue(similarityDb(floats(File(folder, "spectrum.f32")), values) > 80)

        val env = OrtEnvironment.getEnvironment()
        env.createSession(File(folder, "kara2_b1.onnx").path).use { session ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(values), longArrayOf(1, 4, 2048, 256)).use { input ->
                session.run(mapOf("input" to input)).use { result ->
                    (result[0] as OnnxTensor).floatBuffer.get(values)
                }
            }
        }
        val outLeft = FloatArray(Kara2Spectrum.CHUNK)
        val outRight = FloatArray(Kara2Spectrum.CHUNK)
        spectrum.synthesise(values, outLeft, outRight)
        val scores = listOf("left" to outLeft, "right" to outRight).map { (name, out) ->
            similarityDb(floats(File(folder, "out_$name.f32")), out)
        }
        println("KARA2 against audio-separator: $scores dB")
        assertTrue(scores.all { it > 60 })
    }

    private fun floats(file: File): FloatArray {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buffer.remaining()).also(buffer::get)
    }
}
