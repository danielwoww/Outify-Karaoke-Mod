package cc.tomko.outify.karaoke

import java.nio.ByteBuffer
import kotlin.math.abs

/** What the decoder did, in the exact order it happened between the audio. The numbers are those of playback.rs. */
enum class DecoderEvent { LOADING, PLAYING, PAUSED, SEEKED, END_OF_TRACK, STOPPED, POSITION }

/** Takes the voices out of the song in [KaraokeStream.Work], one [Piece.LENGTH] of stereo audio. */
fun interface VocalRemover {
    fun remove(work: KaraokeStream.Work)
}

/**
 * The music between the decoder and the speaker while karaoke is on.
 *
 * The decoder runs up to [limit] frames ahead. Meanwhile the lead vocal is taken out, piece by piece. The song, the
 * version without lead vocal and the one without any voice are all kept until they're played, and mixed only then, so
 * the voices' volume changes at once. Where in which track the music is, is remembered along with it: that's how the lyrics, the progress bar and the
 * title can follow what's heard instead of the decoder, which is already further on, or in the next track.
 *
 * Used by three threads: the decoder's ([event], [offer]), the one that takes out vocals ([removeVocals]) and the one
 * that plays ([take]). A frame is one sample of both channels.
 */
class KaraokeStream(private val limit: Int = LIMIT, private val maxWaitMs: Long = 100) {
    /** Where the music is. [track]: a track starts here, instead of a jump in the same one. */
    private class Marker(val at: Long, val uri: String, val positionMs: Long, val track: Boolean)

    /** A place to show. [preparing]: the music there can't be heard yet. */
    data class Place(val uri: String, val positionMs: Long, val preparing: Boolean)

    /** [frames] of music, and the place right after them. [finished]: that was the last, nothing more is coming. */
    class Taken(val frames: Int, val place: Place, val epoch: Int, val finished: Boolean = false)

    private val lock = Object()

    // Rings, indexed by frame number since the last reset. Made when karaoke is first used.
    private var songLeft = FloatArray(0)
    private var songRight = FloatArray(0)
    private var karaokeLeft = FloatArray(0)
    private var karaokeRight = FloatArray(0)
    private var musicLeft = FloatArray(0)
    private var musicRight = FloatArray(0)

    /** Frames heard, frames whose vocals are out, and frames decoded, in that order. */
    private var played = 0L
    private var done = 0L
    private var decoded = 0L

    /** The first is the one being heard. */
    private val markers = ArrayDeque<Marker>()

    /** The start of the next piece as the last one heard it, to blend the two. */
    private var fade: Array<FloatArray>? = null

    /** Goes up whenever [done] is moved by something else than [removeVocals], so a piece it's working on is outdated. */
    private var pieces = 0

    /** Goes up whenever music that was waiting is thrown away. */
    @Volatile
    var epoch = 0
        private set

    private var decoderUri: String? = null
    private var decoderFrames = 0L // since the start of the track
    private var trackEnded = false
    private var over = false // the last track ended and nothing follows
    private var writing = false
    private var finishedReported = false
    private var gain = 1f
    private var backingGain = 1f

    /** The volume of the voices that are taken out, 0 to 1. At 1 the song is exactly as it was. */
    @Volatile
    var vocals = 1f

    /** Whether the backing vocals stay when the lead vocal is taken out. */
    @Volatile
    var keepBacking = true

    /** Whether to take out vocals. Music already waiting is still played after it's turned off, and then there's no delay. */
    var enabled = false
        set(value) = synchronized(lock) {
            field = value
            if (value && songLeft.isEmpty()) {
                songLeft = FloatArray(RING)
                songRight = FloatArray(RING)
                karaokeLeft = FloatArray(RING)
                karaokeRight = FloatArray(RING)
                musicLeft = FloatArray(RING)
                musicRight = FloatArray(RING)
            }
            if (!value) passThrough()
            lock.notifyAll()
        }
        get() = synchronized(lock) { field }

    /** Whether music goes through here. If not, the decoder's audio has to be played directly, and told to [passed]. */
    val active: Boolean
        get() = synchronized(lock) { enabled || decoded > played || writing }

    /** The last track has ended, and its end is still to be heard. */
    val playingOut: Boolean
        get() = synchronized(lock) { over && !finishedReported && songLeft.isNotEmpty() && (decoded > played || writing) }

    /** Whether the decoder has finished the track that's being heard. */
    val decoderIsAhead: Boolean
        get() = synchronized(lock) { active && (trackEnded || markers.drop(1).any { it.track }) }

    /** The place being heard, or null if nothing is here. */
    val heard: Place?
        get() = synchronized(lock) { markers.firstOrNull()?.takeIf { active }?.let { place(it) } }

    /** Where the decoder is, for when it's played directly. */
    fun decoderPlace(): Place? = synchronized(lock) { decoderUri?.let { Place(it, ms(decoderFrames), preparing = false) } }

    /**
     * The decoder did [event], at [positionMs] of [uri]. Returns the place to show if the music queued was thrown away.
     */
    fun event(event: DecoderEvent, uri: String, positionMs: Long): Place? = synchronized(lock) {
        val continues = uri == decoderUri && abs(positionMs - ms(decoderFrames)) <= SAME_PLACE_MS
        val next = trackEnded && !over // this follows the last track by itself, so that one is played to its end
        when (event) {
            DecoderEvent.LOADING -> if (!next) return restart(uri, positionMs)
            DecoderEvent.PLAYING, DecoderEvent.PAUSED -> {
                if (continues && !trackEnded) return null
                if (!next) return restart(uri, positionMs)
                mark(uri, positionMs, track = true)
                // Paused at the start of a list that has ended: nothing more is coming.
                over = event == DecoderEvent.PAUSED
                trackEnded = over
            }

            DecoderEvent.SEEKED -> return restart(uri, positionMs)
            DecoderEvent.END_OF_TRACK -> trackEnded = true
            DecoderEvent.STOPPED -> if (trackEnded) over = true else restart(uri, positionMs)
            DecoderEvent.POSITION -> if (uri == decoderUri && !continues) mark(uri, positionMs, track = false)
        }
        lock.notifyAll()
        null
    }

    /** The decoder's audio was played directly: [frames] of it. */
    fun passed(frames: Int) = synchronized(lock) { decoderFrames += frames }

    /**
     * Queues 16-bit stereo audio from the decoder. Waits for room, because nothing else keeps the decoder from racing
     * through the song, but never long: its thread also handles pause and seek. After that the audio is queued anyway.
     */
    fun offer(pcm: ByteBuffer, frames: Int) = synchronized(lock) {
        if (songLeft.isEmpty()) return
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000
        val before = epoch
        while (decoded - played >= (if (enabled) limit else DRAIN) && epoch == before) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            lock.wait(left)
        }
        if (markers.isEmpty()) mark(decoderUri.orEmpty(), ms(decoderFrames), track = true)
        if (decoded + frames - minOf(played, done - Piece.TRIM) > RING) {
            // Nothing has been played for a long time. Drop this, and note that the music jumps here.
            decoderFrames += frames
            mark(decoderUri.orEmpty(), ms(decoderFrames), track = false)
            return
        }
        for (i in 0 until frames) {
            val at = ((decoded + i) and MASK).toInt()
            songLeft[at] = pcm.getShort(4 * i) / 32768f
            songRight[at] = pcm.getShort(4 * i + 2) / 32768f
        }
        decoded += frames
        decoderFrames += frames
        finishedReported = false
        if (!enabled) passThrough()
        lock.notifyAll()
    }

    /**
     * Takes the vocals out of the next piece with [remover], once there's enough music for it. Returns false if there
     * wasn't within [timeoutMs].
     */
    fun removeVocals(remover: VocalRemover, work: Work, timeoutMs: Long): Boolean {
        val from: Long
        val until: Long
        val full: Boolean
        val piece: Int
        synchronized(lock) {
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            while (!ready()) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) return false
                lock.wait(left)
            }
            if (!isMusic(uriAt(done))) {
                passThrough(upTo = markers.firstOrNull { it.at > done && isMusic(it.uri) }?.at ?: decoded)
                return true
            }
            from = done - Piece.TRIM
            full = decoded >= from + Piece.LENGTH
            until = if (full) from + Piece.LENGTH - Piece.TRIM - FADE else decoded
            piece = pieces
            for (i in 0 until Piece.LENGTH) {
                val frame = from + i
                val at = (frame and MASK).toInt()
                val known = frame in 0 until decoded
                work.left[i] = if (known) songLeft[at] else 0f
                work.right[i] = if (known) songRight[at] else 0f
            }
        }
        remover.remove(work)
        synchronized(lock) {
            if (pieces != piece) return true
            val results = arrayOf(work.karaokeLeft, work.karaokeRight, work.musicLeft, work.musicRight)
            val rings = arrayOf(karaokeLeft, karaokeRight, musicLeft, musicRight)
            val end = (until - from).toInt()
            for ((c, result) in results.withIndex()) {
                val before = fade?.get(c)
                for (frame in done until until) {
                    val n = (frame - done).toInt()
                    var x = result[(frame - from).toInt()]
                    if (before != null && n < FADE) x = before[n] + (x - before[n]) * ((n + 0.5f) / FADE)
                    rings[c][(frame and MASK).toInt()] = x
                }
            }
            fade = if (full) Array(results.size) { results[it].copyOfRange(end, end + FADE) } else null
            done = until
            lock.notifyAll()
        }
        return true
    }

    /**
     * Fills [out] (16-bit stereo) with the next music to play, never across the start of a track. Returns null if there
     * was none within [timeoutMs]. Call [written] when it has been handed to the speaker.
     */
    fun take(out: ByteBuffer, timeoutMs: Long): Taken? = synchronized(lock) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (done == played) {
            if (over && decoded == played && !finishedReported && markers.isNotEmpty()) {
                finishedReported = true
                while (markers.size > 1) markers.removeFirst()
                return Taken(0, place(markers.first()), epoch, finished = true)
            }
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            lock.wait(left)
        }
        while (markers.size > 1 && markers[1].at <= played) markers.removeFirst()
        var frames = minOf(done - played, (out.capacity() / 4).toLong())
        markers.getOrNull(1)?.let { frames = minOf(frames, it.at - played) }
        val target = vocals.coerceIn(0f, 1f)
        val backing = if (keepBacking) 1f else 0f
        out.clear()
        for (i in 0 until frames.toInt()) {
            // Moves to a new volume in about 20 ms, so it doesn't click.
            gain = towards(target, gain)
            backingGain = towards(backing, backingGain)
            val at = ((played + i) and MASK).toInt()
            out.putShort(sample(songLeft[at], karaokeLeft[at], musicLeft[at]))
            out.putShort(sample(songRight[at], karaokeRight[at], musicRight[at]))
        }
        out.flip()
        played += frames
        writing = true
        lock.notifyAll()
        Taken(frames.toInt(), place(markers.first()), epoch)
    }

    fun written() = synchronized(lock) {
        writing = false
        lock.notifyAll()
    }

    /**
     * Goes to the next track if the decoder has already finished this one. Then the player itself must not skip too.
     * Returns the place to show, or null if the player has to do it.
     */
    fun skipToNext(): Place? = synchronized(lock) {
        if (!decoderIsAhead || over) return null
        val next = markers.drop(1).firstOrNull { it.track }
        played = next?.at ?: decoded
        while (markers.size > 1 && markers[1].at <= played) markers.removeFirst()
        if (done < played) done = played
        fade = null
        pieces++
        epoch++
        lock.notifyAll()
        place(markers.first()).copy(preparing = done == played)
    }

    /** Throws everything away, because the music moved to another device. */
    fun clear() = synchronized(lock) {
        drop()
        lock.notifyAll()
    }

    private fun towards(target: Float, now: Float) =
        if (abs(target - now) <= GAIN_STEP) target else now + if (target > now) GAIN_STEP else -GAIN_STEP

    private fun sample(song: Float, karaoke: Float, music: Float): Short {
        // Not just the formula: at full volume the song has to come out exactly as it was.
        val without = if (backingGain == 1f) karaoke else music + (karaoke - music) * backingGain
        val mixed = if (gain == 1f) song else without + (song - without) * gain
        return Math.round(mixed * 32768f).coerceIn(-32768, 32767).toShort()
    }

    /**
     * Whether there's a piece to take vocals out of. The end of a track isn't a full piece. It waits for the next track to
     * fill it up, but only while there's enough other music to play: a slow phone needs seconds for a piece.
     */
    private fun ready(): Boolean {
        if (!enabled || decoded == done) return false
        if (!isMusic(uriAt(done))) return true
        return decoded >= done - Piece.TRIM + Piece.LENGTH || over || (trackEnded && done - played < LOW)
    }

    /** Leaves the vocals in, from [done] on. */
    private fun passThrough(upTo: Long = decoded) {
        for (frame in done until upTo) {
            val at = (frame and MASK).toInt()
            karaokeLeft[at] = songLeft[at]
            karaokeRight[at] = songRight[at]
            musicLeft[at] = songLeft[at]
            musicRight[at] = songRight[at]
        }
        if (upTo > done) {
            fade = null
            pieces++
        }
        done = upTo
        lock.notifyAll()
    }

    private fun uriAt(frame: Long) = markers.lastOrNull { it.at <= frame }?.uri.orEmpty()

    /** In a podcast the voice is all there is, so it's left alone. */
    private fun isMusic(uri: String) = !uri.startsWith("spotify:episode:")

    private fun mark(uri: String, positionMs: Long, track: Boolean) {
        decoderUri = uri
        decoderFrames = positionMs * Piece.SAMPLE_RATE / 1000
        if (songLeft.isEmpty() || !active) return
        markers += Marker(decoded, uri, positionMs, track)
    }

    private fun restart(uri: String, positionMs: Long): Place? {
        val shown = active
        drop()
        mark(uri, positionMs, track = true)
        lock.notifyAll()
        return if (shown) Place(uri, positionMs, preparing = enabled) else null
    }

    private fun drop() {
        played = 0
        done = 0
        decoded = 0
        markers.clear()
        fade = null
        trackEnded = false
        over = false
        finishedReported = false
        pieces++
        epoch++
    }

    private fun place(marker: Marker) =
        Place(marker.uri, marker.positionMs + ms(maxOf(0, played - marker.at)), preparing = done == played && !finishedReported)

    private fun ms(frames: Long) = frames * 1000 / Piece.SAMPLE_RATE

    /** One piece of the song, and what's left of it without the lead vocal and without any voice. Used again and again. */
    class Work {
        val left = FloatArray(Piece.LENGTH)
        val right = FloatArray(Piece.LENGTH)
        val karaokeLeft = FloatArray(Piece.LENGTH)
        val karaokeRight = FloatArray(Piece.LENGTH)
        val musicLeft = FloatArray(Piece.LENGTH)
        val musicRight = FloatArray(Piece.LENGTH)
    }

    companion object {
        /** One piece has to fit (6 s), and enough music to play while the next one is worked on. */
        const val LIMIT = 12 * Piece.SAMPLE_RATE

        /** Frames two pieces share, to go from one to the other without a click. */
        const val FADE = 2048

        /** How much music each piece adds. */
        const val ADVANCE = Piece.STEP - FADE

        private const val RING = 1 shl 20 // 24 seconds
        private const val MASK = (RING - 1).toLong()
        private const val DRAIN = Piece.SAMPLE_RATE / 10
        private const val LOW = 5 * Piece.SAMPLE_RATE
        private const val SAME_PLACE_MS = 250L
        private const val GAIN_STEP = 1f / 1000
    }
}
