package com.bammellab.musicplayer.cast

/**
 * Pure (Android-free) state machine tracking Google Cast track loads and media status
 * updates. Prevents stale or duplicate `PLAYER_STATE_IDLE` / `IDLE_REASON_FINISHED`
 * callbacks from firing `onCompletion` multiple times and causing track-skipping cascades,
 * and filters superseded `load()` failure callbacks (`REPLACED` / `CANCELED`).
 */
internal class CastLoadTracker {

    enum class StatusDecision {
        /** Stale or duplicate status from an earlier track/session — ignore completely. */
        IGNORE_STALE,
        /** Valid state update for the currently loaded track (playing/paused/buffering/idle). */
        UPDATE_STATE,
        /** First and only valid completion for the currently loaded track. */
        TRACK_FINISHED,
        /** First and only valid error for the currently loaded track. */
        TRACK_ERROR
    }

    data class StatusResult(
        val decision: StatusDecision,
        val reason: String
    )

    var loadGeneration: Long = 0L
        private set

    var isLoadInFlight: Boolean = false
        private set

    var activeStreamUrl: String? = null
        private set

    var activeMediaSessionId: Long? = null
        private set

    private var previousMediaSessionId: Long? = null
    private var completedMediaSessionId: Long? = null
    private var completedGeneration: Long = -1L
    private var erroredGeneration: Long = -1L
    private var hasConfirmedActive: Boolean = false

    /**
     * Record the start of a new `RemoteMediaClient.load()` request.
     * Returns the monotonically increasing generation token for matching async load results.
     */
    fun onLoadStarted(streamUrl: String): Long {
        if (activeMediaSessionId != null) {
            previousMediaSessionId = activeMediaSessionId
        }
        loadGeneration++
        isLoadInFlight = true
        hasConfirmedActive = false
        activeStreamUrl = streamUrl
        activeMediaSessionId = null
        return loadGeneration
    }

    /**
     * Handle `load()` result callback success. Returns false if superseded by a newer load.
     */
    fun onLoadSucceeded(generation: Long): Boolean {
        if (generation != loadGeneration) return false
        isLoadInFlight = false
        return true
    }

    /**
     * Handle `load()` result callback failure. Returns true only if this failure belongs
     * to the active generation and hasn't already been reported as an error.
     */
    fun onLoadFailed(generation: Long): Boolean {
        if (generation != loadGeneration) return false
        isLoadInFlight = false
        if (erroredGeneration == generation) return false
        erroredGeneration = generation
        return true
    }

    /**
     * Handle `RemoteMediaClient.Callback.onMediaError`. Returns true only if an active load
     * exists and has not already reported an error.
     */
    fun onMediaError(): Boolean {
        if (activeStreamUrl == null || loadGeneration == 0L) return false
        if (erroredGeneration == loadGeneration) return false
        isLoadInFlight = false
        erroredGeneration = loadGeneration
        return true
    }

    /**
     * Invalidate the current load (called on explicit `stop()` or `release()`).
     */
    fun onStoppedOrReleased() {
        if (activeMediaSessionId != null) {
            previousMediaSessionId = activeMediaSessionId
        }
        loadGeneration++
        isLoadInFlight = false
        hasConfirmedActive = false
        activeStreamUrl = null
        activeMediaSessionId = null
    }

    /**
     * Evaluate an incoming Cast `MEDIA_STATUS` update and decide whether to apply it,
     * fire completion, fire error, or drop it as stale/duplicate.
     */
    fun onStatusUpdate(
        mediaSessionId: Long,
        contentId: String?,
        isIdle: Boolean,
        isFinished: Boolean,
        isError: Boolean,
        isActivePlaybackState: Boolean
    ): StatusResult {
        val expectedUrl = activeStreamUrl
            ?: return StatusResult(StatusDecision.IGNORE_STALE, "no active track loaded")

        // If the receiver included a contentId that does not match our current streamUrl,
        // this status belongs to a previous/superseded load.
        if (contentId != null && contentId != expectedUrl) {
            return StatusResult(
                StatusDecision.IGNORE_STALE,
                "contentId mismatch (got different track URL)"
            )
        }

        val matchesPreviousSessionWithoutActive =
            mediaSessionId != 0L &&
                activeMediaSessionId == null &&
                previousMediaSessionId != null &&
                mediaSessionId == previousMediaSessionId

        val matchesCompletedSession =
            mediaSessionId != 0L &&
                completedMediaSessionId != null &&
                mediaSessionId == completedMediaSessionId

        // While a new load is in flight, ignore any IDLE status from an old/completed session
        // as well as non-error IDLE transitions (e.g. INTERRUPTED while swapping tracks).
        if (isLoadInFlight && isIdle) {
            if (matchesPreviousSessionWithoutActive || matchesCompletedSession) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "stale IDLE from previous/completed sessionId=$mediaSessionId while load gen=$loadGeneration in flight"
                )
            }
            if (!isError) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "transient non-error IDLE while load gen=$loadGeneration in flight"
                )
            }
        }

        // Active playback states (PLAYING / PAUSED / BUFFERING / LOADING)
        if (isActivePlaybackState) {
            if (contentId == null && matchesPreviousSessionWithoutActive) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "late active status from previous sessionId=$mediaSessionId"
                )
            }
            isLoadInFlight = false
            hasConfirmedActive = true
            if (mediaSessionId != 0L) {
                activeMediaSessionId = mediaSessionId
            }
            return StatusResult(StatusDecision.UPDATE_STATE, "active playback state")
        }

        // Track finished
        if (isIdle && isFinished) {
            if (completedGeneration == loadGeneration) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "duplicate FINISHED for gen=$loadGeneration"
                )
            }
            if (matchesCompletedSession) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "duplicate FINISHED for sessionId=$mediaSessionId"
                )
            }
            if (matchesPreviousSessionWithoutActive) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "late FINISHED from previous sessionId=$mediaSessionId"
                )
            }
            if (!hasConfirmedActive && contentId != expectedUrl && mediaSessionId == 0L) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "unconfirmed FINISHED with no contentId/sessionId before active playback"
                )
            }
            completedGeneration = loadGeneration
            if (mediaSessionId != 0L) {
                completedMediaSessionId = mediaSessionId
            }
            isLoadInFlight = false
            hasConfirmedActive = false
            return StatusResult(
                StatusDecision.TRACK_FINISHED,
                "completion accepted for gen=$loadGeneration sessionId=$mediaSessionId"
            )
        }

        // Track error
        if (isIdle && isError) {
            if (erroredGeneration == loadGeneration) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "duplicate ERROR for gen=$loadGeneration"
                )
            }
            if (matchesPreviousSessionWithoutActive || matchesCompletedSession) {
                return StatusResult(
                    StatusDecision.IGNORE_STALE,
                    "late ERROR from previous/completed sessionId=$mediaSessionId"
                )
            }
            erroredGeneration = loadGeneration
            isLoadInFlight = false
            return StatusResult(
                StatusDecision.TRACK_ERROR,
                "error accepted for gen=$loadGeneration sessionId=$mediaSessionId"
            )
        }

        // Other IDLE reasons (INTERRUPTED, CANCELLED, NONE)
        if (isIdle && (matchesPreviousSessionWithoutActive || matchesCompletedSession)) {
            return StatusResult(
                StatusDecision.IGNORE_STALE,
                "late IDLE from previous/completed sessionId=$mediaSessionId"
            )
        }

        return StatusResult(StatusDecision.UPDATE_STATE, "status update")
    }
}
