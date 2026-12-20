package cc.tomko.outify.auto

import android.os.Bundle
import android.util.Log
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionCommands
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import cc.tomko.outify.core.SpClient
import cc.tomko.outify.core.connect.NativeConnectDevicesClient
import cc.tomko.outify.core.model.OutifyUri
import cc.tomko.outify.core.spirc.SpircWrapper
import cc.tomko.outify.core.home.NativeHomeFeedClient
import cc.tomko.outify.data.repository.CollectionSessionState
import cc.tomko.outify.data.repository.SettingsRepository
import cc.tomko.outify.playback.PlaybackStateHolder
import cc.tomko.outify.playback.model.PlaybackOwner
import cc.tomko.outify.playback.model.PlaybackState
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import cc.tomko.outify.core.model.getCover
import cc.tomko.outify.data.metadata.Metadata
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Commands for Outify Switch, the separate Android Auto app that switches
 * Spotify playback between Connect devices. That app binds this app's media
 * session (which also wakes this app and its Connect device) and sends these.
 *
 * Only the switcher's package may send them.
 */
object SwitcherProtocol {
    const val SWITCHER_PACKAGE = "io.github.danielwoww.outify.switcher"

    /** Move playback here, keeping what plays. Result extra [EXTRA_RESULT]. */
    const val TAKE_OVER = "outify.switcher.TAKE_OVER"

    /** Result extra [EXTRA_DEVICES_JSON]: the Connect roster, as the in-app device picker sees it. */
    const val GET_DEVICES = "outify.switcher.GET_DEVICES"

    /** Arg [ARG_DEVICE_ID]: move playback to that Connect device. */
    const val TRANSFER_TO = "outify.switcher.TRANSFER_TO"

    /** Result extra [EXTRA_PLAYLISTS_JSON]: the library's playlists, `[{uri, name, image}]`. */
    const val GET_PLAYLISTS = "outify.switcher.GET_PLAYLISTS"

    /**
     * Arg [ARG_CONTEXT_URI] (a playlist, or `outify:liked`): play it here. Takes playback
     * over first when another device holds the session, so it never plays elsewhere.
     */
    const val PLAY_CONTEXT = "outify.switcher.PLAY_CONTEXT"

    /** Result extra [EXTRA_RECENT_JSON]: recently played playlists and albums, `[{uri, name, image}]`. */
    const val GET_RECENT = "outify.switcher.GET_RECENT"

    const val ARG_DEVICE_ID = "device_id"
    const val ARG_CONTEXT_URI = "context_uri"
    const val EXTRA_RESULT = "result"
    const val EXTRA_DEVICES_JSON = "devices_json"
    const val EXTRA_PLAYLISTS_JSON = "playlists_json"
    const val EXTRA_RECENT_JSON = "recent_json"
    const val EXTRA_ERROR = "error"

    val commands = listOf(TAKE_OVER, GET_DEVICES, TRANSFER_TO, GET_PLAYLISTS, GET_RECENT, PLAY_CONTEXT)
}

@Singleton
class SwitcherBridge @Inject constructor(
    private val spirc: SpircWrapper,
    private val spClient: SpClient,
    private val devicesClient: NativeConnectDevicesClient,
    private val playbackStateHolder: PlaybackStateHolder,
    private val settings: SettingsRepository,
    private val metadata: Metadata,
    private val homeFeed: NativeHomeFeedClient,
    private val collectionSessions: CollectionSessionState,
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    private val port = object : TakeoverPort {
        override suspend fun awaitReady(timeout: Duration): Boolean =
            spirc.isUsable || withTimeoutOrNull(timeout) { spirc.isUsableFlow.first { it } } != null

        override fun isLocalActive(): Boolean = playbackStateHolder.state.value.isLocallyActive()

        override fun isPlaying(): Boolean = playbackStateHolder.state.value.isPlaying

        // Unknown counts as "something is playing": a failed transfer is safer than
        // replacing someone's queue with the last playlist.
        override suspend fun anyDeviceActive(): Boolean =
            runCatching { spirc.hasActiveDevice() }.getOrDefault(true)

        override suspend fun transfer(): Boolean = withContext(Dispatchers.IO) { spirc.transfer() }

        override suspend fun loadLast(): Boolean {
            val context = settings.lastContextUri.first()?.let(::parseUri)
            val track = settings.lastTrackUri.first()?.let(::parseUri)
            return withContext(Dispatchers.Main) { spirc.load(context, track) }
        }

        override suspend fun awaitLocalActive(timeout: Duration): Boolean =
            withTimeoutOrNull(timeout) {
                playbackStateHolder.state.first { it.isLocallyActive() }
            } != null

        override suspend fun play(): Boolean = withContext(Dispatchers.Main) { spirc.playerPlay() }
    }

    private val runner = TakeoverRunner(port)

    fun isSwitcher(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == SwitcherProtocol.SWITCHER_PACKAGE

    /** Adds the switcher commands for the switcher app only. */
    fun sessionCommandsFor(
        controller: MediaSession.ControllerInfo,
        base: SessionCommands,
    ): SessionCommands {
        if (!isSwitcher(controller)) return base
        return base.buildUpon().apply {
            SwitcherProtocol.commands.forEach { add(SessionCommand(it, Bundle.EMPTY)) }
        }.build()
    }

    /** Handles a switcher command, or returns null if it is not one. */
    fun handle(
        controller: MediaSession.ControllerInfo,
        command: SessionCommand,
        args: Bundle,
    ): ListenableFuture<SessionResult>? {
        if (command.customAction !in SwitcherProtocol.commands) return null
        if (!isSwitcher(controller)) {
            return scope.future { SessionResult(SessionError.ERROR_PERMISSION_DENIED) }
        }
        return scope.future {
            try {
                when (command.customAction) {
                    SwitcherProtocol.TAKE_OVER -> {
                        // Answer as soon as music plays here. The runner keeps watching for
                        // a few seconds afterwards in case Spotify grabs playback back.
                        val early = CompletableDeferred<TakeoverResult>()
                        scope.launch {
                            val final = runner.run(play = true) { early.complete(it) }
                            Log.i(TAG, "switcher take over: $final")
                            early.complete(final)
                        }
                        val result = early.await()
                        ok(SwitcherProtocol.EXTRA_RESULT to result.toString())
                            .takeUnless { result is TakeoverResult.Failed }
                            ?: failure(result.toString())
                    }

                    SwitcherProtocol.GET_DEVICES -> {
                        if (!spirc.isUsable &&
                            withTimeoutOrNull(READY_TIMEOUT) { spirc.isUsableFlow.first { it } } == null
                        ) {
                            failure("Connect is not ready")
                        } else {
                            val json = withContext(Dispatchers.IO) { spClient.getDevices() }
                            if (json == null) failure("No device list")
                            else ok(SwitcherProtocol.EXTRA_DEVICES_JSON to json)
                        }
                    }

                    SwitcherProtocol.TRANSFER_TO -> {
                        val target = args.getString(SwitcherProtocol.ARG_DEVICE_ID)
                        if (target.isNullOrBlank()) {
                            failure("Missing device id")
                        } else {
                            val roster = devicesClient.devices()
                            val session = roster.session ?: throw IllegalStateException("No playback session")
                            devicesClient.transfer(target, session)
                            ok()
                        }
                    }

                    SwitcherProtocol.GET_PLAYLISTS ->
                        ok(SwitcherProtocol.EXTRA_PLAYLISTS_JSON to playlistsJson())

                    SwitcherProtocol.GET_RECENT ->
                        ok(SwitcherProtocol.EXTRA_RECENT_JSON to recentJson())

                    SwitcherProtocol.PLAY_CONTEXT -> {
                        val uri = args.getString(SwitcherProtocol.ARG_CONTEXT_URI)?.let(::parseUri)
                        if (uri == null) {
                            failure("Missing or unknown context")
                        } else {
                            // A load goes to whichever device holds the session: take it over first.
                            val ready = port.awaitReady(READY_TIMEOUT)
                            if (ready && !port.isLocalActive() && port.anyDeviceActive()) {
                                val result = runner.run(play = true)
                                Log.i(TAG, "switcher play: take over first: $result")
                            }
                            val loaded = ready && withContext(Dispatchers.Main) { spirc.load(uri, null) }
                            Log.i(TAG, "switcher play ${uri.toUriString()}: loaded=$loaded")
                            if (loaded) ok() else failure("Could not start playback")
                        }
                    }

                    else -> failure("Unknown command")
                }
            } catch (e: Exception) {
                Log.w(TAG, "switcher ${command.customAction} failed", e)
                failure(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * The library's playlists with names and covers, in library order. Names come from the
     * metadata cache; missing ones are fetched, but only for a few seconds (Android Auto waits).
     */
    private suspend fun playlistsJson(): String {
        val uris = metadata.getPlaylistUris().filter { it.startsWith("spotify:playlist:") }
        val playlists = withTimeoutOrNull(PLAYLISTS_TIMEOUT) {
            metadata.observePlaylists(uris).first { it.size >= uris.size }.takeIf { it.isNotEmpty() }
        } ?: metadata.observePlaylists(uris).first()
        // Rootlist uris and cached playlists don't always spell the uri the same way: match on the id.
        Log.i(TAG, "playlists: ${uris.size} in library (${uris.firstOrNull()}), ${playlists.size} with metadata (${playlists.firstOrNull()?.uri})")
        val byId = playlists.associateBy { it.uri.substringAfterLast(":") }
        val array = JSONArray()
        coroutineScope {
            uris.mapNotNull { byId[playlistId(it)] }.map { playlist ->
                async {
                    val cover = withTimeoutOrNull(COVER_TIMEOUT) {
                        runCatching { playlist.getCover(metadata) }.getOrNull()
                    }
                    JSONObject()
                        .put("uri", "spotify:playlist:" + playlist.uri.substringAfterLast(":"))
                        .put("name", playlist.attributes.name)
                        .put("image", cover ?: JSONObject.NULL)
                }
            }.awaitAll().forEach { array.put(it) }
        }
        return array.toString()
    }

    /**
     * Spotify's recently played playlists and albums: the shortcuts grid at the top of the
     * home feed. Needs the library login, which the mod sets up shortly after it starts.
     */
    private suspend fun recentJson(): String {
        val lease = withTimeoutOrNull(READY_TIMEOUT) { collectionSessions.current.first { it != null } }
            ?: throw IllegalStateException("Not logged in to the library yet")
        val recent = homeFeed.home(lease.session).recent.filter { it.kind == "playlist" || it.kind == "album" }
        Log.i(TAG, "recent: ${recent.size} playlists and albums")
        val array = JSONArray()
        recent.forEach { item ->
            array.put(
                JSONObject()
                    .put("uri", item.uri)
                    .put("name", item.title)
                    .put("image", item.imageUrl ?: JSONObject.NULL)
            )
        }
        return array.toString()
    }

    private fun playlistId(uri: String) = uri.removePrefix("spotify:playlist:").substringBefore(":")

    private fun ok(vararg extras: Pair<String, String>) = SessionResult(
        SessionResult.RESULT_SUCCESS,
        Bundle().apply { extras.forEach { (key, value) -> putString(key, value) } },
    )

    private fun failure(message: String) = SessionResult(
        SessionError.ERROR_UNKNOWN,
        Bundle().apply { putString(SwitcherProtocol.EXTRA_ERROR, message) },
    )

    private fun parseUri(uri: String): OutifyUri? = runCatching { OutifyUri.fromUriString(uri) }.getOrNull()

    private fun PlaybackState.isLocallyActive() =
        owner == PlaybackOwner.LOCAL && isActiveDevice

    companion object {
        private const val TAG = "SwitcherBridge"
        private val READY_TIMEOUT = 20.seconds
        private val PLAYLISTS_TIMEOUT = 5.seconds
        private val COVER_TIMEOUT = 2.seconds
    }
}
