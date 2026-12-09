package com.bammellab.musicplayer.cast

import android.net.Uri
import android.util.Log
import com.bammellab.musicplayer.data.model.AudioFile
import com.bammellab.musicplayer.player.PlaybackState
import com.bammellab.musicplayer.player.PlayerController
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * PlayerController implementation for Chromecast playback.
 * Controls playback on the remote Cast device via RemoteMediaClient.
 */
class CastRemotePlayer(
    private val castSessionManager: CastSessionManager,
    private val audioStreamServer: AudioStreamServer
) : PlayerController {

    companion object {
        private const val TAG = "CastRemotePlayer"

        private fun playerStateName(state: Int): String = when (state) {
            MediaStatus.PLAYER_STATE_UNKNOWN -> "UNKNOWN"
            MediaStatus.PLAYER_STATE_IDLE -> "IDLE"
            MediaStatus.PLAYER_STATE_PLAYING -> "PLAYING"
            MediaStatus.PLAYER_STATE_PAUSED -> "PAUSED"
            MediaStatus.PLAYER_STATE_BUFFERING -> "BUFFERING"
            MediaStatus.PLAYER_STATE_LOADING -> "LOADING"
            else -> "STATE($state)"
        }

        private fun idleReasonName(reason: Int): String = when (reason) {
            MediaStatus.IDLE_REASON_NONE -> "NONE"
            MediaStatus.IDLE_REASON_FINISHED -> "FINISHED"
            MediaStatus.IDLE_REASON_CANCELED -> "CANCELED"
            MediaStatus.IDLE_REASON_INTERRUPTED -> "INTERRUPTED"
            MediaStatus.IDLE_REASON_ERROR -> "ERROR"
            else -> "REASON($reason)"
        }
    }

    private val _playbackState = MutableStateFlow(PlaybackState.IDLE)
    override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0)
    override val currentPosition: StateFlow<Int> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0)
    override val duration: StateFlow<Int> = _duration.asStateFlow()

    private var onCompletionCallback: (() -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null
    private var onPlaybackConfirmedCallback: (() -> Unit)? = null
    private var currentAudioFile: AudioFile? = null

    private val loadTracker = CastLoadTracker()
    private var registeredClient: RemoteMediaClient? = null

    private val remoteMediaClientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            updateStateFromRemote()
        }

        override fun onMediaError(error: com.google.android.gms.cast.MediaError) {
            val detail = "reason=${error.reason}, code=${error.detailedErrorCode}, type=${error.type}"
            Log.e(TAG, "onMediaError: gen=${loadTracker.loadGeneration} track=${currentAudioFile?.displayName} $detail")
            if (loadTracker.onMediaError()) {
                _playbackState.value = PlaybackState.ERROR
                onErrorCallback?.invoke("Cast media error (${error.reason ?: error.detailedErrorCode ?: "unknown"})")
            } else {
                Log.d(TAG, "onMediaError ignored (no active load or already reported)")
            }
        }
    }

    private fun getRemoteMediaClient(): RemoteMediaClient? {
        return castSessionManager.getCurrentSession()?.remoteMediaClient
    }

    private fun ensureCallbackRegistered(client: RemoteMediaClient) {
        if (registeredClient !== client) {
            registeredClient?.let { oldClient ->
                try {
                    oldClient.unregisterCallback(remoteMediaClientCallback)
                    Log.d(TAG, "Unregistered callback from previous RemoteMediaClient")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to unregister previous callback", e)
                }
            }
            client.registerCallback(remoteMediaClientCallback)
            registeredClient = client
            Log.d(TAG, "Registered RemoteMediaClient callback")
        }
    }

    private fun updateStateFromRemote() {
        val client = getRemoteMediaClient() ?: return
        val mediaStatus = client.mediaStatus ?: return

        val mediaSessionId = runCatching {
            mediaStatus.toJson().optLong("mediaSessionId", 0L)
        }.getOrDefault(0L)
        val contentId = mediaStatus.mediaInfo?.contentId
        val playerState = mediaStatus.playerState
        val idleReason = mediaStatus.idleReason
        val approxPos = client.approximateStreamPosition
        val reportedDuration = mediaStatus.mediaInfo?.streamDuration ?: -1L

        val isIdle = playerState == MediaStatus.PLAYER_STATE_IDLE
        val isFinished = idleReason == MediaStatus.IDLE_REASON_FINISHED
        val isError = idleReason == MediaStatus.IDLE_REASON_ERROR
        val isActivePlaybackState = playerState == MediaStatus.PLAYER_STATE_PLAYING ||
            playerState == MediaStatus.PLAYER_STATE_PAUSED ||
            playerState == MediaStatus.PLAYER_STATE_BUFFERING ||
            playerState == MediaStatus.PLAYER_STATE_LOADING

        val result = loadTracker.onStatusUpdate(
            mediaSessionId = mediaSessionId,
            contentId = contentId,
            isIdle = isIdle,
            isFinished = isFinished,
            isError = isError,
            isActivePlaybackState = isActivePlaybackState
        )

        Log.d(
            TAG,
            "onStatusUpdated: gen=${loadTracker.loadGeneration} sessionId=$mediaSessionId " +
                "state=${playerStateName(playerState)} idle=${idleReasonName(idleReason)} " +
                "pos=${approxPos}ms dur=${reportedDuration}ms " +
                "inFlight=${loadTracker.isLoadInFlight} decision=${result.decision} (${result.reason})"
        )

        if (result.decision == CastLoadTracker.StatusDecision.IGNORE_STALE) {
            return
        }

        // Some files (e.g. VBR MP3s without a valid duration header) make the
        // receiver report an unknown streamDuration (null or MediaInfo.UNKNOWN_DURATION,
        // -1) on some or all status ticks even though playback is fine. Falling back
        // to 0 in that case would freeze the UI at 00:00 for the whole track, so prefer
        // the duration already known locally from MediaStore instead.
        _duration.value = if (reportedDuration > 0) {
            reportedDuration.toInt()
        } else {
            currentAudioFile?.duration?.toInt() ?: 0
        }
        _currentPosition.value = approxPos.toInt().coerceAtLeast(0)

        // Set state BEFORE invoking completion/error callbacks so that when
        // playNext() -> play() sets PLAYING, it is not overwritten by STOPPED/ERROR.
        _playbackState.value = when (playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> PlaybackState.PLAYING
            MediaStatus.PLAYER_STATE_PAUSED -> PlaybackState.PAUSED
            MediaStatus.PLAYER_STATE_BUFFERING,
            MediaStatus.PLAYER_STATE_LOADING -> PlaybackState.PLAYING
            MediaStatus.PLAYER_STATE_IDLE -> when (idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> PlaybackState.STOPPED
                MediaStatus.IDLE_REASON_ERROR -> PlaybackState.ERROR
                else -> PlaybackState.IDLE
            }
            else -> PlaybackState.IDLE
        }

        if (playerState == MediaStatus.PLAYER_STATE_PLAYING) {
            onPlaybackConfirmedCallback?.invoke()
        }

        when (result.decision) {
            CastLoadTracker.StatusDecision.TRACK_FINISHED -> {
                Log.i(
                    TAG,
                    "Track completed on Cast: gen=${loadTracker.loadGeneration} " +
                        "sessionId=$mediaSessionId track=${currentAudioFile?.displayName}"
                )
                onCompletionCallback?.invoke()
            }
            CastLoadTracker.StatusDecision.TRACK_ERROR -> {
                Log.e(
                    TAG,
                    "Track IDLE_REASON_ERROR on Cast: gen=${loadTracker.loadGeneration} " +
                        "sessionId=$mediaSessionId track=${currentAudioFile?.displayName}"
                )
                onErrorCallback?.invoke("Cast device failed to play ${currentAudioFile?.songTitle ?: "track"}")
            }
            else -> Unit
        }
    }

    /**
     * Play an audio file on the Cast device.
     * Registers the file with the HTTP server and sends the URL to Cast.
     * [startPositionMs] > 0 starts mid-track (used when handing over playback that
     * was already running locally); [autoPlay] = false loads the track paused.
     */
    fun playAudioFile(audioFile: AudioFile, startPositionMs: Long = 0L, autoPlay: Boolean = true) {
        currentAudioFile = audioFile
        load(audioFile.uri, startPositionMs, autoPlay)
    }

    override fun play(uri: Uri) = load(uri, startPositionMs = 0L, autoPlay = true)

    private fun load(uri: Uri, startPositionMs: Long, autoPlay: Boolean) {
        val client = getRemoteMediaClient()
        if (client == null) {
            Log.e(TAG, "load aborted: no RemoteMediaClient available (track=${currentAudioFile?.displayName})")
            _playbackState.value = PlaybackState.ERROR
            onErrorCallback?.invoke("Cast connection unavailable")
            return
        }

        ensureCallbackRegistered(client)

        // The server is normally started by the ViewModel's cast-state observer, but
        // that runs asynchronously — make sure it's up before building the URL, or
        // the stream URL would get an invalid port and the load would fail silently.
        if (!audioStreamServer.ensureStarted()) {
            Log.e(TAG, "load aborted: AudioStreamServer failed to start")
            _playbackState.value = PlaybackState.ERROR
            onErrorCallback?.invoke("Local audio streaming server failed to start")
            return
        }

        // Register file with HTTP server to get streamable URL
        val streamUrl = audioStreamServer.registerFile(uri)
        if (streamUrl.contains("://127.0.0.1:") || streamUrl.contains(":-1/") || streamUrl.contains(":0/")) {
            Log.e(TAG, "load aborted: invalid stream URL generated: $streamUrl")
            _playbackState.value = PlaybackState.ERROR
            onErrorCallback?.invoke("Cannot determine Wi-Fi address for Chromecast streaming")
            return
        }

        val generation = loadTracker.onLoadStarted(streamUrl)
        val mimeType = getMimeType(uri)

        Log.i(
            TAG,
            "load START: gen=$generation track=${currentAudioFile?.displayName} " +
                "mime=$mimeType dur=${currentAudioFile?.duration ?: 0}ms " +
                "startPos=${startPositionMs}ms autoPlay=$autoPlay url=$streamUrl"
        )

        // Build media metadata
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            currentAudioFile?.let { file ->
                putString(MediaMetadata.KEY_TITLE, file.displayName)
                if (file.artist.isNotBlank()) {
                    putString(MediaMetadata.KEY_ARTIST, file.artist)
                }
                if (file.album.isNotBlank()) {
                    putString(MediaMetadata.KEY_ALBUM_TITLE, file.album)
                }
                // Register album art with HTTP server so Cast device can fetch it.
                // content:// URIs are not accessible from the Cast device, so we
                // serve the art through AudioStreamServer just like the audio.
                file.albumArtUri?.let { artUri ->
                    val artworkUrl = audioStreamServer.registerArtwork(artUri)
                    addImage(WebImage(Uri.parse(artworkUrl)))
                    Log.d(TAG, "load gen=$generation artworkUrl=$artworkUrl")
                }
            }
        }

        // Build media info. Passing the duration known from MediaStore lets the
        // receiver show a working progress bar even for files whose duration it
        // cannot determine from the stream itself.
        val mediaInfoBuilder = MediaInfo.Builder(streamUrl)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(mimeType)
            .setMetadata(metadata)
        currentAudioFile?.duration?.takeIf { it > 0 }?.let { mediaInfoBuilder.setStreamDuration(it) }
        val mediaInfo = mediaInfoBuilder.build()

        // Load and play
        val loadRequest = MediaLoadRequestData.Builder()
            .setMediaInfo(mediaInfo)
            .setAutoplay(autoPlay)
            .setCurrentTime(startPositionMs)
            .build()

        client.load(loadRequest).setResultCallback { result ->
            val status = result.status
            if (status.isSuccess) {
                val applied = loadTracker.onLoadSucceeded(generation)
                Log.i(
                    TAG,
                    "load RESULT OK: gen=$generation currentGen=${loadTracker.loadGeneration} " +
                        "applied=$applied statusCode=${status.statusCode}"
                )
            } else {
                val applied = loadTracker.onLoadFailed(generation)
                if (applied) {
                    Log.e(
                        TAG,
                        "load RESULT FAILED: gen=$generation statusCode=${status.statusCode} " +
                            "msg=${status.statusMessage} mediaError=${result.mediaError?.reason}"
                    )
                    _playbackState.value = PlaybackState.ERROR
                    onErrorCallback?.invoke(
                        "Cast load failed (${status.statusMessage ?: "code ${status.statusCode}"})"
                    )
                } else {
                    // Superseded by a newer load (e.g. REPLACED=2103 or CANCELED=2101) — ignore!
                    Log.d(
                        TAG,
                        "load RESULT IGNORED (superseded): gen=$generation " +
                            "currentGen=${loadTracker.loadGeneration} statusCode=${status.statusCode}"
                    )
                }
            }
        }

        // Reset position/duration immediately so the UI doesn't flash the prior track's values
        _currentPosition.value = startPositionMs.toInt().coerceAtLeast(0)
        _duration.value = currentAudioFile?.duration?.toInt()?.coerceAtLeast(0) ?: 0
        _playbackState.value = if (autoPlay) PlaybackState.PLAYING else PlaybackState.PAUSED
    }

    private fun getMimeType(uri: Uri): String {
        // AudioFile.mimeType is populated from MediaStore.Audio.Media.MIME_TYPE and is
        // authoritative. The URI alone can't be used for MIME detection because Cast uses
        // content:// URIs whose lastPathSegment is a numeric ID, not a filename.
        currentAudioFile?.mimeType?.takeIf { it.isNotBlank() && it != "audio/*" }?.let { return it }

        // Fallback: try the display name if mimeType is somehow empty or generic
        val fileName = (currentAudioFile?.displayName ?: uri.lastPathSegment)?.lowercase() ?: ""
        return when {
            fileName.endsWith(".mp3") -> "audio/mpeg"
            fileName.endsWith(".m4a") -> "audio/mp4"
            fileName.endsWith(".aac") -> "audio/aac"
            fileName.endsWith(".ogg") -> "audio/ogg"
            fileName.endsWith(".flac") -> "audio/flac"
            fileName.endsWith(".wav") -> "audio/wav"
            fileName.endsWith(".wma") -> "audio/x-ms-wma"
            fileName.endsWith(".opus") -> "audio/opus"
            else -> "audio/mpeg"
        }
    }

    override fun pause() {
        Log.d(TAG, "pause()")
        getRemoteMediaClient()?.pause()
        _playbackState.value = PlaybackState.PAUSED
    }

    override fun resume() {
        Log.d(TAG, "resume()")
        getRemoteMediaClient()?.play()
        _playbackState.value = PlaybackState.PLAYING
    }

    override fun stop() {
        Log.d(TAG, "stop() gen=${loadTracker.loadGeneration}")
        loadTracker.onStoppedOrReleased()
        getRemoteMediaClient()?.stop()
        _playbackState.value = PlaybackState.STOPPED
    }

    override fun seekTo(position: Int) {
        Log.d(TAG, "seekTo(${position}ms)")
        val seekOptions = MediaSeekOptions.Builder()
            .setPosition(position.toLong())
            .build()
        getRemoteMediaClient()?.seek(seekOptions)
        _currentPosition.value = position
    }

    /**
     * Sets device volume on the Cast session. Returns false if the target device
     * rejected the change (some fixed-volume/line-out Cast targets do), in which
     * case the caller should stop trying and surface that to the user.
     */
    override fun setVolume(volume: Float): Boolean {
        if (!castSessionManager.isSelectedRouteVolumeSupported()) {
            castSessionManager.reportVolumeControlUnsupported()
            return false
        }
        val session = castSessionManager.getCurrentSession()
        return try {
            val clamped = volume.coerceIn(0f, 1f).toDouble()
            Log.d(TAG, "setVolume($clamped)")
            session?.volume = clamped
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting volume", e)
            castSessionManager.reportVolumeControlUnsupported()
            false
        }
    }

    /**
     * Read current Cast device volume if available.
     */
    fun getSessionVolume(): Float? {
        val session = castSessionManager.getCurrentSession() ?: return null
        return try {
            session.volume.toFloat().coerceIn(0f, 1f)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read Cast session volume", e)
            null
        }
    }

    override fun updateCurrentPosition() {
        // Don't overwrite position with stale values from the previous track while a new load is in flight
        if (loadTracker.isLoadInFlight) return
        val client = getRemoteMediaClient() ?: return
        if (_playbackState.value == PlaybackState.PLAYING) {
            _currentPosition.value = client.approximateStreamPosition.toInt().coerceAtLeast(0)
        }
    }

    /**
     * Send a status request to the Cast receiver to signal activity / resync state.
     * Called periodically during active playback to discourage the Google TV from
     * activating its screensaver over the album art display.
     */
    fun keepAlive() {
        val client = getRemoteMediaClient() ?: return
        ensureCallbackRegistered(client)
        Log.d(TAG, "keepAlive(): requestStatus() gen=${loadTracker.loadGeneration}")
        client.requestStatus()
    }

    override fun setOnCompletionListener(listener: () -> Unit) {
        onCompletionCallback = listener
    }

    fun setOnErrorListener(listener: (String) -> Unit) {
        onErrorCallback = listener
    }

    fun setOnPlaybackConfirmedListener(listener: () -> Unit) {
        onPlaybackConfirmedCallback = listener
    }

    override fun release() {
        Log.d(TAG, "release() gen=${loadTracker.loadGeneration}")
        registeredClient?.let { client ->
            try {
                client.unregisterCallback(remoteMediaClientCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister callback during release", e)
            }
        }
        registeredClient = null
        loadTracker.onStoppedOrReleased()
        _playbackState.value = PlaybackState.IDLE
        _currentPosition.value = 0
        _duration.value = 0
        currentAudioFile = null
    }
}
