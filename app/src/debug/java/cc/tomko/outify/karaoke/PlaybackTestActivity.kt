package cc.tomko.outify.karaoke

import android.media.AudioTrack
import android.os.Bundle
import android.os.Debug
import android.util.Log
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.AudioEngine
import cc.tomko.outify.playback.HeardCallback
import cc.tomko.outify.playback.PlaybackStateHolder
import cc.tomko.outify.playback.callbacks.PlayerEventCallback
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking

private const val TAG = "KaraokePlayTest"

/**
 * Debug builds only: karaoke through the real audio engine, model and speaker, without Spotify. A pretend decoder does
 * what librespot does, and the log tells what's heard and when:
 * adb shell am start -n io.github.danielwoww.outify.karaoke/cc.tomko.outify.karaoke.PlaybackTestActivity
 */
@OptIn(UnstableApi::class)
class PlaybackTestActivity : ComponentActivity() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Parts {
        fun settings(): SettingsRepository
    }

    private val start = System.nanoTime()
    private fun log(text: String) {
        Log.i(TAG, "%6d %s".format((System.nanoTime() - start) / 1_000_000, text))
    }

    /** Commands for the decoder's thread, like librespot's. */
    private val commands = LinkedBlockingQueue<() -> Unit>()
    private var uri = ""
    private var frame = 0L
    private var length = 0L
    private var playing = false
    private var stopped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(TextView(this).apply { text = "Karaoke playback test: see the log"; setPadding(60, 200, 60, 60) })
        thread(name = "PlaybackTest") { test() }
    }

    private fun test() {
        // Its own controller: the app's own player uses the other one, and takes music from it.
        val holder = PlaybackStateHolder().apply { setActiveDevice(true) }
        runBlocking { holder.setPlaying(true) }
        val karaoke = KaraokeController(
            applicationContext, EntryPointAccessors.fromApplication(applicationContext, Parts::class.java).settings(), holder,
        ).apply { keepReadyMs = 6_000 }
        val engine = AudioEngine(applicationContext, NoEvents, holder, karaoke.stream, object : HeardCallback {
            override fun onHeard(place: KaraokeStream.Place) =
                log("heard ${place.uri.takeLast(1)} ${place.positionMs} ${if (place.preparing) "PREPARING" else ""} (decoder ${uri.takeLast(1)} ${frame * 1000 / 44100})")
            override fun onFinished() = log("FINISHED")
        })
        val buffer = AudioEngine::class.java.getDeclaredField("pcmBuffer").apply { isAccessible = true }.get(engine) as ByteBuffer
        val trackField = AudioEngine::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
        fun underruns() = (trackField.get(engine) as AudioTrack?)?.underrunCount
        val decoder = thread(name = "PretendDecoder") { decode(engine, buffer) }
        fun pause(seconds: Double) = Thread.sleep((seconds * 1000).toLong())
        fun step(name: String) = log("--- $name (underruns ${underruns()})")

        karaoke.setStrength(1f)
        step("play A, karaoke off")
        commands += { load(engine, "spotify:track:A", 0) }
        pause(3.0)
        step("karaoke on")
        karaoke.setEnabled(true)
        pause(20.0)
        log("status ${karaoke.state.value.status}")
        step("seek to 60 s")
        commands += { frame = 60L * 44100; engine.onStreamEvent(DecoderEvent.SEEKED.ordinal, uri, 60_000) }
        pause(15.0)
        step("pause")
        holder.playbackIntent.pauseByUser()
        engine.pause()
        commands += { playing = false; engine.onStreamEvent(DecoderEvent.PAUSED.ordinal, uri, frame * 1000 / 44100) }
        runBlocking { holder.setPlaying(false) }
        pause(3.0)
        step("after 3 s: ${memory()}")
        pause(7.0)
        step("after 10 s: ${memory()}")
        step("resume")
        holder.playbackIntent.playByUser()
        runBlocking { holder.setPlaying(true) }
        engine.resume()
        commands += { engine.onStreamEvent(DecoderEvent.PLAYING.ordinal, uri, frame * 1000 / 44100); playing = true }
        pause(23.0) // A ends at 100 s, then B follows by itself
        step("seek to 10 s before the end of B, wait until the decoder is past it, next")
        commands += { frame = 60L * 44100; engine.onStreamEvent(DecoderEvent.SEEKED.ordinal, uri, 60_000) }
        pause(4.0)
        step("next: skipped here=${if (karaoke.stream.decoderIsAhead) engine.skipInKaraoke() else null}")
        pause(8.0)
        step("karaoke off")
        karaoke.setEnabled(false)
        pause(14.0)
        log("still delayed: ${karaoke.stream.active}")
        step("karaoke on, to the end")
        karaoke.setEnabled(true)
        pause(50.0)
        step("end")
        karaoke.setEnabled(false)
        stopped = true
        decoder.join()
        engine.pause()
        engine.releaseAudioTrack()
        log("DONE")
    }

    private fun memory(): String {
        val info = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        return "${info.totalPss / 1024} MB, graphics ${info.getMemoryStat("summary.graphics").toInt() / 1024} MB"
    }

    private fun load(engine: AudioEngine, track: String, at: Long) {
        uri = track
        frame = at
        length = 100L * 44100
        engine.onStreamEvent(DecoderEvent.LOADING.ordinal, uri, 0)
        engine.onStreamEvent(DecoderEvent.PLAYING.ordinal, uri, 0)
        playing = true
    }

    private fun decode(engine: AudioEngine, buffer: ByteBuffer) {
        while (!stopped) {
            while (true) commands.poll()?.invoke() ?: break
            if (!playing) {
                Thread.sleep(5)
                continue
            }
            buffer.order(ByteOrder.nativeOrder())
            for (i in 0 until 1024) {
                val t = (frame + i) / 44100.0
                // Two chords that take turns, an octave higher in B, hardly audible.
                val base = (if (uri.endsWith("B")) 440.0 else 220.0) * if ((t / 2).toInt() % 2 == 0) 1.0 else 1.5
                val x = (sin(2 * PI * base * t) + sin(2 * PI * base * 1.25 * t) + sin(2 * PI * base * 1.5 * t)) * 30
                buffer.putShort(i * 4, x.toInt().toShort())
                buffer.putShort(i * 4 + 2, x.toInt().toShort())
            }
            frame += 1024
            engine.onPcmReady(4096, 44100, 2)
            if (frame >= length) {
                engine.onStreamEvent(DecoderEvent.END_OF_TRACK.ordinal, uri, 0)
                log("decoder finished ${uri.takeLast(1)}")
                val next = mapOf("A" to "B", "B" to "C")[uri.takeLast(1)]
                if (next != null) load(engine, "spotify:track:$next", 0).also { length = 70L * 44100 }
                else {
                    engine.onStreamEvent(DecoderEvent.STOPPED.ordinal, uri, 0)
                    playing = false
                }
            }
        }
    }

    private object NoEvents : PlayerEventCallback {
        override fun onTrackChange(spotify_uri: String, json: String) = Unit
        override fun onPositionUpdate(spotify_uri: String, position_ms: Long, json: String) = Unit
        override fun onPlayingStatus(playing: Boolean) = Unit
        override fun onShuffleChanged(shuffle: Boolean) = Unit
        override fun onRepeatChanged(context: Boolean, track: Boolean) = Unit
    }
}
