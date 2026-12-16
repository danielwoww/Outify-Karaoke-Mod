package cc.tomko.outify.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import androidx.media3.common.util.UnstableApi
import cc.tomko.outify.karaoke.DecoderEvent
import cc.tomko.outify.karaoke.Piece
import cc.tomko.outify.karaoke.KaraokeStream
import cc.tomko.outify.playback.callbacks.PlayerEventCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

private const val TAG = "AudioEngine"
private const val BUFFER_FACTOR = 4

/**
 * Longest the PCM thread waits per frame for muted output to reopen before dropping it.
 * A frame is under 50 ms of audio, so a muted player advances at well below real time.
 */
private const val MUTED_PCM_WAIT_MS = 200L

/** How often the hang monitor looks at the in-flight write. */
private const val HANG_CHECK_INTERVAL_MS = 1_000L

/** Frames written at a time while karaoke is on: 23 ms. */
private const val KARAOKE_BLOCK = 1024
private const val KARAOKE_WAIT_MS = 250L
private const val KARAOKE_REPORT_MS = 1_000L

/** While karaoke is on, the decoder is ahead of what's heard. This tells what is heard. */
interface HeardCallback {
    fun onHeard(place: KaraokeStream.Place)

    /** The last of the music has been heard. */
    fun onFinished()
}

enum class PcmFormat {
    S16,
}

/**
 * Plays the received PCM audio using modern AudioAttributes/AudioFormat API.
 */
@UnstableApi
class AudioEngine(
    val context: Context,
    eventCallback: PlayerEventCallback,
    private val stateHolder: PlaybackStateHolder,
    private val karaoke: KaraokeStream,
    private val heardCallback: HeardCallback,
) {
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate = -1
    private var currentChannels = -1
    private var currentFormat: PcmFormat? = null

    @Volatile
    private var outputPaused = false

    private fun outputOpen(): Boolean =
        !outputPaused && stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay

    private val outputGate = OutputGate(::outputOpen)

    private val pcmBuffer = ByteBuffer.allocateDirect(4 * 8192)

    private val writeLock = ReentrantLock()

    private val writeWatchdog = AudioWriteWatchdog<AudioTrack>(
        position = { track ->
            try {
                track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            } catch (ignored: Exception) {
                null
            }
        },
        // pause() wakes the native wait inside a blocking write, so the write returns short.
        interrupt = { track ->
            try {
                track.pause()
            } catch (ignored: Exception) {
                // released or never initialized: nothing is blocked on it
            }
        },
    )

    /**
     * Watches the blocking AudioTrack.write from its own thread. It must not take [writeLock]:
     * [onPcmReady] holds it across the hung write, which is exactly what it has to break.
     */
    private val hangMonitor = Thread({
        while (true) {
            try {
                Thread.sleep(HANG_CHECK_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val stuckMs = writeWatchdog.check() ?: continue
            Log.w(
                TAG,
                "AudioTrack.write made no playback progress for $stuckMs ms, interrupting it"
            )
        }
    }, "AudioHangMonitor").apply { isDaemon = true }

    /** Frames written to the current track since it was made or flushed, to know how many are still to be heard. */
    private var framesWritten = 0L

    /** Plays what comes out of [karaoke], while there is anything. */
    private val karaokeWriter = Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ByteBuffer.allocateDirect(4 * KARAOKE_BLOCK).order(ByteOrder.nativeOrder())
        var reported: KaraokeStream.Place? = null
        var reportedAt = 0L
        var reportedEpoch = -1
        while (!Thread.currentThread().isInterrupted) {
            try {
                if (!outputGate.await(KARAOKE_WAIT_MS)) continue
                val taken = karaoke.take(buffer, KARAOKE_WAIT_MS)
                if (taken == null) {
                    // Nothing to play: the vocals of what's next are still being taken out.
                    if (reported?.preparing != true) karaoke.heard?.takeIf { it.preparing }?.let {
                        reported = it
                        show(it)
                    }
                    continue
                }
                val delayMs = try {
                    if (taken.finished) awaitSilence() else writeKaraoke(buffer, taken)
                } finally {
                    karaoke.written()
                }
                if (taken.finished) {
                    reported = null
                    show(taken.place.copy(preparing = false))
                    heardCallback.onFinished()
                    continue
                }
                if (delayMs == null) continue
                val now = System.nanoTime() / 1_000_000
                val last = reported
                if (last == null || last.preparing || reportedEpoch != taken.epoch || last.uri != taken.place.uri || now - reportedAt > KARAOKE_REPORT_MS) {
                    val place = taken.place.copy(
                        positionMs = (taken.place.positionMs - delayMs).coerceAtLeast(0),
                        preparing = false,
                    )
                    reported = place
                    reportedAt = now
                    reportedEpoch = taken.epoch
                    if (taken.epoch == karaoke.epoch) show(place)
                }
            } catch (_: InterruptedException) {
                return@Thread
            } catch (e: Exception) {
                Log.e(TAG, "Karaoke playback failed", e)
            }
        }
    }, "KaraokePlayback").apply { isDaemon = true }

    private var showsPreparing = false

    @Synchronized
    private fun show(place: KaraokeStream.Place) {
        showsPreparing = place.preparing
        heardCallback.onHeard(place)
    }

    /** Returns how long it takes until the end of [buffer] is heard, or null if it wasn't played. */
    private fun writeKaraoke(buffer: ByteBuffer, taken: KaraokeStream.Taken): Long? = writeLock.withLock {
        if (!outputOpen() || taken.epoch != karaoke.epoch) return null
        if (!ensureAudioTrack(Piece.SAMPLE_RATE, 2, PcmFormat.S16)) return null
        val track = audioTrack ?: return null
        if (!writeToTrack(buffer, buffer.limit(), track)) return null
        waitingMs(track)
    }

    private fun waitingMs(track: AudioTrack): Long {
        val heard = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        return ((framesWritten - heard) * 1000 / currentSampleRate).coerceIn(0, 1000)
    }

    /** Waits until the last of the music has left the speaker. */
    private fun awaitSilence(): Long {
        val left = writeLock.withLock { audioTrack?.let(::waitingMs) } ?: 0
        Thread.sleep(left)
        return 0
    }

    init {
        // Registers this class as the PCM callback.
        // Rust stores the GlobalRef and calls the onPcm method
        registerPcmCallback(this, pcmBuffer)

        // Registers callbacks to handle librespot events
        registerPlayerEventListener(eventCallback)

        hangMonitor.start()
        karaokeWriter.start()
    }

    private fun ensureAudioTrack(sampleRate: Int, channels: Int, format: PcmFormat): Boolean {
        writeLock.withLock {
            val existing = audioTrack
            if (existing != null
                && sampleRate == currentSampleRate
                && channels == currentChannels
                && format == currentFormat
                && existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                if (existing.playState != AudioTrack.PLAYSTATE_PLAYING) existing.play()
                return true
            }

            // Otherwise recreate
            releaseAudioTrack()

            val channelMask = when (channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> {
                    // fallback to stereo for unknown channel counts
                    Log.w(TAG, "Unsupported channel count $channels, falling back to stereo")
                    AudioFormat.CHANNEL_OUT_STEREO
                }
            }

            val encoding = when (format) {
                PcmFormat.S16 -> AudioFormat.ENCODING_PCM_16BIT
            }

            val minBufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
            if (minBufferSize <= 0) {
                Log.e(TAG, "Invalid min buffer size: $minBufferSize")
                return false
            }

            val bytesPerSample = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_8BIT -> 1
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                else -> 2
            }
            val frameSize = bytesPerSample * max(1, channels)
            // A few times the minimum, so a busy phone doesn't underrun. Pause and seek flush the
            // track, so the extra size doesn't add control latency.
            val bufferSize = max(minBufferSize, frameSize * 1024) * BUFFER_FACTOR

            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val formatBuilder = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(encoding)
                    .setChannelMask(channelMask)
                    .build()

                val newTrack = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(formatBuilder)
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                if (newTrack.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "Failed to initialize AudioTrack: state=${newTrack.state}")
                    newTrack.release()
                    return false
                }

                newTrack.play()

                audioTrack = newTrack
                framesWritten = 0
                currentSampleRate = sampleRate
                currentChannels = channels
                currentFormat = format

                Log.d(
                    TAG,
                    "AudioTrack created: sampleRate=$sampleRate, channels=$channels, encoding=$encoding, buffer=$bufferSize"
                )
                return true
            } catch (t: Throwable) {
                Log.e(TAG, "Exception while creating AudioTrack", t)
                return false
            }
        }
    }

    fun releaseAudioTrack() {
        writeLock.withLock {
            val t = audioTrack ?: return
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                        // ignore - may happen if already stopped
                    }
                } else if (t.playState == AudioTrack.PLAYSTATE_PAUSED) {
                    try {
                        t.stop()
                    } catch (ignored: IllegalStateException) {
                    }
                }
            } catch (ignored: Exception) {
            } finally {
                try {
                    t.release()
                } catch (ignored: Exception) {
                }
                audioTrack = null
                currentSampleRate = -1
                currentChannels = -1
                currentFormat = null
            }
        }
    }

    /**
     * Releases native resources — frees JNI GlobalRefs for PCM callback
     * and player event listener.
     */
    fun releaseNative() {
        hangMonitor.interrupt()
        karaokeWriter.interrupt()
        unregisterPcmCallback()
        unregisterPlayerEventListener()
    }

    fun pause() {
        outputPaused = true
        // Do not wait for writeLock before pausing: a blocking write may hold it.
        // AudioTrack.pause() interrupts that write so teardown cannot deadlock.
        try {
            audioTrack?.pause()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause() failed", e)
        }
        writeLock.withLock {
            audioTrack?.let {
                try {
                    it.pause()
                    it.flush()
                    framesWritten = 0
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "pause() failed", e)
                }
            }
        }
    }

    fun resume() {
        // Start the track on the next PCM frame, never from a stale status alone.
        if (stateHolder.localPlaybackAllowed && stateHolder.playbackIntent.canPlay) outputPaused =
            false
        outputGate.signal()
    }

    fun setVolume(volume: Float) {
        audioTrack?.setVolume(
            volume.coerceIn(0.0f, AudioTrack.getMaxVolume())
        )
    }

    fun flush() {
        writeLock.withLock {
            audioTrack?.let {
                try {
                    it.flush()
                    framesWritten = 0
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "flush() failed", e)
                }
            }
        }
    }

    /**
     * Marks this class as the one to receive onPcm data
     */
    private external fun registerPcmCallback(callbackPtr: AudioEngine?, buffer: ByteBuffer)

    /**
     * Called from rust, in order with [onPcmReady]: the decoder did this before the audio that comes next. Not used for
     * the pause button and such, those go through [PlayerEventCallback].
     */
    fun onStreamEvent(event: Int, uri: String, positionMs: Long) {
        val kind = DecoderEvent.entries.getOrNull(event) ?: return
        val place = karaoke.event(kind, uri, positionMs) ?: return
        dropWaiting()
        show(place)
    }

    /** Goes to the next track if the decoder is already there. Returns false if the player has to do it. */
    fun skipInKaraoke(): Boolean {
        val place = karaoke.skipToNext() ?: return false
        dropWaiting()
        show(place)
        return true
    }

    /** Silences what the speaker still has, so a seek or skip is heard at once. */
    private fun dropWaiting() {
        try {
            audioTrack?.pause() // also ends a write that's waiting
        } catch (e: IllegalStateException) {
            Log.w(TAG, "pause() failed", e)
        }
        flush()
    }

    /**
     * Called from rust trampoline when the PCMBuffer is filled with PCM.
     */
    fun onPcmReady(size: Int, sampleRate: Int, channels: Int) {
        // Hold instead of dropping while muted (see OutputGate); never wait under writeLock,
        // which pause() needs.
        val frames = size / 4
        if (karaoke.active) {
            // Also while paused: the decoder is about to stop, and this is part of what's played after.
            if (stateHolder.localPlaybackAllowed) {
                pcmBuffer.order(ByteOrder.nativeOrder())
                karaoke.offer(pcmBuffer, frames)
            } else {
                karaoke.clear()
                outputGate.await(MUTED_PCM_WAIT_MS)
                karaoke.passed(frames)
            }
            return
        }
        karaoke.passed(frames)
        if (!outputGate.await(MUTED_PCM_WAIT_MS)) return
        writeLock.withLock {
            if (!outputOpen()) return
            pcmBuffer.order(ByteOrder.nativeOrder())

            if (!ensureAudioTrack(sampleRate, channels, PcmFormat.S16)) {
                Log.w(TAG, "ensureAudioTrack failed - dropping frame")
                return
            }

            val cap = pcmBuffer.capacity()
            if (size > cap) {
                Log.w(TAG, "pcm size $size > buffer capacity $cap; dropping frame")
                return
            }

            pcmBuffer.position(0)
            pcmBuffer.limit(size)

            try {
                val track = audioTrack ?: run {
                    Log.w(TAG, "audioTrack is null in onPcmReady")
                    return
                }

                writeToTrack(pcmBuffer, size, track)
                // Karaoke was turned off before its first music was ready.
                if (showsPreparing) karaoke.decoderPlace()?.let(::show)
            } catch (ise: IllegalStateException) {
                Log.e(TAG, "AudioTrack write failed", ise)
            } finally {
                pcmBuffer.position(0)
                pcmBuffer.limit(pcmBuffer.capacity())
            }
        }
    }

    /**
     * Writes to [track] under [writeLock]. Returns false when the write hung and was interrupted
     * by the hang monitor: the track is then released (rest of this buffer dropped) and the next
     * PCM frame recreates it through [ensureAudioTrack].
     */
    private fun writeToTrack(buffer: ByteBuffer, size: Int, track: AudioTrack): Boolean {
        writeWatchdog.beginWrite(track)
        var hung = false
        val written = try {
            track.write(buffer, size, AudioTrack.WRITE_BLOCKING)
        } finally {
            hung = writeWatchdog.endWrite(track)
        }
        if (hung) {
            Log.w(
                TAG,
                "AudioTrack.write hung without playback progress ($written / $size bytes), rebuilding the track"
            )
            releaseAudioTrack()
            return false
        }
        if (written < 0) {
            Log.e(TAG, "AudioTrack.write returned error: $written")
        } else {
            framesWritten += written / (2 * currentChannels)
        }
        if (written in 0 until size) {
            Log.w(TAG, "AudioTrack wrote $written / $size bytes (partial write)")
        }
        return true
    }

    /**
     * Registers PlayerEvent listener to FFI.
     * FFI stores the GlobalRef of the callback
     */
    external fun registerPlayerEventListener(callback: PlayerEventCallback);

    /**
     * Unregisters the PCM callback, freeing its JNI GlobalRef
     */
    private external fun unregisterPcmCallback()

    /**
     * Unregisters the player event listener, freeing its JNI GlobalRef
     */
    private external fun unregisterPlayerEventListener()
}
