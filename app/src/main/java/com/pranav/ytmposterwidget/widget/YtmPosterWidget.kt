package com.pranav.ytmposterwidget.widget

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.actionStartActivity
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.width
import com.pranav.ytmposterwidget.MainActivity
import com.pranav.ytmposterwidget.data.TrackCacheStore
import com.pranav.ytmposterwidget.media.MediaControlsHelper
import com.pranav.ytmposterwidget.media.MediaStateRepository
import com.pranav.ytmposterwidget.media.MediaTrackState
import com.pranav.ytmposterwidget.render.PosterArtProcessor

private const val WIDGET_BITMAP_WIDTH = 640
private const val WIDGET_BITMAP_HEIGHT = 480

class YtmPosterWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val state = resolveWidgetState(context)
        val rawBitmap = PosterArtProcessor.render(
            context = context,
            state = state,
            displayPositionMs = state.currentPositionMs(),
            width = WIDGET_BITMAP_WIDTH,
            height = WIDGET_BITMAP_HEIGHT
        )
        // Copy to RGB_565 (poster is fully opaque #0B0B0D) to stay comfortably under Binder IPC limits.
        val posterBitmap = rawBitmap.copy(Bitmap.Config.RGB_565, false) ?: rawBitmap
        if (posterBitmap !== rawBitmap) {
            rawBitmap.recycle()
        }

        provideContent {
            PosterWidgetContent(posterBitmap = posterBitmap)
        }
    }

    private suspend fun resolveWidgetState(context: Context): MediaTrackState {
        val live = MediaStateRepository.trackState.value
        if (live.hasActiveSession || live.title.isNotBlank() || live.albumArtBitmap != null) {
            return live
        }
        val cached = TrackCacheStore.load(context)
        if (cached != null) {
            MediaStateRepository.updateState(cached)
            return cached
        }
        return live
    }

    companion object {
        private const val TAG = "YTM_WIDGET"

        suspend fun updateAllWidgets(context: Context) {
            runCatching {
                YtmPosterWidget().updateAll(context.applicationContext)
            }.onFailure { e ->
                Log.w(TAG, "Failed to update Glance widgets", e)
            }
        }
    }
}

@Composable
private fun PosterWidgetContent(posterBitmap: Bitmap) {
    val widgetSize = LocalSize.current
    val (fitW, fitH) = fitAspectRect(
        maxWidth = widgetSize.width,
        maxHeight = widgetSize.height,
        aspect = PosterArtProcessor.POSTER_ASPECT_RATIO
    )

    val headerH = fitH * PosterArtProcessor.HEADER_BOTTOM_RATIO
    val middleTopH = fitH * (PosterArtProcessor.LIKE_HITBOX_TOP_RATIO - PosterArtProcessor.HEADER_BOTTOM_RATIO)
    val likeH = fitH * (PosterArtProcessor.LIKE_HITBOX_BOTTOM_RATIO - PosterArtProcessor.LIKE_HITBOX_TOP_RATIO)
    val controlsH = fitH * (PosterArtProcessor.CONTROLS_BOTTOM_RATIO - PosterArtProcessor.MIDDLE_BOTTOM_RATIO)
    val bottomH = fitH * (1f - PosterArtProcessor.CONTROLS_BOTTOM_RATIO)

    val likeLeftW = fitW * PosterArtProcessor.LIKE_HITBOX_LEFT_RATIO
    val likeW = fitW * (PosterArtProcessor.LIKE_HITBOX_RIGHT_RATIO - PosterArtProcessor.LIKE_HITBOX_LEFT_RATIO)
    val controlCellW = fitW / 3f

    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(androidx.glance.unit.ColorProvider(android.graphics.Color.parseColor("#0B0B0D"))),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = GlanceModifier
                .width(fitW)
                .height(fitH)
        ) {
            // Layer 1: Rendered 4:3 poster bitmap filling the exact aspect-locked rect
            Image(
                provider = ImageProvider(posterBitmap),
                contentDescription = "YTM Poster Widget",
                contentScale = ContentScale.FillBounds,
                modifier = GlanceModifier.fillMaxSize()
            )

            // Layer 2: Invisible clickable hitboxes aligned precisely to PosterArtProcessor ratios
            Column(modifier = GlanceModifier.fillMaxSize()) {
                // Header band (0.000 -> 0.305): tapping opens MainActivity
                Box(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(headerH)
                        .clickable(actionStartActivity<MainActivity>())
                ) {}

                // Upper middle band (0.305 -> 0.620): non-control spacer
                Spacer(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(middleTopH)
                )

                // Middle-right LIKE stamp row (0.620 -> 0.775)
                Row(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(likeH)
                ) {
                    Spacer(
                        modifier = GlanceModifier
                            .width(likeLeftW)
                            .fillMaxHeight()
                    )
                    // Tilted stamp (+ LIKE / LIKED) hitbox
                    Box(
                        modifier = GlanceModifier
                            .width(likeW)
                            .fillMaxHeight()
                            .clickable(actionRunCallback<ToggleLikeAction>())
                    ) {}
                }

                // Control bar (0.775 -> 0.925): |<  |  play/pause  |  >|
                Row(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(controlsH)
                ) {
                    Box(
                        modifier = GlanceModifier
                            .width(controlCellW)
                            .fillMaxHeight()
                            .clickable(actionRunCallback<PreviousOrRestartAction>())
                    ) {}
                    Box(
                        modifier = GlanceModifier
                            .width(controlCellW)
                            .fillMaxHeight()
                            .clickable(actionRunCallback<PlayPauseAction>())
                    ) {}
                    Box(
                        modifier = GlanceModifier
                            .width(controlCellW)
                            .fillMaxHeight()
                            .clickable(actionRunCallback<NextAction>())
                    ) {}
                }

                // Bottom strip (0.925 -> 1.000): bottom-left timestamp resets to 00:00
                Row(
                    modifier = GlanceModifier
                        .fillMaxWidth()
                        .height(bottomH)
                ) {
                    Box(
                        modifier = GlanceModifier
                            .width(fitW * 0.45f)
                            .fillMaxHeight()
                            .clickable(actionRunCallback<RestartAction>())
                    ) {}
                    Spacer(
                        modifier = GlanceModifier
                            .width(fitW * 0.55f)
                            .fillMaxHeight()
                    )
                }
            }
        }
    }
}

private fun fitAspectRect(maxWidth: Dp, maxHeight: Dp, aspect: Float): Pair<Dp, Dp> {
    val w = maxWidth.value.coerceAtLeast(1f)
    val h = maxHeight.value.coerceAtLeast(1f)
    return if (w / h > aspect) {
        (h * aspect).dp to h.dp
    } else {
        w.dp to (w / aspect).dp
    }
}

class PreviousOrRestartAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.previousOrRestart()
    }
}

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.playPause()
    }
}

class NextAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.next()
    }
}

class ToggleLikeAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.toggleLike()
    }
}

class RestartAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.restart()
    }
}
