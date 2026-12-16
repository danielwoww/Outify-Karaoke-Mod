package cc.tomko.outify.karaoke

import cc.tomko.outify.karaoke.DecoderEvent.END_OF_TRACK
import cc.tomko.outify.karaoke.DecoderEvent.LOADING
import cc.tomko.outify.karaoke.DecoderEvent.PAUSED
import cc.tomko.outify.karaoke.DecoderEvent.PLAYING
import cc.tomko.outify.karaoke.DecoderEvent.SEEKED
import cc.tomko.outify.karaoke.DecoderEvent.STOPPED
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaraokeStreamTest {
    private val a = "spotify:track:a"
    private val b = "spotify:track:b"
    private val rate = Piece.SAMPLE_RATE
    private val stream = KaraokeStream(maxWaitMs = 0).apply { enabled = true }
    private val work = KaraokeStream.Work()
    private val heard = mutableListOf<Short>()
    private val places = mutableListOf<KaraokeStream.Place>()

    /** Gives back what it gets, but only vouches for the middle, like the real one. */
    private val keeps = VocalRemover { w ->
        for (i in w.left.indices) {
            val sure = i in Piece.TRIM until Piece.LENGTH - Piece.TRIM
            for (out in listOf(w.karaokeLeft, w.musicLeft)) out[i] = if (sure) w.left[i] else 9f
            for (out in listOf(w.karaokeRight, w.musicRight)) out[i] = if (sure) w.right[i] else 9f
        }
    }

    /** Without lead vocal it's silent on the left, without any voice it's silent on the right too. */
    private val silences = VocalRemover { w ->
        w.karaokeLeft.fill(0f); w.karaokeRight.fill(0.5f); w.musicLeft.fill(0f); w.musicRight.fill(0f)
    }

    private fun music(seed: Int, frames: Int): ShortArray =
        Random(seed).let { random -> ShortArray(frames * 2) { random.nextInt(-20000, 20000).toShort() } }

    private fun offer(pcm: ShortArray) {
        var at = 0
        while (at < pcm.size) {
            val n = minOf(2048, pcm.size - at)
            val buffer = ByteBuffer.allocate(n * 2).order(ByteOrder.nativeOrder())
            for (i in 0 until n) buffer.putShort(pcm[at + i])
            stream.offer(buffer, n / 2)
            at += n
        }
    }

    /** Takes out vocals and plays until there's nothing to do. */
    private fun run(remover: VocalRemover = keeps, frames: Int = Int.MAX_VALUE) {
        val out = ByteBuffer.allocate(4096).order(ByteOrder.nativeOrder())
        val goal = if (frames == Int.MAX_VALUE) frames else heard.size / 2 + frames
        while (heard.size / 2 < goal) {
            val taken = stream.take(out, 0)
            if (taken == null) {
                if (stream.removeVocals(remover, work, 0)) continue else return
            }
            repeat(taken.frames * 2) { heard += out.getShort() }
            places += taken.place
            stream.written()
            if (taken.finished) return
        }
    }

    @Test
    fun `at full volume the music comes out as it went in, across tracks`() {
        val first = music(1, 9 * rate)
        val second = music(2, 8 * rate)
        stream.event(LOADING, a, 0)
        stream.event(PLAYING, a, 0)
        offer(first)
        run(frames = rate)
        stream.event(END_OF_TRACK, a, 0)
        stream.event(LOADING, b, 0)
        stream.event(PLAYING, b, 0)
        offer(second)
        run()
        stream.event(END_OF_TRACK, b, 0)
        stream.event(STOPPED, b, 0)
        assertTrue(stream.playingOut)
        run()
        assertFalse(stream.playingOut)
        assertFalse(stream.heard!!.preparing)
        assertArrayEquals(first + second, heard.toShortArray())
        // The title changes when the second track is heard, not when it's decoded.
        val change = places.indexOfFirst { it.uri == b }
        assertEquals(9000.0, places[change - 1].positionMs.toDouble(), 1.0)
        assertTrue(places[change].positionMs < 50)
        assertEquals(8000.0, places.last().positionMs.toDouble(), 1.0)
    }

    @Test
    fun `without vocals the cleaned version is heard, and the volume works at once`() {
        stream.vocals = 0f
        stream.event(PLAYING, a, 0)
        offer(music(1, 10 * rate))
        run(silences, frames = 2 * rate)
        assertTrue(heard.drop(rate).withIndex().all { (i, x) -> x.toInt() == if (i % 2 == 0) 0 else 16384 })
        stream.keepBacking = false
        run(silences, frames = rate)
        assertTrue(heard.drop(5 * rate).all { it == 0.toShort() })
        stream.vocals = 1f
        run(silences, frames = rate)
        assertArrayEquals(music(1, 10 * rate).copyOfRange(7 * rate, 8 * rate), heard.toShortArray().copyOfRange(7 * rate, 8 * rate))
    }

    @Test
    fun `a pause loses nothing`() {
        val song = music(1, 12 * rate)
        stream.event(PLAYING, a, 0)
        offer(song.copyOf(2 * 7 * rate))
        run(frames = rate)
        assertNull(stream.event(PAUSED, a, 7000))
        assertNull(stream.event(PLAYING, a, 7000))
        offer(song.copyOfRange(2 * 7 * rate, song.size))
        run()
        assertArrayEquals(song.copyOf(heard.size), heard.toShortArray())
        assertTrue(heard.size > 2 * 5 * rate)
    }

    @Test
    fun `a seek drops what was waiting and shows the new place`() {
        stream.event(PLAYING, a, 0)
        offer(music(1, 8 * rate))
        run(frames = rate)
        heard.clear()
        assertEquals(KaraokeStream.Place(a, 60_000, preparing = true), stream.event(SEEKED, a, 60_000))
        val there = music(2, 8 * rate)
        offer(there)
        run(frames = rate)
        assertArrayEquals(there.copyOf(heard.size), heard.toShortArray())
        assertEquals(61_000.0, places.last().positionMs.toDouble(), 50.0)
    }

    @Test
    fun `work on music that was dropped is dropped too`() {
        stream.event(PLAYING, a, 0)
        offer(music(1, 8 * rate))
        stream.removeVocals({ stream.event(SEEKED, a, 30_000) }, work, 0)
        assertNull(stream.take(ByteBuffer.allocate(4096), 0))
    }

    @Test
    fun `another track chosen by the user starts right away`() {
        stream.event(PLAYING, a, 0)
        offer(music(1, 8 * rate))
        run(frames = rate)
        assertEquals(KaraokeStream.Place(b, 0, preparing = true), stream.event(LOADING, b, 0))
        assertNull(stream.take(ByteBuffer.allocate(4096), 0))
    }

    @Test
    fun `next goes to the track that is already decoded, not past it`() {
        stream.event(PLAYING, a, 0)
        offer(music(1, 7 * rate))
        run(frames = rate)
        assertFalse(stream.decoderIsAhead)
        assertNull(stream.skipToNext())
        stream.event(END_OF_TRACK, a, 0)
        stream.event(PLAYING, b, 0)
        val second = music(2, 7 * rate)
        offer(second)
        assertTrue(stream.decoderIsAhead)
        heard.clear()
        assertEquals(b, stream.skipToNext()?.uri)
        run(frames = 2 * rate)
        assertArrayEquals(second.copyOf(heard.size), heard.toShortArray())
        assertFalse(stream.decoderIsAhead)
    }

    @Test
    fun `repeating one track plays its end and then its start`() {
        val song = music(1, 8 * rate)
        stream.event(PLAYING, a, 0)
        offer(song)
        run(frames = rate)
        stream.event(END_OF_TRACK, a, 0)
        stream.event(PLAYING, a, 0)
        offer(song)
        run(frames = 9 * rate)
        assertArrayEquals((song + song).copyOf(heard.size), heard.toShortArray())
        assertEquals(2000.0, places.last().positionMs.toDouble(), 50.0)
    }

    @Test
    fun `turned on in the middle of a track, and off again`() {
        stream.enabled = false
        assertFalse(stream.active)
        stream.event(PLAYING, a, 0)
        stream.passed(30 * rate)
        stream.enabled = true
        val song = music(1, 8 * rate)
        offer(song)
        run(frames = rate)
        assertEquals(31_000.0, places.last().positionMs.toDouble(), 50.0)
        stream.enabled = false
        assertTrue("what's waiting is still played", stream.active)
        run()
        assertArrayEquals(song, heard.toShortArray())
        assertFalse(stream.active)
    }

    @Test
    fun `the end of the last track doesn't wait until the music has almost run out`() {
        stream.event(PLAYING, a, 0)
        offer(music(1, 9 * rate))
        assertTrue(stream.removeVocals(keeps, work, 0))
        assertFalse("not a full piece, and more may follow", stream.removeVocals(keeps, work, 0))
        stream.event(END_OF_TRACK, a, 0)
        assertFalse("there's still enough to play while the next track loads", stream.removeVocals(keeps, work, 0))
        stream.event(STOPPED, a, 0)
        assertTrue("nothing follows", stream.removeVocals(keeps, work, 0))
        run()
        assertArrayEquals(music(1, 9 * rate), heard.toShortArray())
    }

    @Test
    fun `podcasts keep their voices`() {
        stream.vocals = 0f
        stream.event(PLAYING, "spotify:episode:x", 0)
        val talk = music(1, 2 * rate)
        offer(talk)
        run({ error("should be left alone") })
        assertEquals(talk.size, heard.size)
        assertArrayEquals(talk, heard.toShortArray())
    }

    @Test
    fun `the decoder is held back, but its thread is never blocked for long`() {
        val stream = KaraokeStream().apply { enabled = true }
        stream.event(PLAYING, a, 0)
        val buffer = ByteBuffer.allocate(KaraokeStream.LIMIT * 4).order(ByteOrder.nativeOrder())
        stream.offer(buffer, KaraokeStream.LIMIT)
        val start = System.nanoTime()
        stream.offer(buffer, 1024)
        assertTrue((System.nanoTime() - start) / 1_000_000 in 80..400)
        assertNotNull(stream.heard)
    }
}
