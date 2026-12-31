package com.pranav.ytmposterwidget.media

import android.media.session.MediaController
import android.media.session.PlaybackState
import android.util.Log

object MediaControlsHelper {

    private const val TAG = "YTM_ACTION"
    private const val RESTART_THRESHOLD_MS = 3_000L
    const val ACTION_THUMBS_UP = MediaStateRepository.YTM_THUMBS_UP_ACTION
    const val ACTION_SHUFFLE = MediaStateRepository.YTM_SHUFFLE_ACTION
    const val ACTION_REPEAT = MediaStateRepository.YTM_REPEAT_ACTION

    private fun controller(): MediaController? = MediaStateRepository.activeController

    /**
     * Toggles play/pause on the active YouTube Music MediaController.
     */
    fun playPause() {
        val mediaController = controller() ?: return
        val state = mediaController.playbackState?.state
        val isPlaying = state == PlaybackState.STATE_PLAYING ||
            state == PlaybackState.STATE_BUFFERING ||
            state == PlaybackState.STATE_FAST_FORWARDING ||
            state == PlaybackState.STATE_REWINDING
        if (isPlaying) {
            mediaController.transportControls.pause()
        } else {
            mediaController.transportControls.play()
        }
    }

    /**
     * Skips to the next track.
     */
    fun next() {
        controller()?.transportControls?.skipToNext()
    }

    /**
     * Restarts the current track if elapsed position > 3000ms; otherwise skips to previous.
     */
    fun previousOrRestart() {
        val mediaController = controller() ?: return
        val currentPos = MediaStateRepository.trackState.value.currentPositionMs()
        if (currentPos > RESTART_THRESHOLD_MS) {
            mediaController.transportControls.seekTo(0L)
        } else {
            mediaController.transportControls.skipToPrevious()
        }
    }

    /**
     * Force-seeks the current track back to 00:00.
     */
    fun restart() {
        controller()?.transportControls?.seekTo(0L)
    }

    /**
     * Seeks to a normalized fraction [0f..1f] of the current track's duration.
     * Returns the target position in ms, or -1L if no controller/duration is available.
     */
    fun seekToFraction(fraction: Float): Long {
        val mediaController = controller() ?: return -1L
        val durationMs = MediaStateRepository.currentState.durationMs.takeIf { it > 0L }
            ?: mediaController.metadata
                ?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION)
                ?.coerceAtLeast(0L)
            ?: 0L
        if (durationMs <= 0L) return -1L
        val targetMs = (durationMs * fraction.coerceIn(0f, 1f)).toLong()
        mediaController.transportControls.seekTo(targetMs)
        return targetMs
    }

    /**
     * Finds the matching thumbs-up / like CustomAction exposed by YouTube Music
     * and invokes transportControls.sendCustomAction().
     *
     * Returns true if a matching action was found and sent, false otherwise.
     */
    fun toggleLike(): Boolean {
        val mediaController = controller() ?: return false
        val customActions = mediaController.playbackState?.customActions.orEmpty()
        val match = findLikeAction(customActions)
        if (match == null) {
            Log.w(TAG, "toggleLike(): no matching like/thumbs-up custom action found in ${customActions.map { it.action }}")
            return false
        }
        Log.d(TAG, "toggleLike(): sending custom action='${match.action}', name='${match.name}', extras=${match.extras}")
        mediaController.transportControls.sendCustomAction(match.action, match.extras)
        return true
    }

    /**
     * Matches YouTube Music's verified thumbs_up_action ID first,
     * falling back to fuzzy thumbs-up / like matching while excluding dislike.
     */
    internal fun findLikeAction(actions: List<PlaybackState.CustomAction>): PlaybackState.CustomAction? {
        actions.firstOrNull { it.action == ACTION_THUMBS_UP }?.let { return it }
        return actions.firstOrNull { isLikeAction(it.action, it.name?.toString().orEmpty()) }
    }

    internal fun isLikeAction(action: String, name: String): Boolean {
        if (action == ACTION_THUMBS_UP) return true
        val combined = "${action.lowercase()} ${name.lowercase()}"
        val isDislike = combined.contains("dislike") ||
            combined.contains("thumbs_down") ||
            combined.contains("thumb_down") ||
            combined.contains("thumbs down") ||
            combined.contains("thumb down")
        if (isDislike) return false

        return combined.contains("like") ||
            combined.contains("thumbs_up") ||
            combined.contains("thumb_up") ||
            combined.contains("thumbs up") ||
            combined.contains("thumb up")
    }

    /**
     * Infers whether the current track is liked from MediaMetadata ratings (if provided)
     * and YouTube Music's thumbs_up_action label/action strings.
     * Returns null when no like signal can be determined.
     */
    internal fun inferIsLiked(
        actions: List<CustomActionInfo>,
        metadata: android.media.MediaMetadata? = null
    ): Boolean? {
        // 1. Prefer explicit rating metadata when present
        val rating = metadata?.getRating(android.media.MediaMetadata.METADATA_KEY_USER_RATING)
            ?: metadata?.getRating(android.media.MediaMetadata.METADATA_KEY_RATING)
        if (rating != null && rating.isRated) {
            when (rating.ratingStyle) {
                android.media.Rating.RATING_THUMB_UP_DOWN -> return rating.isThumbUp
                android.media.Rating.RATING_HEART -> return rating.hasHeart()
            }
        }

        // 2. Check custom action labels (thumbs_up_action)
        val likeAction = actions.firstOrNull { isLikeAction(it.action, it.name) } ?: return null
        val nameLower = likeAction.name.lowercase().trim()
        val actionLower = likeAction.action.lowercase().trim()
        val combined = "$actionLower $nameLower"
        return when {
            combined.contains("remove_like") ||
                combined.contains("remove like") ||
                combined.contains("unlike") ||
                combined.contains("remove from liked") ||
                combined.contains("un-like") ||
                combined.contains("unheart") ||
                combined.contains("selected") ||
                (nameLower.contains("liked") && !nameLower.contains("not liked")) ||
                (actionLower.contains("liked") && !actionLower.contains("not_liked")) -> true
            combined.contains("add_like") ||
                combined.contains("like") ||
                combined.contains("thumbs_up") ||
                combined.contains("thumb_up") -> false
            else -> null
        }
    }

    /**
     * Toggles YouTube Music shuffle via confirmed customAction "shuffle_action".
     */
    fun toggleShuffle(): Boolean {
        val mediaController = controller() ?: return false
        val customActions = mediaController.playbackState?.customActions.orEmpty()
        val match = customActions.firstOrNull { it.action == ACTION_SHUFFLE }
            ?: customActions.firstOrNull { it.action.lowercase().contains("shuffle") }
        if (match == null) {
            Log.w(TAG, "toggleShuffle(): no shuffle_action found in ${customActions.map { it.action }}")
            return false
        }
        Log.d(TAG, "toggleShuffle(): sending action='${match.action}', name='${match.name}'")
        mediaController.transportControls.sendCustomAction(match.action, match.extras)
        return true
    }

    /**
     * Cycles YouTube Music repeat mode via confirmed customAction "loop_mode_action".
     */
    fun toggleRepeat(): Boolean {
        val mediaController = controller() ?: return false
        val customActions = mediaController.playbackState?.customActions.orEmpty()
        val match = customActions.firstOrNull { it.action == ACTION_REPEAT }
            ?: customActions.firstOrNull {
                val lower = it.action.lowercase()
                lower.contains("loop") || lower.contains("repeat")
            }
        if (match == null) {
            Log.w(TAG, "toggleRepeat(): no loop_mode_action found in ${customActions.map { it.action }}")
            return false
        }
        Log.d(TAG, "toggleRepeat(): sending action='${match.action}', name='${match.name}'")
        mediaController.transportControls.sendCustomAction(match.action, match.extras)
        return true
    }

    /**
     * Infers whether shuffle is currently active from YouTube Music's shuffle_action label.
     * Example labels: "Shuffle off" -> false, "Shuffle on" / "Shuffle" -> true.
     */
    internal fun inferShuffleEnabled(actions: List<CustomActionInfo>): Boolean {
        val action = actions.firstOrNull { it.action == ACTION_SHUFFLE }
            ?: actions.firstOrNull { it.action.lowercase().contains("shuffle") }
            ?: return false
        val name = action.name.lowercase().trim()
        if (name.contains("off") || name.contains("disabled") || name.contains("turn on")) {
            return false
        }
        return name.contains("on") || name.contains("enabled") || name.contains("active")
    }

    /**
     * Infers compact repeat stamp label ("RPT", "RPT 1", "RPT ALL") and active flag
     * from YouTube Music's loop_mode_action label.
     */
    internal fun inferRepeatState(actions: List<CustomActionInfo>): Pair<String, Boolean> {
        val action = actions.firstOrNull { it.action == ACTION_REPEAT }
            ?: actions.firstOrNull {
                val lower = it.action.lowercase()
                lower.contains("loop") || lower.contains("repeat")
            }
            ?: return "RPT" to false
        val name = action.name.lowercase().trim()
        return when {
            name.contains("off") || name.contains("none") -> "RPT" to false
            name.contains("one") || name.contains("1") || name.contains("single") || name.contains("track") -> "RPT 1" to true
            name.contains("all") || name.contains("playlist") || name.contains("queue") || name.contains("on") -> "RPT ALL" to true
            else -> "RPT" to false
        }
    }
}
