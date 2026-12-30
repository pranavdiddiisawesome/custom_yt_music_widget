package com.pranav.ytmposterwidget.media

import android.graphics.Bitmap
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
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
    val isLiked: Boolean? = null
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

    const val YTM_PACKAGE_NAME = "com.google.android.apps.youtube.music"
    const val YTM_THUMBS_UP_ACTION = "thumbs_up_action"

    private val _trackState = MutableStateFlow(MediaTrackState())
    val trackState: StateFlow<MediaTrackState> = _trackState.asStateFlow()

    @Volatile
    var activeController: MediaController? = null
        private set

    fun updateController(controller: MediaController?) {
        activeController = controller
    }

    fun updateState(state: MediaTrackState) {
        _trackState.value = state
    }

    fun clear() {
        activeController = null
        _trackState.value = MediaTrackState()
    }
}
