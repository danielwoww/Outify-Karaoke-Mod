package cc.tomko.outify.auto

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration

/** Scripted Connect: each transfer either makes this device active or not. */
private class FakePort(
    var ready: Boolean = true,
    var active: Boolean = false,
    var playing: Boolean = false,
    /** Result of each transfer in order; after the list runs out, transfers fail. */
    val transferOutcomes: MutableList<Boolean> = mutableListOf(true),
    /** Called after the first play, e.g. to let Spotify steal playback back. */
    var afterPlay: (FakePort) -> Unit = {},
    /** Whether another device holds a session that can be transferred. */
    var remoteSession: Boolean = true,
) : TakeoverPort {
    var transfers = 0
    var plays = 0
    var loads = 0

    override suspend fun awaitReady(timeout: Duration) = ready
    override fun isLocalActive() = active
    override fun isPlaying() = playing
    override suspend fun transfer(): Boolean {
        transfers++
        active = transferOutcomes.removeFirstOrNull() ?: false
        if (active) playing = false
        return true
    }

    override suspend fun anyDeviceActive() = remoteSession
    override suspend fun loadLast(): Boolean {
        loads++
        active = true
        playing = true
        return true
    }

    override suspend fun awaitLocalActive(timeout: Duration) = active
    override suspend fun play(): Boolean {
        plays++
        playing = true
        afterPlay(this)
        afterPlay = {}
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TakeoverRunnerTest {
    @Test
    fun `takes over with one transfer and starts playing`() = runTest {
        val port = FakePort()
        val result = TakeoverRunner(port).run()

        assertEquals(TakeoverResult.TookOver(retried = false), result)
        assertEquals(1, port.transfers)
        assertEquals(1, port.plays)
    }

    @Test
    fun `reports the takeover before the settle check runs`() = runTest {
        val port = FakePort()
        var reportedAt = -1L
        val result = TakeoverRunner(port).run { reportedAt = testScheduler.currentTime }

        assertEquals(0L, reportedAt)
        assertEquals(TakeoverResult.TookOver(retried = false), result)
        assertEquals(2_500L, testScheduler.currentTime)
    }

    @Test
    fun `takes playback back once when Spotify grabs it right after`() = runTest {
        val port = FakePort(
            transferOutcomes = mutableListOf(true, true),
            afterPlay = { it.active = false; it.playing = false },
        )
        val result = TakeoverRunner(port).run()

        assertEquals(TakeoverResult.TookOver(retried = true), result)
        assertEquals(2, port.transfers)
        assertTrue(port.active)
        assertTrue(port.playing)
    }

    @Test
    fun `retries a first transfer that does not activate this device`() = runTest {
        val port = FakePort(transferOutcomes = mutableListOf(false, true))
        val result = TakeoverRunner(port).run()

        assertEquals(TakeoverResult.TookOver(retried = true), result)
        assertEquals(2, port.transfers)
    }

    @Test
    fun `never transfers more than twice`() = runTest {
        val port = FakePort(transferOutcomes = mutableListOf(false, false, true))
        val result = TakeoverRunner(port).run()

        assertTrue(result is TakeoverResult.Failed)
        assertEquals(2, port.transfers)
        assertEquals(0, port.plays)
    }

    @Test
    fun `does not transfer when already active, only resumes`() = runTest {
        val port = FakePort(active = true)
        val result = TakeoverRunner(port).run()

        assertEquals(TakeoverResult.AlreadyActive, result)
        assertEquals(0, port.transfers)
        assertEquals(1, port.plays)
    }

    @Test
    fun `fails without touching playback when Connect is not ready`() = runTest {
        val port = FakePort(ready = false)
        val result = TakeoverRunner(port).run()

        assertTrue(result is TakeoverResult.Failed)
        assertEquals(0, port.transfers)
    }

    @Test
    fun `a second request while one runs is dropped`() = runTest {
        val port = FakePort()
        val runner = TakeoverRunner(port)
        val first = async { runner.run() }
        val second = async { runner.run() }
        advanceUntilIdle()

        assertEquals(TakeoverResult.TookOver(retried = false), first.await())
        assertEquals(TakeoverResult.Busy, second.await())
        assertEquals(1, port.transfers)
    }

    @Test
    fun `keeps what plays by transferring, never loading, when a session exists`() = runTest {
        val port = FakePort(remoteSession = true)
        TakeoverRunner(port).run()

        assertEquals(1, port.transfers)
        assertEquals(0, port.loads)
    }

    @Test
    fun `starts the last playback here when nothing plays anywhere`() = runTest {
        val port = FakePort(remoteSession = false)
        val result = TakeoverRunner(port).run()

        assertEquals(TakeoverResult.StartedFresh, result)
        assertEquals(0, port.transfers)
        assertEquals(1, port.loads)
        assertTrue(port.active)
    }
}
