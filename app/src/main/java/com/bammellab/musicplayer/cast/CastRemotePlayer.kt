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
import com.google.android.gms.common.images.WebImage
import com.google.android.gms.cast.framework.media.RemoteMediaClient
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
    }

    private val _playbackState = MutableStateFlow(PlaybackState.IDLE)
    override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0)
    override val currentPosition: StateFlow<Int> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0)
    override val duration: StateFlow<Int> = _duration.asStateFlow()

    private var onCompletionCallback: (() -> Unit)? = null
    private var currentAudioFile: AudioFile? = null

    private val remoteMediaClientCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            updateStateFromRemote()
        }

        override fun onMediaError(error: com.google.android.gms.cast.MediaError) {
            Log.e(TAG, "Media error: ${error.reason}")
            _playbackState.value = PlaybackState.ERROR
        }
    }

    private fun getRemoteMediaClient(): RemoteMediaClient? {
        return castSessionManager.getCurrentSession()?.remoteMediaClient
    }

    private fun updateStateFromRemote() {
        val client = getRemoteMediaClient() ?: return
        val mediaStatus = client.mediaStatus ?: return

        // Some files (e.g. VBR MP3s without a valid duration header) make the
        // receiver report an unknown streamDuration (null or MediaInfo.UNKNOWN_DURATION,
        // -1) on some or all status ticks even though playback is fine. Falling back
        // to 0 in that case would freeze the UI at 00:00 for the whole track, so prefer
        // the duration already known locally from MediaStore instead.
        val reportedDuration = mediaStatus.mediaInfo?.streamDuration ?: -1L
        _duration.value = if (reportedDuration > 0) {
            reportedDuration.toInt()
        } else {
            currentAudioFile?.duration?.toInt() ?: 0
        }
        _currentPosition.value = client.approximateStreamPosition.toInt()

        val playerState = mediaStatus.playerState
        val idleReason = mediaStatus.idleReason

        // Set state BEFORE invoking the completion callback so that when
        // playNext() → play() sets PLAYING, it is not overwritten by STOPPED.
        _playbackState.value = when (playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> PlaybackState.PLAYING
            MediaStatus.PLAYER_STATE_PAUSED -> PlaybackState.PAUSED
            MediaStatus.PLAYER_STATE_BUFFERING -> PlaybackState.PLAYING
            MediaStatus.PLAYER_STATE_IDLE -> when (idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> PlaybackState.STOPPED
                MediaStatus.IDLE_REASON_ERROR -> PlaybackState.ERROR
                else -> PlaybackState.IDLE
            }
            else -> PlaybackState.IDLE
        }

        if (playerState == MediaStatus.PLAYER_STATE_IDLE &&
            idleReason == MediaStatus.IDLE_REASON_FINISHED) {
            onCompletionCallback?.invoke()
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
            Log.e(TAG, "No remote media client available")
            _playbackState.value = PlaybackState.ERROR
            return
        }

        // Register callback
        client.registerCallback(remoteMediaClientCallback)

        // The server is normally started by the ViewModel's cast-state observer, but
        // that runs asynchronously — make sure it's up before building the URL, or
        // the stream URL would get an invalid port and the load would fail silently.
        audioStreamServer.ensureStarted()

        // Register file with HTTP server to get streamable URL
        val streamUrl = audioStreamServer.registerFile(uri)
        Log.d(TAG, "Streaming URL: $streamUrl")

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
                    Log.d(TAG, "Artwork URL: $artworkUrl")
                }
            }
        }

        // Build media info. Passing the duration known from MediaStore lets the
        // receiver show a working progress bar even for files whose duration it
        // cannot determine from the stream itself.
        val mediaInfoBuilder = MediaInfo.Builder(streamUrl)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(getMimeType(uri))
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
            if (!result.status.isSuccess) {
                Log.e(TAG, "Cast load failed: ${result.status}")
                _playbackState.value = PlaybackState.ERROR
            }
        }

        if (startPositionMs > 0) {
            _currentPosition.value = startPositionMs.toInt()
        }
        _playbackState.value = if (autoPlay) PlaybackState.PLAYING else PlaybackState.PAUSED
    }

    private fun getMimeType(uri: Uri): String {
        // AudioFile.mimeType is populated from MediaStore.Audio.Media.MIME_TYPE and is
        // authoritative. The URI alone can't be used for MIME detection because Cast uses
        // content:// URIs whose lastPathSegment is a numeric ID, not a filename.
        currentAudioFile?.mimeType?.takeIf { it.isNotBlank() }?.let { return it }

        // Fallback: try the display name if mimeType is somehow empty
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
        getRemoteMediaClient()?.pause()
        _playbackState.value = PlaybackState.PAUSED
    }

    override fun resume() {
        getRemoteMediaClient()?.play()
        _playbackState.value = PlaybackState.PLAYING
    }

    override fun stop() {
        getRemoteMediaClient()?.stop()
        _playbackState.value = PlaybackState.STOPPED
    }

    override fun seekTo(position: Int) {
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
        val session = castSessionManager.getCurrentSession()
        return try {
            session?.volume = volume.toDouble()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error setting volume", e)
            castSessionManager.reportVolumeControlUnsupported()
            false
        }
    }

    override fun updateCurrentPosition() {
        val client = getRemoteMediaClient() ?: return
        _currentPosition.value = client.approximateStreamPosition.toInt()
    }

    /**
     * Send a status request to the Cast receiver to signal activity.
     * Called periodically during playback to discourage the Google TV from
     * activating its screensaver over the album art display.
     */
    fun keepAlive() {
        getRemoteMediaClient()?.requestStatus()
    }

    override fun setOnCompletionListener(listener: () -> Unit) {
        onCompletionCallback = listener
    }

    override fun release() {
        getRemoteMediaClient()?.unregisterCallback(remoteMediaClientCallback)
        _playbackState.value = PlaybackState.IDLE
        _currentPosition.value = 0
        _duration.value = 0
        currentAudioFile = null
    }
}
