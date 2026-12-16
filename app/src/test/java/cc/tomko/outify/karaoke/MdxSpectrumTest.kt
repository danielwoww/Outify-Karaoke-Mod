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

class MdxSpectrumTest {
    @Test
    fun `fft matches the definition`() {
        for (n in MdxFormat.entries.map { it.fft }) checkFft(n)
    }

    private fun checkFft(n: Int) {
        val random = Random(1)
        val x = FloatArray(n) { random.nextFloat() - 0.5f }
        val y = FloatArray(n) { random.nextFloat() - 0.5f }
        val re = x.copyOf()
        val im = y.copyOf()
        Fft(n).forward(re, im)
        for (k in listOf(0, 1, 7, 511, 512, 2560, 4097, n - 1)) {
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
        fun tone(hz: Double, gain: Double) = FloatArray(Piece.LENGTH) {
            (gain * sin(2 * PI * hz * it / Piece.SAMPLE_RATE)).toFloat()
        }

        val left = tone(440.0, 0.5)
        val right = tone(3000.0, 0.2)
        for ((format, layout) in MdxFormat.entries.flatMap { f -> SpectrumLayout.entries.map { f to it } }) {
            val spectrum = MdxSpectrum(format, layout)
            val values = FloatArray(format.size)
            val outLeft = FloatArray(Piece.LENGTH)
            val outRight = FloatArray(Piece.LENGTH)
            spectrum.analyse(left, right, values)
            spectrum.synthesise(values, outLeft, outRight)
            val kept = Piece.TRIM until Piece.LENGTH - Piece.TRIM
            assertTrue(similarityDb(left.sliceArray(kept), outLeft.sliceArray(kept)) > 60)
            assertTrue(similarityDb(right.sliceArray(kept), outRight.sliceArray(kept)) > 60)
        }
    }

    /** The whole path against audio-separator's own code. Needs the files tools/karaoke-models/make_reference.py writes. */
    @Test
    fun `separates like audio-separator`() {
        val root = System.getenv("KARAOKE_REFERENCE")?.let(::File)
        assumeTrue("KARAOKE_REFERENCE isn't set", root != null)
        for ((format, name) in mapOf(MdxFormat.KARA_2 to "kara2", MdxFormat.KIM_VOCAL_2 to "kim_vocal2")) {
            val folder = File(root, name)
            val spectrum = MdxSpectrum(format, SpectrumLayout.CHANNELS_FIRST)
            val values = FloatArray(format.size)
            spectrum.analyse(floats(File(folder, "left.f32")), floats(File(folder, "right.f32")), values)
            assertTrue(similarityDb(floats(File(folder, "spectrum.f32")), values) > 80)

            val env = OrtEnvironment.getEnvironment()
            env.createSession(File(folder, "model.onnx").path).use { session ->
                val shape = longArrayOf(1, 4, format.bins.toLong(), Piece.FRAMES.toLong())
                OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape).use { input ->
                    session.run(mapOf("input" to input)).use { result ->
                        (result[0] as OnnxTensor).floatBuffer.get(values)
                    }
                }
            }
            val outLeft = FloatArray(Piece.LENGTH)
            val outRight = FloatArray(Piece.LENGTH)
            spectrum.synthesise(values, outLeft, outRight)
            val scores = listOf("left" to outLeft, "right" to outRight).map { (side, out) ->
                similarityDb(floats(File(folder, "out_$side.f32")), out)
            }
            println("$name against audio-separator: $scores dB")
            assertTrue(scores.all { it > 60 })
        }
    }

    private fun floats(file: File): FloatArray {
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buffer.remaining()).also(buffer::get)
    }
}
