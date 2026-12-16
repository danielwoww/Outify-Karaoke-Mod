package cc.tomko.outify.karaoke

import android.content.Context
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** One way of running KARA 2 on this phone. None of them may quietly use the CPU instead: then they fail to open. */
interface Kara2Engine : AutoCloseable {
    val layout: SpectrumLayout

    /** Runs the model on [input] and puts the result in [output]. Returns when it's really finished. */
    fun run(input: FloatArray, output: FloatArray)
}

enum class Kara2Hardware(val label: String) {
    GPU("GPU") {
        override fun open(context: Context): Kara2Engine = LiteRtEngine(
            Kara2Models.file(context, Kara2Models.LITERT),
            CompiledModel.Options(Accelerator.GPU).apply {
                gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP16)
                disableAutoFallbackToCpu()
            },
        )
    },
    CPU("CPU, $CPU_THREADS threads") {
        override fun open(context: Context): Kara2Engine = LiteRtEngine(
            Kara2Models.file(context, Kara2Models.LITERT),
            CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = CPU_THREADS) },
        )
    };

    abstract fun open(context: Context): Kara2Engine
}

private const val CPU_THREADS = 4

private class LiteRtEngine(model: File, options: CompiledModel.Options) : Kara2Engine {
    override val layout = SpectrumLayout.CHANNELS_LAST
    private val compiled = CompiledModel.create(model.path, options)
    private val inputs = compiled.createInputBuffers()
    private val outputs = compiled.createOutputBuffers()

    override fun run(input: FloatArray, output: FloatArray) {
        inputs[0].writeFloat(input)
        compiled.run(inputs, outputs)
        outputs[0].readFloat().copyInto(output) // also waits for the GPU
    }

    override fun close() {
        inputs.forEach { it.close() }
        outputs.forEach { it.close() }
        compiled.close()
    }
}

/** The model files tools/kara2/convert_kara2.py writes. They're in debug builds only, and not in git. */
object Kara2Models {
    class Model(val name: String, val sha256: String)

    val LITERT = Model("kara2.tflite", "c7a8d82e520df7abee14216178279350d0e8681f6bb8b53ff12eab1050f3ec6e")

    /** The runtimes read from a path, so each model is copied out of the app once, and checked on the way. */
    fun file(context: Context, model: Model): File {
        val folder = File(context.noBackupFilesDir, "karaoke").apply { mkdirs() }
        val target = File(folder, "${model.sha256.take(12)}-${model.name}")
        if (target.exists()) return target
        val part = File(folder, "${model.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.assets.open("karaoke/${model.name}").use { from ->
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
            throw IOException("${model.name} isn't in this build. See tools/kara2/README.md", e)
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != model.sha256) {
            throw IOException("${model.name} isn't the file this was written for")
        }
        if (!part.renameTo(target)) throw IOException("Couldn't save ${model.name}")
        return target
    }
}
