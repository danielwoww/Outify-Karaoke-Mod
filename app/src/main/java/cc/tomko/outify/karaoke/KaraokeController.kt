package cc.tomko.outify.karaoke

import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.PlaybackStateHolder
import cc.tomko.outify.playback.model.PlaybackOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "Karaoke"

enum class KaraokeStatus { OFF, STARTING, ON, NOT_AVAILABLE, TOO_SLOW }

data class KaraokeState(
    val status: KaraokeStatus = KaraokeStatus.OFF,
    /** How much of the vocals is taken out, 0 to 1. At 1 they're gone. */
    val strength: Float = 1f,
    /** Whether the backing vocals stay. */
    val keepBacking: Boolean = true,
    /** This phone can tell the backing vocals from the music. */
    val canRemoveBacking: Boolean = false,
)

/** Turns karaoke on and off, and takes the lead vocal out of what's waiting in [stream]. */
@Singleton
class KaraokeController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val settings: SettingsRepository,
    private val playback: PlaybackStateHolder,
) {
    val stream = KaraokeStream()

    /** Set by the player: goes to the next track if the decoder is already there, and returns whether it did. */
    @Volatile
    var skip: () -> Boolean = { false }

    private val _state = MutableStateFlow(KaraokeState())
    val state: StateFlow<KaraokeState> = _state.asStateFlow()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = Object()
    private var wanted = false
    private var running = false

    /** Since when no music has been playing on this phone, or null while it is. */
    private var idleSince: Long? = SystemClock.elapsedRealtime()

    /** How long the models stay ready after the music stops. They take most of a gigabyte, but seconds to load again. */
    @Volatile
    var keepReadyMs = 5 * 60_000L

    /** This phone is too slow for both models. */
    @Volatile
    private var onlyLead = false
    private val touched = AtomicBoolean()

    init {
        scope.launch {
            playback.state.map { it.isPlaying && it.owner == PlaybackOwner.LOCAL }.distinctUntilChanged().collect { playing ->
                synchronized(lock) {
                    idleSince = if (playing) null else SystemClock.elapsedRealtime()
                    lock.notifyAll()
                }
            }
        }
        scope.launch {
            val strength = settings.karaokeStrength.first()
            val keepBacking = settings.karaokeKeepBacking.first()
            if (!touched.get()) {
                showStrength(strength)
                showKeepBacking(keepBacking)
            }
            if (settings.karaokeEnabled.first() && !touched.get()) turn(on = true)
            saveStrength()
        }
    }

    @OptIn(FlowPreview::class)
    private suspend fun saveStrength() {
        // The slider sends many values while it's dragged. Only the one it stops at is saved.
        val values = MutableStateFlow(_state.value.strength)
        scope.launch { _state.collect { values.value = it.strength } }
        values.drop(1).debounce(400).collect { settings.setKaraokeStrength(it) }
    }

    fun setStrength(strength: Float) {
        touched.set(true)
        showStrength(strength)
    }

    private fun showStrength(strength: Float) {
        stream.vocals = 1 - strength
        _state.update { it.copy(strength = strength) }
    }

    fun setKeepBacking(keep: Boolean) {
        touched.set(true)
        showKeepBacking(keep)
        scope.launch { settings.setKaraokeKeepBacking(keep) }
    }

    private fun showKeepBacking(keep: Boolean) {
        stream.keepBacking = keep
        _state.update { it.copy(keepBacking = keep) }
    }

    fun setEnabled(on: Boolean) {
        touched.set(true)
        scope.launch { settings.setKaraokeEnabled(on) }
        turn(on)
    }

    private fun turn(on: Boolean) {
        synchronized(lock) {
            wanted = on
            if (on) {
                _state.update { if (it.status == KaraokeStatus.ON) it else it.copy(status = KaraokeStatus.STARTING) }
                if (!running) {
                    running = true
                    Thread(::work, "KaraokeVocals").apply { isDaemon = true }.start()
                }
            } else {
                stream.enabled = false
                _state.update { it.copy(status = KaraokeStatus.OFF) }
                lock.notifyAll()
            }
        }
    }

    private fun isWanted() = synchronized(lock) { wanted }

    private fun idleForLong() = synchronized(lock) {
        idleSince?.let { SystemClock.elapsedRealtime() - it >= keepReadyMs } ?: false
    }

    /** Waits with the models closed until there's music again. What was already worked on is kept, and plays meanwhile. */
    private fun sleepWhileIdle() {
        synchronized(lock) {
            if (!wanted || !idleForLong()) return
            Log.i(TAG, "Nothing is playing: models cleared from memory")
            while (wanted && idleSince != null) lock.wait()
        }
    }

    /** Keeps the model open while karaoke is on. Music isn't delayed until the model is ready, so there's no long gap. */
    private fun work() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        while (true) {
            val problem = try {
                open().use { takeOutVocals(it) }
            } catch (e: Throwable) { // a missing library is an Error
                Log.e(TAG, "Couldn't take out the vocals", e)
                KaraokeStatus.NOT_AVAILABLE
            }
            synchronized(lock) {
                if (problem != null) {
                    wanted = false
                    stream.enabled = false
                    _state.update { it.copy(status = problem) }
                }
            }
            sleepWhileIdle()
            synchronized(lock) {
                if (!wanted) {
                    running = false
                    return
                }
            }
        }
    }

    /** Both models on the GPU, or else as much as this phone can do. */
    private fun open(): VoiceRemover {
        try {
            if (!onlyLead) return VoiceRemover(context, MdxHardware.GPU, backingToo = true).also { Log.i(TAG, "Both models on the GPU") }
        } catch (e: Throwable) {
            Log.w(TAG, "The GPU can't run both models", e)
        }
        return try {
            VoiceRemover(context, MdxHardware.GPU, backingToo = false).also { Log.i(TAG, "One model on the GPU") }
        } catch (e: Throwable) {
            Log.w(TAG, "The GPU can't run the model, trying the CPU", e)
            VoiceRemover(context, MdxHardware.CPU, backingToo = false)
        }
    }

    /** Returns when karaoke is turned off, nothing has played for long or it has to start again, or with the reason it can't go on. */
    private fun takeOutVocals(remover: VoiceRemover): KaraokeStatus? {
        val work = KaraokeStream.Work()
        // The first run is slower, so do it before the music depends on it.
        remover.remove(work)
        remover.forgetTimes()
        synchronized(lock) {
            if (!wanted) return null
            stream.enabled = true
            _state.update { it.copy(status = KaraokeStatus.ON, canRemoveBacking = remover.backingToo) }
        }
        while (isWanted() && !idleForLong()) {
            stream.removeVocals(remover, work, timeoutMs = 250)
            if (remover.tooSlow) {
                Log.w(TAG, "Too slow: ${remover.recentMs()} ms for each piece, with both models: ${remover.backingToo}")
                if (!remover.backingToo) return KaraokeStatus.TOO_SLOW
                onlyLead = true
                return null
            }
        }
        return null
    }
}

/**
 * Takes out the voices. With [backingToo], one model finds every voice and the other splits those into lead and backing
 * vocals. That also takes out the lead better than one model on the whole song: by about 1.5 dB on the MUSDB18 test songs.
 */
class VoiceRemover(context: Context, hardware: MdxHardware, val backingToo: Boolean) : VocalRemover, AutoCloseable {
    private val lead = MdxEngine(context, MdxModel.KARA_2, hardware)
    private val voices = try {
        if (backingToo) MdxEngine(context, MdxModel.KIM_VOCAL_2, hardware) else null
    } catch (e: Throwable) {
        lead.close()
        throw e
    }
    private val voicesLeft = FloatArray(Piece.LENGTH)
    private val voicesRight = FloatArray(Piece.LENGTH)
    private val recent = ArrayDeque<Long>()

    /** The last few pieces took longer than they play. */
    val tooSlow: Boolean get() = recent.size == RECENT && recentMs() > PIECE_MS

    fun recentMs() = recent.average().toLong()

    fun forgetTimes() = recent.clear()

    override fun remove(work: KaraokeStream.Work) {
        val start = System.nanoTime()
        if (voices != null) {
            voices.run(work.left, work.right, voicesLeft, voicesRight)
            lead.run(voicesLeft, voicesRight, work.karaokeLeft, work.karaokeRight) // the backing vocals
            for (i in work.left.indices) {
                work.musicLeft[i] = work.left[i] - voicesLeft[i]
                work.musicRight[i] = work.right[i] - voicesRight[i]
                work.karaokeLeft[i] += work.musicLeft[i]
                work.karaokeRight[i] += work.musicRight[i]
            }
        } else {
            lead.run(work.left, work.right, work.karaokeLeft, work.karaokeRight)
            work.karaokeLeft.copyInto(work.musicLeft)
            work.karaokeRight.copyInto(work.musicRight)
        }
        recent += (System.nanoTime() - start) / 1_000_000
        if (recent.size > RECENT) recent.removeFirst()
    }

    override fun close() {
        lead.close()
        voices?.close()
    }

    private companion object {
        const val RECENT = 4
        const val PIECE_MS = KaraokeStream.ADVANCE * 1000L / Piece.SAMPLE_RATE
    }
}
