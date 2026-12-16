package cc.tomko.outify.karaoke

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val TAG = "KaraokeSpeedTest"

/** How long each kind of hardware keeps going. Live separation never stops, so a phone that heats up has to show it. */
private const val RUN_MS = 60_000L

/** Seconds of music each chunk adds. */
private const val STEP_SECONDS = Kara2Spectrum.STEP.toDouble() / Kara2Spectrum.SAMPLE_RATE

sealed interface SpeedResult {
    val hardware: Kara2Hardware

    data class Failed(override val hardware: Kara2Hardware, val reason: String) : SpeedResult

    /** Speeds are times real time, for the whole job (spectrum, model, and back to audio). Above 1 it keeps up. */
    data class Done(
        override val hardware: Kara2Hardware,
        val setupMs: Long,
        val chunks: Int,
        val speed: Double,
        val speedAtEnd: Double,
        val slowestChunkMs: Long,
        val modelMs: Long,
        val audioMs: Long,
        val similarityDb: Double,
        val heat: String,
    ) : SpeedResult {
        /** Far off means the hardware gets the sums wrong, and its speed means nothing. */
        val correct get() = similarityDb > 25
    }
}

object SpeedTest {
    /** Tests these kinds of hardware in turn. [progress] gets a line to show. */
    suspend fun run(context: Context, which: List<Kara2Hardware>, progress: (String) -> Unit, result: (SpeedResult) -> Unit) {
        Log.i(TAG, "phone=${Build.MANUFACTURER} ${Build.MODEL} chip=${chip()} android=${Build.VERSION.SDK_INT}")
        val left = music(1)
        val right = music(2)
        progress("Getting the model ready")
        // What the answer should be: from the CPU, which runs the model as it was made.
        val reference = try {
            Kara2Hardware.CPU.open(context).use { separate(it, left, right) }
        } catch (e: Throwable) {
            Log.e(TAG, "reference failed", e)
            result(SpeedResult.Failed(Kara2Hardware.CPU, describe(e)))
            return
        }
        for (hardware in which) {
            currentCoroutineContext().ensureActive()
            progress("${hardware.label}: getting ready (this can take a few minutes)")
            val outcome = try {
                test(context, hardware, left, right, reference, progress)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) { // a missing library is an Error
                Log.w(TAG, "${hardware.label} failed", e)
                SpeedResult.Failed(hardware, describe(e))
            }
            Log.i(TAG, "result $outcome")
            result(outcome)
        }
        Log.i(TAG, "finished")
    }

    private suspend fun test(
        context: Context, hardware: Kara2Hardware, left: FloatArray, right: FloatArray, reference: FloatArray,
        progress: (String) -> Unit,
    ): SpeedResult {
        val opened = SystemClock.elapsedRealtime()
        hardware.open(context).use { engine ->
            val similarity = similarityDb(reference, separate(engine, left, right)) // the first run also warms up
            val setup = SystemClock.elapsedRealtime() - opened

            val spectrum = Kara2Spectrum(engine.layout)
            val values = FloatArray(Kara2Spectrum.SIZE)
            val outLeft = FloatArray(Kara2Spectrum.CHUNK)
            val outRight = FloatArray(Kara2Spectrum.CHUNK)
            val model = mutableListOf<Long>()
            val total = mutableListOf<Long>()
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < RUN_MS || total.size < 3) {
                currentCoroutineContext().ensureActive()
                progress("${hardware.label}: ${(SystemClock.elapsedRealtime() - start) / 1000} of ${RUN_MS / 1000} seconds")
                val a = System.nanoTime()
                spectrum.analyse(left, right, values)
                val b = System.nanoTime()
                engine.run(values, values)
                val c = System.nanoTime()
                spectrum.synthesise(values, outLeft, outRight)
                total += System.nanoTime() - a
                model += c - b
            }
            val tail = total.takeLast(maxOf(1, total.size / 4))
            return SpeedResult.Done(
                hardware = hardware,
                setupMs = setup,
                chunks = total.size,
                speed = STEP_SECONDS * 1e9 / total.average(),
                speedAtEnd = STEP_SECONDS * 1e9 / tail.average(),
                slowestChunkMs = total.max() / 1_000_000,
                modelMs = (model.average() / 1e6).toLong(),
                audioMs = ((total.average() - model.average()) / 1e6).toLong(),
                similarityDb = similarity,
                heat = heat(context),
            )
        }
    }

    /** One chunk through [engine]: the part that would be played, left then right. */
    private fun separate(engine: Kara2Engine, left: FloatArray, right: FloatArray): FloatArray {
        val spectrum = Kara2Spectrum(engine.layout)
        val values = FloatArray(Kara2Spectrum.SIZE)
        spectrum.analyse(left, right, values)
        engine.run(values, values)
        val outLeft = FloatArray(Kara2Spectrum.CHUNK)
        val outRight = FloatArray(Kara2Spectrum.CHUNK)
        spectrum.synthesise(values, outLeft, outRight)
        val kept = Kara2Spectrum.TRIM until Kara2Spectrum.CHUNK - Kara2Spectrum.TRIM
        return outLeft.sliceArray(kept) + outRight.sliceArray(kept)
    }

    /** Something like music: chords with overtones, and a little noise. The model's speed doesn't depend on the sound. */
    private fun music(seed: Int): FloatArray {
        val random = Random(seed)
        val notes = List(4) { 110.0 * (it + 2) * (1 + random.nextDouble() * 0.02) }
        return FloatArray(Kara2Spectrum.CHUNK) { i ->
            val t = i.toDouble() / Kara2Spectrum.SAMPLE_RATE
            var x = 0.0
            for (hz in notes) for (overtone in 1..5) x += sin(2 * PI * hz * overtone * t) / overtone
            (0.06 * x * (0.6 + 0.4 * sin(2 * PI * 2 * t)) + 0.02 * (random.nextDouble() - 0.5)).toFloat()
        }
    }

    fun chip(): String = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE

    private fun heat(context: Context): String {
        if (Build.VERSION.SDK_INT < 29) return "unknown"
        return when (context.getSystemService(PowerManager::class.java).currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "normal"
            PowerManager.THERMAL_STATUS_LIGHT -> "a little warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "warm, slowing down"
            else -> "hot, slowed down"
        }
    }

    private fun describe(e: Throwable) = e.message?.lineSequence()?.first()?.take(200) ?: e.javaClass.simpleName
}
