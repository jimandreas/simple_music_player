package com.bammellab.musicplayer.cast

import android.content.Context
import android.util.Log
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.CastState
import com.google.android.gms.cast.framework.CastStateListener
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Data class representing Cast UI state
 */
data class CastUiState(
    val isCastAvailable: Boolean = false,
    val isCasting: Boolean = false,
    val castDeviceName: String? = null,
    val isConnecting: Boolean = false,
    val isSuspended: Boolean = false,
    val isVolumeControlSupported: Boolean = true
)

/**
 * Manages Cast session lifecycle and exposes state via StateFlow.
 */
class CastSessionManager(context: Context) {

    companion object {
        private const val TAG = "CastSessionManager"

        private fun castStateName(state: Int): String = when (state) {
            CastState.NO_DEVICES_AVAILABLE -> "NO_DEVICES_AVAILABLE"
            CastState.NOT_CONNECTED -> "NOT_CONNECTED"
            CastState.CONNECTING -> "CONNECTING"
            CastState.CONNECTED -> "CONNECTED"
            else -> "STATE($state)"
        }
    }

    private val appContext = context.applicationContext
    private val _castState = MutableStateFlow(CastUiState())
    val castState: StateFlow<CastUiState> = _castState.asStateFlow()

    private var castContext: CastContext? = null
    private var sessionManager: SessionManager? = null
    private var currentSession: CastSession? = null

    private val castStateListener = CastStateListener { state ->
        Log.d(TAG, "Cast availability state changed: ${castStateName(state)} ($state)")
        _castState.value = _castState.value.copy(
            isCastAvailable = state != CastState.NO_DEVICES_AVAILABLE
        )
    }

    private val sessionManagerListener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarting(session: CastSession) {
            Log.i(TAG, "onSessionStarting: device=${session.castDevice?.friendlyName}")
            _castState.value = _castState.value.copy(isConnecting = true, isSuspended = false)
        }

        override fun onSessionStarted(session: CastSession, sessionId: String) {
            val volumeSupported = isSelectedRouteVolumeSupported()
            Log.i(
                TAG,
                "onSessionStarted: sessionId=$sessionId device=${session.castDevice?.friendlyName} " +
                    "volume=${session.volume} volumeSupported=$volumeSupported"
            )
            currentSession = session
            _castState.value = _castState.value.copy(
                isCasting = true,
                isConnecting = false,
                isSuspended = false,
                castDeviceName = session.castDevice?.friendlyName,
                isVolumeControlSupported = volumeSupported
            )
        }

        override fun onSessionStartFailed(session: CastSession, error: Int) {
            Log.e(TAG, "onSessionStartFailed: error=$error device=${session.castDevice?.friendlyName}")
            currentSession = null
            _castState.value = _castState.value.copy(
                isCasting = false,
                isConnecting = false,
                isSuspended = false,
                castDeviceName = null,
                isVolumeControlSupported = true
            )
        }

        override fun onSessionEnding(session: CastSession) {
            Log.i(TAG, "onSessionEnding: device=${session.castDevice?.friendlyName}")
        }

        override fun onSessionEnded(session: CastSession, error: Int) {
            Log.i(TAG, "onSessionEnded: error=$error device=${session.castDevice?.friendlyName}")
            currentSession = null
            _castState.value = _castState.value.copy(
                isCasting = false,
                isConnecting = false,
                isSuspended = false,
                castDeviceName = null,
                isVolumeControlSupported = true
            )
        }

        override fun onSessionResuming(session: CastSession, sessionId: String) {
            Log.i(TAG, "onSessionResuming: sessionId=$sessionId device=${session.castDevice?.friendlyName}")
            _castState.value = _castState.value.copy(isConnecting = true)
        }

        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            val volumeSupported = isSelectedRouteVolumeSupported()
            Log.i(
                TAG,
                "onSessionResumed: wasSuspended=$wasSuspended device=${session.castDevice?.friendlyName} " +
                    "volume=${session.volume} volumeSupported=$volumeSupported"
            )
            currentSession = session
            _castState.value = _castState.value.copy(
                isCasting = true,
                isConnecting = false,
                isSuspended = false,
                castDeviceName = session.castDevice?.friendlyName,
                isVolumeControlSupported = volumeSupported
            )
        }

        override fun onSessionResumeFailed(session: CastSession, error: Int) {
            Log.e(TAG, "onSessionResumeFailed: error=$error device=${session.castDevice?.friendlyName}")
            currentSession = null
            _castState.value = _castState.value.copy(
                isCasting = false,
                isConnecting = false,
                isSuspended = false,
                castDeviceName = null,
                isVolumeControlSupported = true
            )
        }

        override fun onSessionSuspended(session: CastSession, reason: Int) {
            Log.w(TAG, "onSessionSuspended: reason=$reason device=${session.castDevice?.friendlyName}")
            _castState.value = _castState.value.copy(isSuspended = true)
        }
    }

    init {
        try {
            castContext = CastContext.getSharedInstance(context)
            sessionManager = castContext?.sessionManager

            // Add listeners
            castContext?.addCastStateListener(castStateListener)
            sessionManager?.addSessionManagerListener(sessionManagerListener, CastSession::class.java)

            // Check for existing session
            sessionManager?.currentCastSession?.let { session ->
                val volumeSupported = isSelectedRouteVolumeSupported()
                Log.i(
                    TAG,
                    "Attached to existing Cast session: device=${session.castDevice?.friendlyName} " +
                        "volumeSupported=$volumeSupported"
                )
                currentSession = session
                _castState.value = _castState.value.copy(
                    isCasting = true,
                    isSuspended = false,
                    castDeviceName = session.castDevice?.friendlyName,
                    isVolumeControlSupported = volumeSupported
                )
            }

            // Check initial cast availability
            castContext?.castState?.let { state ->
                Log.d(TAG, "Initial Cast state: ${castStateName(state)} ($state)")
                _castState.value = _castState.value.copy(
                    isCastAvailable = state != CastState.NO_DEVICES_AVAILABLE
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize Cast", e)
        }
    }

    /**
     * Checks whether the currently selected MediaRouter route reports fixed volume
     * (e.g., HDMI-CEC / line-out Cast targets where the TV remote controls volume).
     */
    fun isSelectedRouteVolumeSupported(): Boolean {
        return try {
            val route = MediaRouter.getInstance(appContext).selectedRoute
            val supported = route.volumeHandling != MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED
            Log.d(TAG, "Route '${route.name}' volumeHandling=${route.volumeHandling} supported=$supported")
            supported
        } catch (e: Exception) {
            Log.w(TAG, "Unable to inspect MediaRouter volumeHandling", e)
            true
        }
    }

    /**
     * Fallback when MediaRouter didn't flag fixed volume up front: [CastRemotePlayer]
     * calls this if session.setVolume() throws.
     */
    fun reportVolumeControlUnsupported() {
        if (_castState.value.isVolumeControlSupported) {
            Log.w(TAG, "Disabling Cast volume control (rejected by receiver)")
            _castState.value = _castState.value.copy(isVolumeControlSupported = false)
        }
    }

    /**
     * Get the current Cast session, if connected.
     */
    fun getCurrentSession(): CastSession? = currentSession

    /**
     * Get the CastContext for UI components (e.g., MediaRouteButton).
     */
    fun getCastContext(): CastContext? = castContext

    /**
     * End the current cast session.
     */
    fun endSession() {
        Log.i(TAG, "endSession() requested")
        sessionManager?.endCurrentSession(true)
    }

    /**
     * Clean up listeners when no longer needed.
     */
    fun release() {
        Log.d(TAG, "release()")
        castContext?.removeCastStateListener(castStateListener)
        sessionManager?.removeSessionManagerListener(sessionManagerListener, CastSession::class.java)
    }
}
