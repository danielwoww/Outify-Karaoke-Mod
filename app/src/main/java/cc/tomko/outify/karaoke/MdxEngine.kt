package cc.tomko.outify.karaoke

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** The models tools/karaoke-models/convert_mdx.py writes. They're not in git. */
enum class MdxModel(val asset: String, private val sha256: String, val format: MdxFormat) {
    /** Takes the lead vocal out, and leaves the backing vocals. */
    KARA_2("kara2.tflite", "055b747cc17218f5cf9662f5850b318558db72322141377fabf05656d1aa16e1", MdxFormat.KARA_2),

    /** Finds every voice. */
    KIM_VOCAL_2("kim_vocal2.tflite", "2df59f9204fb705bc231789079dec12ec54d59d1e88bbd1373db4e4ec1356a31", MdxFormat.KIM_VOCAL_2);

    /** The runtime reads from a path, so the model is copied out of the app once, and checked on the way. */
    fun file(context: Context): File {
        val folder = File(context.noBackupFilesDir, "karaoke").apply { mkdirs() }
        val target = File(folder, "${sha256.take(12)}-$asset")
        if (target.exists()) return target
        folder.listFiles { f -> f.name.endsWith("-$asset") }?.forEach { it.delete() } // an earlier version
        val part = File(folder, "$asset.part")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.assets.open("karaoke/$asset").use { from ->
                part.outputStream().use { to ->
                    val chunk = ByteArray(1 shl 16)
                    while (true) {
                        val n = from.read(chunk)
                        if (n < 0) break
                        digest.update(chunk, 0, n)
                        to.write(chunk, 0, n)
                    }
                }
            }
        } catch (e: IOException) {
            throw IOException("$asset isn't in this build. See tools/karaoke-models/README.md", e)
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != sha256) {
            throw IOException("$asset isn't the file this was written for")
        }
        if (!part.renameTo(target)) throw IOException("Couldn't save $asset")
        return target
    }
}

enum class MdxHardware(val label: String) { GPU("GPU"), CPU("CPU, $CPU_THREADS threads") }

private const val CPU_THREADS = 4

/**
 * [model] on this phone's [hardware], from audio to audio. Never quietly uses the CPU instead of the GPU: then it can't
 * be made.
 */
class MdxEngine(context: Context, private val model: MdxModel, hardware: MdxHardware) : AutoCloseable {
    private val spectrum = MdxSpectrum(model.format, SpectrumLayout.CHANNELS_LAST)
    private val values = FloatArray(model.format.size)
    private val compiled = CompiledModel.create(
        model.file(context).path,
        when (hardware) {
            MdxHardware.GPU -> CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP16)
                disableAutoFallbackToCpu()
            }
            MdxHardware.CPU -> CompiledModel.Options(Accelerator.CPU).apply {
                cpuOptions = CompiledModel.CpuOptions(numThreads = CPU_THREADS)
            }
        },
    )
    private val inputs = compiled.createInputBuffers()
    private val outputs = compiled.createOutputBuffers()

    /** Runs the model on one [Piece] of audio. The result can go to the same arrays. */
    fun run(left: FloatArray, right: FloatArray, outLeft: FloatArray, outRight: FloatArray) {
        spectrum.analyse(left, right, values)
        inputs[0].writeFloat(values)
        compiled.run(inputs, outputs)
        // Reading also waits for the GPU.
        spectrum.synthesise(outputs[0].readFloat(), outLeft, outRight, model.format.compensate)
    }

    override fun close() {
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        compiled.close()
    }
}
