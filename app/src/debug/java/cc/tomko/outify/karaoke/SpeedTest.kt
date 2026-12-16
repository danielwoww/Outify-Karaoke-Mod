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

/** Seconds of music each piece adds. */
private const val PIECE_SECONDS = KaraokeStream.ADVANCE.toDouble() / Piece.SAMPLE_RATE

sealed interface SpeedResult {
    val hardware: MdxHardware

    data class Failed(override val hardware: MdxHardware, val reason: String) : SpeedResult

    /** Speeds are times real time, for the whole job (both models). Above 1 it keeps up. */
    data class Done(
        override val hardware: MdxHardware,
        val setupMs: Long,
        val pieces: Int,
        val speed: Double,
        val speedAtEnd: Double,
        val pieceMs: Long,
        val slowestPieceMs: Long,
        val similarityDb: Double,
        val heat: String,
    ) : SpeedResult {
        /** Far off means the hardware gets the sums wrong, and its speed means nothing. */
        val correct get() = similarityDb > 25
    }
}

object SpeedTest {
    /** Tests these kinds of hardware in turn. [progress] gets a line to show. */
    suspend fun run(context: Context, which: List<MdxHardware>, progress: (String) -> Unit, result: (SpeedResult) -> Unit) {
        Log.i(TAG, "phone=${Build.MANUFACTURER} ${Build.MODEL} chip=${chip()} android=${Build.VERSION.SDK_INT}")
        val work = KaraokeStream.Work()
        music(1).copyInto(work.left)
        music(2).copyInto(work.right)
        progress("Getting the models ready")
        // What the answer should be: from the CPU, which runs the models as they were made.
        val reference = try {
            VoiceRemover(context, MdxHardware.CPU, backingToo = true).use { answer(it, work) }
        } catch (e: Throwable) {
            Log.e(TAG, "reference failed", e)
            result(SpeedResult.Failed(MdxHardware.CPU, describe(e)))
            return
        }
        for (hardware in which) {
            currentCoroutineContext().ensureActive()
            progress("${hardware.label}: getting ready")
            val outcome = try {
                test(context, hardware, work, reference, progress)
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
        context: Context, hardware: MdxHardware, work: KaraokeStream.Work, reference: FloatArray, progress: (String) -> Unit,
    ): SpeedResult {
        val opened = SystemClock.elapsedRealtime()
        VoiceRemover(context, hardware, backingToo = true).use { remover ->
            val similarity = similarityDb(reference, answer(remover, work)) // the first run also warms up
            val setup = SystemClock.elapsedRealtime() - opened
            val times = mutableListOf<Long>()
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < RUN_MS || times.size < 3) {
                currentCoroutineContext().ensureActive()
                progress("${hardware.label}: ${(SystemClock.elapsedRealtime() - start) / 1000} of ${RUN_MS / 1000} seconds")
                val a = System.nanoTime()
                remover.remove(work)
                times += System.nanoTime() - a
            }
            return SpeedResult.Done(
                hardware = hardware,
                setupMs = setup,
                pieces = times.size,
                speed = PIECE_SECONDS * 1e9 / times.average(),
                speedAtEnd = PIECE_SECONDS * 1e9 / times.takeLast(maxOf(1, times.size / 4)).average(),
                pieceMs = (times.average() / 1e6).toLong(),
                slowestPieceMs = times.max() / 1_000_000,
                similarityDb = similarity,
                heat = heat(context),
            )
        }
    }

    /** One piece through both models: the part that would be played. */
    private fun answer(remover: VoiceRemover, work: KaraokeStream.Work): FloatArray {
        remover.remove(work)
        val kept = Piece.TRIM until Piece.LENGTH - Piece.TRIM
        return work.karaokeLeft.sliceArray(kept) + work.karaokeRight.sliceArray(kept) +
            work.musicLeft.sliceArray(kept) + work.musicRight.sliceArray(kept)
    }

    /** Something like music: chords with overtones, and a little noise. The model's speed doesn't depend on the sound. */
    private fun music(seed: Int): FloatArray {
        val random = Random(seed)
        val notes = List(4) { 110.0 * (it + 2) * (1 + random.nextDouble() * 0.02) }
        return FloatArray(Piece.LENGTH) { i ->
            val t = i.toDouble() / Piece.SAMPLE_RATE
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
