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
import com.pranav.ytmposterwidget.widget.YtmPosterWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

class MediaMonitorService : NotificationListenerService() {

    private companion object {
        const val TAG = "YTM_ACTION"
        const val POSITION_DEBOUNCE_MS = 200L
        const val SEEK_REDRAW_DELTA_MS = 3_000L
    }

    private data class WidgetRenderKey(
        val hasActiveSession: Boolean,
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val isPlaying: Boolean,
        val isLiked: Boolean?,
        val artGenerationId: Int
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSessionManager: MediaSessionManager? = null
    private var currentController: MediaController? = null
    private var isListenerRegistered = false

    private var lastWidgetKey: WidgetRenderKey? = null
    private var lastRenderedPositionMs: Long = 0L
    private var positionUpdateJob: Job? = null

    private val componentName by lazy {
        ComponentName(this, MediaMonitorService::class.java)
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            handleActiveSessions(controllers)
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            syncStateFromController(currentController, reason = "onMetadataChanged")
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            syncStateFromController(currentController, reason = "onPlaybackStateChanged")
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

        // Check for live YouTube Music sessions FIRST so live state always wins over cache.
        registerSessionListener()
        refreshActiveSessions()

        // Only hydrate from offline cache if no live YTM session is active AFTER load completes.
        if (currentController == null) {
            serviceScope.launch {
                val cached = TrackCacheStore.load(this@MediaMonitorService) ?: return@launch
                if (currentController == null && !MediaStateRepository.trackState.value.hasActiveSession) {
                    MediaStateRepository.updateState(cached)
                    lastRenderedPositionMs = cached.positionMs.coerceAtLeast(0L)
                    YtmPosterWidget.updateAllWidgets(this@MediaMonitorService)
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
        positionUpdateJob?.cancel()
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

        val isSameSession = currentController?.sessionToken == ytmController.sessionToken
        if (!isSameSession) {
            detachCurrentController()
            currentController = ytmController
            ytmController.registerCallback(controllerCallback, mainHandler)
            MediaStateRepository.updateController(ytmController)
            Log.d(TAG, "Attached to YouTube Music session: token=${ytmController.sessionToken}")
        }

        syncStateFromController(ytmController, reason = "activeSessionsChanged")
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

    /**
     * When YouTube Music closes, keep displaying the last cached track/poster
     * instead of wiping the widget to a blank state.
     */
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
            persistAndUpdateWidget(idleState, forceImmediate = true)
        } else {
            serviceScope.launch {
                val cached = TrackCacheStore.load(this@MediaMonitorService) ?: return@launch
                if (currentController == null && !MediaStateRepository.trackState.value.hasActiveSession) {
                    MediaStateRepository.updateState(cached)
                    lastRenderedPositionMs = cached.positionMs.coerceAtLeast(0L)
                    YtmPosterWidget.updateAllWidgets(this@MediaMonitorService)
                }
            }
        }
    }

    private fun syncStateFromController(controller: MediaController?, reason: String) {
        if (controller == null) {
            transitionToCachedIdleState()
            return
        }
        val newState = MediaStateRepository.syncFromController(controller, reason)
        persistAndUpdateWidget(newState, forceImmediate = false)
    }

    private fun persistAndUpdateWidget(state: MediaTrackState, forceImmediate: Boolean) {
        val key = WidgetRenderKey(
            hasActiveSession = state.hasActiveSession,
            title = state.title,
            artist = state.artist,
            album = state.album,
            durationMs = state.durationMs,
            isPlaying = state.isPlaying,
            isLiked = state.isLiked,
            artGenerationId = state.albumArtBitmap?.generationId ?: 0
        )

        val meaningfulChange = forceImmediate || key != lastWidgetKey
        if (meaningfulChange) {
            lastWidgetKey = key
            lastRenderedPositionMs = state.positionMs.coerceAtLeast(0L)
            positionUpdateJob?.cancel()
            // Never drop/throttle meaningful state changes (play/pause, like, track, art).
            serviceScope.launch {
                if (state.title.isNotBlank() || state.artist.isNotBlank() || state.albumArtBitmap != null) {
                    TrackCacheStore.save(this@MediaMonitorService, state)
                }
                YtmPosterWidget.updateAllWidgets(this@MediaMonitorService)
            }
            return
        }

        val posJump = abs(state.positionMs - lastRenderedPositionMs) >= SEEK_REDRAW_DELTA_MS
        val restartedToZero = state.positionMs < 1_500L && lastRenderedPositionMs >= 1_500L
        if (restartedToZero || posJump) {
            lastRenderedPositionMs = state.positionMs.coerceAtLeast(0L)
            positionUpdateJob?.cancel()
            positionUpdateJob = serviceScope.launch {
                delay(POSITION_DEBOUNCE_MS)
                YtmPosterWidget.updateAllWidgets(this@MediaMonitorService)
            }
        }
    }
}
