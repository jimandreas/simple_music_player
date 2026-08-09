package com.bammellab.musicplayer.player

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PlaybackState {
    IDLE,
    PLAYING,
    PAUSED,
    STOPPED,
    ERROR
}

class AudioPlayerManager(private val context: Context) : PlayerController {

    private var mediaPlayer: MediaPlayer? = null

    private val _playbackState = MutableStateFlow(PlaybackState.IDLE)
    override val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    private val _currentPosition = MutableStateFlow(0)
    override val currentPosition: StateFlow<Int> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0)
    override val duration: StateFlow<Int> = _duration.asStateFlow()

    private var onCompletionCallback: (() -> Unit)? = null

    override fun setOnCompletionListener(listener: () -> Unit) {
        onCompletionCallback = listener
    }

    override fun play(uri: Uri) = play(uri, startPositionMs = 0, autoPlay = true, fallbackDurationMs = 0)

    /**
     * Prepare [uri] and either start playing or wait in PAUSED ([autoPlay] = false).
     * [startPositionMs] > 0 seeks before starting — used when a Cast session hands
     * playback back to the phone. [fallbackDurationMs] (from MediaStore) covers files
     * whose duration MediaPlayer cannot determine (it reports 0 or -1 for e.g. VBR
     * MP3s without a Xing header).
     */
    fun play(uri: Uri, startPositionMs: Int, autoPlay: Boolean, fallbackDurationMs: Int) {
        release()

        mediaPlayer = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )

            try {
                setDataSource(context, uri)

                setOnPreparedListener { mp ->
                    _duration.value = if (mp.duration > 0) mp.duration else fallbackDurationMs
                    if (startPositionMs > 0) {
                        mp.seekTo(startPositionMs)
                        _currentPosition.value = startPositionMs
                    }
                    if (autoPlay) {
                        mp.start()
                        _playbackState.value = PlaybackState.PLAYING
                    } else {
                        _playbackState.value = PlaybackState.PAUSED
                    }
                }

                setOnCompletionListener {
                    _playbackState.value = PlaybackState.STOPPED
                    onCompletionCallback?.invoke()
                }

                setOnErrorListener { _, _, _ ->
                    _playbackState.value = PlaybackState.ERROR
                    true
                }

                prepareAsync()
            } catch (e: Exception) {
                _playbackState.value = PlaybackState.ERROR
            }
        }
    }

    override fun pause() {
        mediaPlayer?.let {
            if (it.isPlaying) {
                it.pause()
                _playbackState.value = PlaybackState.PAUSED
            }
        }
    }

    override fun resume() {
        mediaPlayer?.let {
            if (_playbackState.value == PlaybackState.PAUSED) {
                it.start()
                _playbackState.value = PlaybackState.PLAYING
            }
        }
    }

    override fun stop() {
        mediaPlayer?.let {
            try {
                it.stop()
            } catch (e: IllegalStateException) {
                // stop() is invalid while prepareAsync() is still in flight; the
                // player is released on the next play() anyway.
            }
            _playbackState.value = PlaybackState.STOPPED
        }
    }

    override fun setVolume(volume: Float): Boolean {
        val clampedVolume = volume.coerceIn(0f, 1f)
        mediaPlayer?.setVolume(clampedVolume, clampedVolume)
        return true
    }

    override fun seekTo(position: Int) {
        mediaPlayer?.seekTo(position)
        _currentPosition.value = position
    }

    override fun updateCurrentPosition() {
        mediaPlayer?.let {
            if (_playbackState.value == PlaybackState.PLAYING) {
                _currentPosition.value = it.currentPosition
            }
        }
    }

    override fun release() {
        mediaPlayer?.release()
        mediaPlayer = null
        _playbackState.value = PlaybackState.IDLE
        _currentPosition.value = 0
        _duration.value = 0
    }
}
