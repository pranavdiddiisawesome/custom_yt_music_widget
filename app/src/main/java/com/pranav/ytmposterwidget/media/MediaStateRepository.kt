package com.pranav.ytmposterwidget.media

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CustomActionInfo(
    val action: String,
    val name: String,
    val extras: String,
    val rawExtras: Bundle? = null
)

data class MediaTrackState(
    val hasActiveSession: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val lastPositionUpdateTimeMs: Long = 0L,
    val playbackSpeed: Float = 0f,
    val isPlaying: Boolean = false,
    val albumArtBitmap: Bitmap? = null,
    val availableCustomActions: List<CustomActionInfo> = emptyList(),
    val isLiked: Boolean? = null,
    val isShuffleEnabled: Boolean = false,
    val repeatModeLabel: String = "RPT",
    val isRepeatActive: Boolean = false,
    val showRemainingTime: Boolean = false
) {
    /**
     * Computes the estimated current playback position in milliseconds,
     * accounting for elapsed time since the last PlaybackState update when playing.
     */
    fun currentPositionMs(nowElapsedRealtimeMs: Long = SystemClock.elapsedRealtime()): Long {
        if (positionMs == PlaybackState.PLAYBACK_POSITION_UNKNOWN) return 0L
        val base = if (isPlaying && lastPositionUpdateTimeMs > 0L) {
            val delta = (nowElapsedRealtimeMs - lastPositionUpdateTimeMs).coerceAtLeast(0L)
            val speed = if (playbackSpeed > 0f) playbackSpeed else 1f
            positionMs + (delta * speed).toLong()
        } else {
            positionMs
        }
        return if (durationMs > 0L) base.coerceIn(0L, durationMs) else base.coerceAtLeast(0L)
    }
}

object MediaStateRepository {

    private const val TAG_ACTION = "YTM_ACTION"
    private const val TAG_WIDGET = "YTM_WIDGET"
    private const val PREFS_NAME = "ytm_widget_prefs"
    private const val KEY_SHOW_REMAINING_TIME = "show_remaining_time"
    private const val KEY_WIDGET_SIZE_MODE = "widget_size_mode"

    const val SIZE_MODE_BIG = "BIG"
    const val SIZE_MODE_SMALL = "SMALL"

    const val YTM_PACKAGE_NAME = "com.google.android.apps.youtube.music"
    const val YTM_THUMBS_UP_ACTION = "thumbs_up_action"
    const val YTM_SHUFFLE_ACTION = "shuffle_action"
    const val YTM_REPEAT_ACTION = "loop_mode_action"

    private val _trackState = MutableStateFlow(MediaTrackState())
    val trackState: StateFlow<MediaTrackState> = _trackState.asStateFlow()

    val currentState: MediaTrackState
        get() = _trackState.value

    @Volatile
    private var showRemainingTimeCache: Boolean? = null

    @Volatile
    private var widgetSizeModeCache: String? = null

    @Volatile
    var activeController: MediaController? = null
        private set

    fun getWidgetSizeMode(context: Context): String {
        widgetSizeModeCache?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_WIDGET_SIZE_MODE, SIZE_MODE_BIG)
        val normalized = if (saved == SIZE_MODE_SMALL) SIZE_MODE_SMALL else SIZE_MODE_BIG
        widgetSizeModeCache = normalized
        return normalized
    }

    fun setWidgetSizeMode(context: Context, mode: String): String {
        val normalized = if (mode == SIZE_MODE_SMALL) SIZE_MODE_SMALL else SIZE_MODE_BIG
        widgetSizeModeCache = normalized
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_WIDGET_SIZE_MODE, normalized)
            .apply()
        return normalized
    }

    fun isShowRemainingTime(context: Context): Boolean {
        showRemainingTimeCache?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getBoolean(KEY_SHOW_REMAINING_TIME, false)
        showRemainingTimeCache = saved
        return saved
    }

    fun toggleShowRemainingTime(context: Context): Boolean {
        val next = !isShowRemainingTime(context)
        showRemainingTimeCache = next
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHOW_REMAINING_TIME, next)
            .apply()
        _trackState.value = _trackState.value.copy(showRemainingTime = next)
        return next
    }

    fun updateController(controller: MediaController?) {
        activeController = controller
    }

    fun updateState(state: MediaTrackState) {
        val remainingFlag = showRemainingTimeCache ?: state.showRemainingTime
        _trackState.value = state.copy(showRemainingTime = remainingFlag)
    }

    /**
     * Queries MediaSessionManager directly for an active YouTube Music session.
     * Ensures live state is always found even after process death or before a callback fires.
     */
    fun findLiveYtmController(context: Context): MediaController? {
        return runCatching {
            val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return null
            val component = ComponentName(context, MediaMonitorService::class.java)
            manager.getActiveSessions(component).firstOrNull { controller ->
                controller.packageName == YTM_PACKAGE_NAME
            }
        }.onFailure { e ->
            if (e is SecurityException) {
                Log.w(TAG_WIDGET, "findLiveYtmController: missing notification listener permission")
            } else {
                Log.w(TAG_WIDGET, "findLiveYtmController failed", e)
            }
        }.getOrNull()
    }

    /**
     * Reads live metadata + playbackState directly from the active MediaController
     * (or queries MediaSessionManager via [context] if activeController is null)
     * and updates the StateFlow immediately.
     */
    fun refreshFromActiveController(
        context: Context? = null,
        reason: String = "manualRefresh"
    ): MediaTrackState? {
        if (context != null) {
            isShowRemainingTime(context)
        }
        val controller = (if (context != null) findLiveYtmController(context) else null)
            ?: activeController
            ?: return null
        return runCatching {
            syncFromController(controller, reason)
        }.onFailure { e ->
            Log.w(TAG_WIDGET, "refreshFromActiveController($reason) failed", e)
        }.getOrNull()
    }

    /**
     * Extracts a MediaTrackState snapshot from a live MediaController, logs diagnostics
     * to Logcat (YTM_WIDGET and YTM_ACTION), and publishes it immediately.
     */
    fun syncFromController(controller: MediaController, reason: String): MediaTrackState {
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
            CustomActionInfo(
                action = customAction.action,
                name = customAction.name?.toString().orEmpty(),
                extras = formatBundle(customAction.extras),
                rawExtras = customAction.extras
            )
        }

        val stateCode = playbackState?.state ?: PlaybackState.STATE_NONE
        val isPlaying = stateCode == PlaybackState.STATE_PLAYING ||
            stateCode == PlaybackState.STATE_BUFFERING

        val isLiked = MediaControlsHelper.inferIsLiked(customActions, metadata)
        val isShuffleEnabled = MediaControlsHelper.inferShuffleEnabled(customActions)
        val (repeatLabel, isRepeatActive) = MediaControlsHelper.inferRepeatState(customActions)

        logDiagnostics(reason, title, stateCode, isPlaying, isLiked, metadata, customActions)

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
            isLiked = isLiked,
            isShuffleEnabled = isShuffleEnabled,
            repeatModeLabel = repeatLabel,
            isRepeatActive = isRepeatActive,
            showRemainingTime = showRemainingTimeCache ?: _trackState.value.showRemainingTime
        )

        activeController = controller
        _trackState.value = newState
        return newState
    }

    fun clear() {
        activeController = null
        _trackState.value = MediaTrackState()
    }

    private fun logDiagnostics(
        reason: String,
        title: String,
        stateCode: Int,
        isPlaying: Boolean,
        isLiked: Boolean?,
        metadata: MediaMetadata?,
        actions: List<CustomActionInfo>
    ) {
        Log.d(
            TAG_WIDGET,
            "[$reason] title='$title' | playbackState=$stateCode | isPlaying=$isPlaying | isLiked=$isLiked"
        )
        val rating = metadata?.getRating(MediaMetadata.METADATA_KEY_USER_RATING)
            ?: metadata?.getRating(MediaMetadata.METADATA_KEY_RATING)
        Log.d(
            TAG_ACTION,
            "[$reason] Track='$title' | state=$stateCode | isPlaying=$isPlaying | " +
                "isLiked=$isLiked | rating=${rating?.let { "style=${it.ratingStyle},rated=${it.isRated}" } ?: "none"}"
        )
        actions.forEachIndexed { index, info ->
            Log.d(
                TAG_ACTION,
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
