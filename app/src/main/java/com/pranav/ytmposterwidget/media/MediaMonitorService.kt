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

class MediaMonitorService : NotificationListenerService() {

    private companion object {
        const val TAG = "YTM_ACTION"
    }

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
            syncStateFromController(currentController, reason = "onMetadataChanged")
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            syncStateFromController(currentController, reason = "onPlaybackStateChanged")
        }

        override fun onSessionDestroyed() {
            Log.d(TAG, "YouTube Music MediaSession destroyed")
            detachCurrentController()
            MediaStateRepository.clear()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.d(TAG, "NotificationListener connected")
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        registerSessionListener()
        refreshActiveSessions()
    }

    override fun onListenerDisconnected() {
        Log.d(TAG, "NotificationListener disconnected")
        unregisterSessionListener()
        detachCurrentController()
        MediaStateRepository.clear()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        unregisterSessionListener()
        detachCurrentController()
        MediaStateRepository.clear()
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
            MediaStateRepository.clear()
        }
    }

    private fun handleActiveSessions(controllers: List<MediaController>?) {
        val ytmController = controllers?.firstOrNull { controller ->
            controller.packageName == MediaStateRepository.YTM_PACKAGE_NAME
        }

        if (ytmController == null) {
            if (currentController != null) {
                Log.d(TAG, "No active YouTube Music session found")
                detachCurrentController()
                MediaStateRepository.clear()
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

    private fun syncStateFromController(controller: MediaController?, reason: String) {
        if (controller == null) {
            MediaStateRepository.clear()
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
