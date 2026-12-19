package cc.tomko.outify.auto

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the takeover needs from the app. Kept small so the logic can be tested
 * without librespot.
 */
interface TakeoverPort {
    /** Waits until the Connect runtime can take commands. */
    suspend fun awaitReady(timeout: Duration): Boolean

    /** True when this device owns Spotify playback. */
    fun isLocalActive(): Boolean

    fun isPlaying(): Boolean

    /**
     * Whether any Connect device holds a playback session (playing or paused).
     * A transfer only works when one does.
     */
    suspend fun anyDeviceActive(): Boolean

    /** Asks Spotify Connect to move the current session (track, position, queue) here. */
    suspend fun transfer(): Boolean

    /** Starts the last played context here, or liked songs. Used when nothing can be transferred. */
    suspend fun loadLast(): Boolean

    suspend fun awaitLocalActive(timeout: Duration): Boolean

    suspend fun play(): Boolean
}

sealed interface TakeoverResult {
    data object AlreadyActive : TakeoverResult
    data class TookOver(val retried: Boolean) : TakeoverResult

    /** Nothing was playing anywhere, so playback was started here. */
    data object StartedFresh : TakeoverResult
    data class Failed(val reason: String) : TakeoverResult

    /** Another takeover was already running; this request was dropped. */
    data object Busy : TakeoverResult
}

/**
 * Moves Spotify playback to this device, keeping what plays.
 *
 * Spotify (the official app) tends to claim the Connect session right after the
 * car connects, so after a successful transfer the runner waits [settleDelay] and
 * takes playback back once if it was lost. It never transfers more than twice per run.
 * [run]'s onPlaying hears about the takeover before that wait, so a caller can report
 * success as soon as music plays.
 */
class TakeoverRunner(
    private val port: TakeoverPort,
    private val readyTimeout: Duration = 20.seconds,
    private val activeTimeout: Duration = 8.seconds,
    private val settleDelay: Duration = 2_500.milliseconds,
) {
    private val mutex = Mutex()

    suspend fun run(
        play: Boolean = true,
        onPlaying: (TakeoverResult) -> Unit = {},
    ): TakeoverResult {
        if (!mutex.tryLock()) return TakeoverResult.Busy
        try {
            if (!port.awaitReady(readyTimeout)) return TakeoverResult.Failed("Connect is not ready")

            if (port.isLocalActive()) {
                if (play && !port.isPlaying()) port.play()
                return TakeoverResult.AlreadyActive
            }

            if (!port.anyDeviceActive()) {
                if (!port.loadLast() || !port.awaitLocalActive(activeTimeout)) {
                    return TakeoverResult.Failed("Could not start playback here")
                }
                return TakeoverResult.StartedFresh
            }

            var transfers = 0
            suspend fun transferAndWait(): Boolean {
                transfers++
                return port.transfer() && port.awaitLocalActive(activeTimeout)
            }

            if (!transferAndWait() && !transferAndWait()) {
                return TakeoverResult.Failed("Spotify did not hand playback over")
            }
            if (play && !port.isPlaying()) port.play()

            if (transfers == 1) {
                onPlaying(TakeoverResult.TookOver(retried = false))
                delay(settleDelay)
                if (!port.isLocalActive()) {
                    if (!transferAndWait()) {
                        return TakeoverResult.Failed("Spotify took playback back")
                    }
                    if (play && !port.isPlaying()) port.play()
                }
            }
            return TakeoverResult.TookOver(retried = transfers > 1)
        } finally {
            mutex.unlock()
        }
    }
}
