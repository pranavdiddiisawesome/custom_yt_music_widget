package com.pranav.ytmposterwidget.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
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
        const val WIDGET_DEBOUNCE_MS = 180L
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
    private var widgetUpdateJob: Job? = null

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

        // Hydrate from cache first so the widget isn't blank while waiting for YTM.
        serviceScope.launch {
            val current = MediaStateRepository.trackState.value
            if (!current.hasActiveSession && current.title.isBlank() && current.albumArtBitmap == null) {
                TrackCacheStore.load(this@MediaMonitorService)?.let { cached ->
                    MediaStateRepository.updateState(cached)
                    scheduleWidgetUpdate(cached, force = true)
                }
            }
        }

        registerSessionListener()
        refreshActiveSessions()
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
        widgetUpdateJob?.cancel()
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
            persistAndScheduleWidgetUpdate(idleState, forceWidget = true)
        } else {
            serviceScope.launch {
                TrackCacheStore.load(this@MediaMonitorService)?.let { cached ->
                    MediaStateRepository.updateState(cached)
                    scheduleWidgetUpdate(cached, force = true)
                }
            }
        }
    }

    private fun syncStateFromController(controller: MediaController?, reason: String) {
        if (controller == null) {
            transitionToCachedIdleState()
            return
        }

        val metadata = controller.metadata
        val playbackState = controller.playbackState

        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            .orEmpty()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: metadata?.getString(MediaMetadata.METADATA_KEY_AUTHOR)
            .orEmpty()
        val album = metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val albumArt = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

        val rawActions = playbackState?.customActions.orEmpty()
        val customActions = rawActions.map { customAction ->
            val extrasString = formatBundle(customAction.extras)
            CustomActionInfo(
                action = customAction.action,
                name = customAction.name?.toString().orEmpty(),
                extras = extrasString,
                rawExtras = customAction.extras
            )
        }

        logCustomActions(reason, title, customActions)

        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING ||
            playbackState?.state == PlaybackState.STATE_BUFFERING

        val newState = MediaTrackState(
            hasActiveSession = true,
            title = title,
            artist = artist,
            album = album,
            durationMs = durationMs,
            positionMs = playbackState?.position ?: 0L,
            lastPositionUpdateTimeMs = playbackState?.lastPositionUpdateTime ?: 0L,
            playbackSpeed = playbackState?.playbackSpeed ?: 0f,
            isPlaying = isPlaying,
            albumArtBitmap = albumArt,
            availableCustomActions = customActions,
            isLiked = MediaControlsHelper.inferIsLiked(customActions)
        )

        MediaStateRepository.updateController(controller)
        MediaStateRepository.updateState(newState)
        persistAndScheduleWidgetUpdate(newState, forceWidget = false)
    }

    private fun persistAndScheduleWidgetUpdate(state: MediaTrackState, forceWidget: Boolean) {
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

        val posJump = abs(state.positionMs - lastRenderedPositionMs) >= SEEK_REDRAW_DELTA_MS
        val restartedToZero = state.positionMs < 1_500L && lastRenderedPositionMs >= 1_500L
        val shouldUpdateWidget = forceWidget || key != lastWidgetKey || restartedToZero || posJump

        if (shouldUpdateWidget) {
            lastWidgetKey = key
            lastRenderedPositionMs = state.positionMs.coerceAtLeast(0L)
            serviceScope.launch {
                if (state.title.isNotBlank() || state.artist.isNotBlank() || state.albumArtBitmap != null) {
                    TrackCacheStore.save(this@MediaMonitorService, state)
                }
            }
            scheduleWidgetUpdate(state, force = false)
        }
    }

    private fun scheduleWidgetUpdate(state: MediaTrackState, force: Boolean) {
        widgetUpdateJob?.cancel()
        widgetUpdateJob = serviceScope.launch {
            if (!force) {
                delay(WIDGET_DEBOUNCE_MS)
            }
            if (force) {
                lastRenderedPositionMs = state.positionMs.coerceAtLeast(0L)
            }
            YtmPosterWidget.updateAllWidgets(this@MediaMonitorService)
        }
    }

    private fun logCustomActions(
        reason: String,
        title: String,
        actions: List<CustomActionInfo>
    ) {
        if (actions.isEmpty()) {
            Log.d(TAG, "[$reason] Track='$title' -> customActions: (none)")
            return
        }
        Log.d(TAG, "[$reason] Track='$title' -> ${actions.size} customAction(s):")
        actions.forEachIndexed { index, info ->
            Log.d(
                TAG,
                "  [$index] action='${info.action}' | name='${info.name}' | extras=${info.extras}"
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun formatBundle(bundle: Bundle?): String {
        if (bundle == null || bundle.isEmpty) return "{}"
        val entries = bundle.keySet().sorted().joinToString(separator = ", ") { key ->
            "$key=${bundle.get(key)}"
        }
        return "{$entries}"
    }
}
