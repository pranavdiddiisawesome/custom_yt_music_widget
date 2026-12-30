package com.pranav.ytmposterwidget.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.util.Log
import com.pranav.ytmposterwidget.data.TrackCacheStore
import com.pranav.ytmposterwidget.widget.YtmPosterWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MediaMonitorService : NotificationListenerService() {

    private companion object {
        const val TAG = "YTM_WIDGET"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSessionManager: MediaSessionManager? = null
    private var currentController: MediaController? = null
    private var isListenerRegistered = false

    private val componentName by lazy {
        ComponentName(this, MediaMonitorService::class.java)
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            handleActiveSessions(controllers)
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            val controller = currentController
            if (controller != null) {
                val state = MediaStateRepository.syncFromController(controller, "onMetadataChanged")
                persistAndForceUpdateWidget(state, "onMetadataChanged")
            }
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val controller = currentController
            if (controller != null) {
                val trackState = MediaStateRepository.syncFromController(controller, "onPlaybackStateChanged")
                persistAndForceUpdateWidget(trackState, "onPlaybackStateChanged")
            }
        }

        override fun onSessionDestroyed() {
            Log.d(TAG, "YouTube Music MediaSession destroyed")
            detachCurrentController()
            transitionToCachedIdleState()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "NotificationListener connected")
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager

        // Always bind to live YouTube Music sessions first so cache never overrides active playback.
        registerSessionListener()
        refreshActiveSessions()

        if (currentController == null) {
            serviceScope.launch {
                val cached = TrackCacheStore.load(this@MediaMonitorService) ?: return@launch
                if (MediaStateRepository.findLiveYtmController(this@MediaMonitorService) == null &&
                    !MediaStateRepository.trackState.value.hasActiveSession
                ) {
                    MediaStateRepository.updateState(cached)
                    YtmPosterWidgetProvider.updateAllSuspend(this@MediaMonitorService)
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        Log.d(TAG, "NotificationListener disconnected")
        unregisterSessionListener()
        detachCurrentController()
        transitionToCachedIdleState()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        unregisterSessionListener()
        detachCurrentController()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun registerSessionListener() {
        val manager = mediaSessionManager ?: return
        if (isListenerRegistered) return
        try {
            manager.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                componentName,
                mainHandler
            )
            isListenerRegistered = true
        } catch (e: SecurityException) {
            Log.w(TAG, "Missing notification listener access while registering session listener", e)
        }
    }

    private fun unregisterSessionListener() {
        val manager = mediaSessionManager ?: return
        if (!isListenerRegistered) return
        try {
            manager.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to unregister session listener", e)
        } finally {
            isListenerRegistered = false
        }
    }

    private fun refreshActiveSessions() {
        val manager = mediaSessionManager ?: return
        try {
            val controllers = manager.getActiveSessions(componentName)
            handleActiveSessions(controllers)
        } catch (e: SecurityException) {
            Log.w(TAG, "Missing notification listener access while fetching active sessions", e)
            detachCurrentController()
            transitionToCachedIdleState()
        }
    }

    private fun handleActiveSessions(controllers: List<MediaController>?) {
        val ytmController = controllers?.firstOrNull { controller ->
            controller.packageName == MediaStateRepository.YTM_PACKAGE_NAME
        }

        if (ytmController == null) {
            if (currentController != null) {
                Log.d(TAG, "No active YouTube Music session found — falling back to cached track")
                detachCurrentController()
                transitionToCachedIdleState()
            }
            return
        }

        val isSameToken = currentController?.sessionToken == ytmController.sessionToken
        if (!isSameToken) {
            Log.d(TAG, "Re-binding to YouTube Music session token=${ytmController.sessionToken}")
            detachCurrentController()
            currentController = ytmController
            ytmController.registerCallback(controllerCallback, mainHandler)
            MediaStateRepository.updateController(ytmController)
        }

        val state = MediaStateRepository.syncFromController(ytmController, "activeSessionsChanged")
        persistAndForceUpdateWidget(state, "activeSessionsChanged")
    }

    private fun detachCurrentController() {
        currentController?.let { controller ->
            try {
                controller.unregisterCallback(controllerCallback)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to unregister MediaController callback", e)
            }
        }
        currentController = null
    }

    private fun transitionToCachedIdleState() {
        MediaStateRepository.updateController(null)
        val previous = MediaStateRepository.trackState.value
        if (previous.title.isNotBlank() || previous.artist.isNotBlank() || previous.albumArtBitmap != null) {
            val idleState = previous.copy(
                hasActiveSession = false,
                isPlaying = false,
                playbackSpeed = 0f,
                lastPositionUpdateTimeMs = 0L,
                availableCustomActions = emptyList()
            )
            MediaStateRepository.updateState(idleState)
            persistAndForceUpdateWidget(idleState, "cachedIdleTransition")
        } else {
            serviceScope.launch {
                val cached = TrackCacheStore.load(this@MediaMonitorService) ?: return@launch
                if (MediaStateRepository.findLiveYtmController(this@MediaMonitorService) == null &&
                    !MediaStateRepository.trackState.value.hasActiveSession
                ) {
                    MediaStateRepository.updateState(cached)
                    YtmPosterWidgetProvider.updateAllSuspend(this@MediaMonitorService, "cachedIdleLoad")
                }
            }
        }
    }

    private fun persistAndForceUpdateWidget(state: MediaTrackState, reason: String) {
        serviceScope.launch {
            if (state.title.isNotBlank() || state.artist.isNotBlank() || state.albumArtBitmap != null) {
                TrackCacheStore.save(this@MediaMonitorService, state)
            }
            YtmPosterWidgetProvider.updateAllSuspend(applicationContext, reason)
        }
    }
}
