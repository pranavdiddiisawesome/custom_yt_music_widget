package com.pranav.ytmposterwidget.widget

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.pranav.ytmposterwidget.MainActivity
import com.pranav.ytmposterwidget.data.TrackCacheStore
import com.pranav.ytmposterwidget.media.MediaControlsHelper
import com.pranav.ytmposterwidget.media.MediaStateRepository
import com.pranav.ytmposterwidget.media.MediaTrackState
import com.pranav.ytmposterwidget.render.PosterArtProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// 480x360 RGB_565 = ~337 KB, crisp for 4x3 widget and safely under Binder's 1 MB IPC limit.
private const val WIDGET_BITMAP_WIDTH = 480
private const val WIDGET_BITMAP_HEIGHT = 360
private const val POST_ACTION_REFRESH_DELAY_MS = 250L

private val POSTER_BG_COLOR = Color(0xFF0B0B0D)
private val ERROR_BG_COLOR = Color(0xFF2B0E0E)
private val ERROR_TEXT_COLOR = Color(0xFFFFFFFF)
private val ERROR_ACCENT_COLOR = Color(0xFFFFB4AB)

class YtmPosterWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Single

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        Log.d(TAG, "provideGlance() START id=$id")

        var renderedBitmap: Bitmap? = null
        var errorSummary: String? = null

        try {
            val state = resolveWidgetState(context)
            Log.d(
                TAG,
                "provideGlance(id=$id) state: title='${state.title}' artist='${state.artist}' " +
                    "hasSession=${state.hasActiveSession} isPlaying=${state.isPlaying} " +
                    "isLiked=${state.isLiked} hasArt=${state.albumArtBitmap != null}"
            )

            val rawBitmap = PosterArtProcessor.render(
                context = context,
                state = state,
                displayPositionMs = state.currentPositionMs(),
                width = WIDGET_BITMAP_WIDTH,
                height = WIDGET_BITMAP_HEIGHT
            )

            val rgb565 = rawBitmap.copy(Bitmap.Config.RGB_565, false)
            val finalBitmap = if (rgb565 != null) {
                rawBitmap.recycle()
                rgb565
            } else {
                Log.w(TAG, "provideGlance(id=$id): RGB_565 copy returned null; using raw ARGB_8888 bitmap")
                rawBitmap
            }

            if (finalBitmap.isRecycled || finalBitmap.width <= 0 || finalBitmap.height <= 0 || finalBitmap.allocationByteCount <= 0) {
                errorSummary = "IllegalStateException: Rendered bitmap invalid " +
                    "(recycled=${finalBitmap.isRecycled}, ${finalBitmap.width}x${finalBitmap.height}, " +
                    "bytes=${finalBitmap.allocationByteCount})"
                Log.e(TAG, "provideGlance(id=$id): $errorSummary")
            } else {
                Log.d(
                    TAG,
                    "provideGlance(id=$id) bitmap OK: ${finalBitmap.width}x${finalBitmap.height} " +
                        "config=${finalBitmap.config} bytes=${finalBitmap.allocationByteCount} " +
                        "(${finalBitmap.allocationByteCount / 1024} KB) recycled=${finalBitmap.isRecycled}"
                )
                renderedBitmap = finalBitmap
            }
        } catch (t: Throwable) {
            errorSummary = "${t::class.java.simpleName}: ${t.message ?: "(no message)"}"
            Log.e(TAG, "provideGlance(id=$id) FAILED: $errorSummary", t)
        }

        val bitmapToShow = renderedBitmap
        val errorToShow = errorSummary

        try {
            provideContent {
                if (bitmapToShow != null && !bitmapToShow.isRecycled) {
                    PosterWidgetContent(posterBitmap = bitmapToShow)
                } else {
                    PosterErrorContent(errorText = errorToShow ?: "Unknown error: poster bitmap was null")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "provideGlance(id=$id) provideContent() FAILED", t)
            throw t
        }
    }

    /**
     * Reads live MediaController state first, then MediaStateRepository.currentState,
     * falling back to persisted TrackCacheStore only if no live/in-memory track is available.
     */
    private suspend fun resolveWidgetState(context: Context): MediaTrackState {
        MediaStateRepository.refreshFromActiveController(context, "widgetProvideGlance")?.let { live ->
            return live
        }
        val current = MediaStateRepository.currentState
        if (current.hasActiveSession || current.title.isNotBlank() || current.albumArtBitmap != null) {
            return current
        }
        val cached = TrackCacheStore.load(context)
        if (cached != null) {
            MediaStateRepository.updateState(cached)
            return cached
        }
        return current
    }

    companion object {
        private const val TAG = "YTM_WIDGET"

        suspend fun updateAllWidgets(context: Context, reason: String = "unspecified") {
            withContext(Dispatchers.IO) {
                Log.d(TAG, "updateAll() CALL reason=$reason")
                try {
                    YtmPosterWidget().updateAll(context.applicationContext)
                    Log.d(TAG, "updateAll() DONE reason=$reason")
                } catch (t: Throwable) {
                    Log.e(TAG, "updateAll() FAILED reason=$reason", t)
                }
            }
        }

        suspend fun refreshAfterAction(context: Context, actionName: String) {
            MediaStateRepository.refreshFromActiveController(context, "immediate_$actionName")
            updateAllWidgets(context, "immediate_$actionName")
            delay(POST_ACTION_REFRESH_DELAY_MS)
            MediaStateRepository.refreshFromActiveController(context, "after_$actionName")
            updateAllWidgets(context, "after_$actionName")
        }
    }
}

@Composable
private fun PosterErrorContent(errorText: String) {
    Column(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(ColorProvider(ERROR_BG_COLOR))
            .padding(12.dp)
            .clickable(actionStartActivity<MainActivity>()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            text = "YTM WIDGET RENDER ERROR",
            style = TextStyle(
                color = ColorProvider(ERROR_ACCENT_COLOR),
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp
            )
        )
        Spacer(modifier = GlanceModifier.height(6.dp))
        Text(
            text = errorText,
            style = TextStyle(
                color = ColorProvider(ERROR_TEXT_COLOR),
                fontSize = 11.sp
            )
        )
        Spacer(modifier = GlanceModifier.height(6.dp))
        Text(
            text = "Tap to open app",
            style = TextStyle(
                color = ColorProvider(ERROR_ACCENT_COLOR),
                fontSize = 10.sp
            )
        )
    }
}

@Composable
private fun PosterWidgetContent(posterBitmap: Bitmap) {
    val widgetSize = LocalSize.current
    val fullW: Dp = if (widgetSize.width.value > 1f && widgetSize.width.value.isFinite()) {
        widgetSize.width
    } else {
        320.dp
    }
    val fullH: Dp = if (widgetSize.height.value > 1f && widgetSize.height.value.isFinite()) {
        widgetSize.height
    } else {
        240.dp
    }

    val insetX = (fullW.value * 0.04f).coerceAtLeast(1f).dp
    val insetY = (fullH.value * 0.04f).coerceAtLeast(1f).dp
    val innerW = (fullW.value * 0.92f).coerceAtLeast(10f).dp
    val innerH = (fullH.value * 0.92f).coerceAtLeast(10f).dp

    val headerH = (innerH.value * PosterArtProcessor.HEADER_BOTTOM_RATIO).coerceAtLeast(1f).dp
    val middleTopH = (innerH.value * (PosterArtProcessor.LIKE_HITBOX_TOP_RATIO - PosterArtProcessor.HEADER_BOTTOM_RATIO)).coerceAtLeast(1f).dp
    val likeH = (innerH.value * (PosterArtProcessor.LIKE_HITBOX_BOTTOM_RATIO - PosterArtProcessor.LIKE_HITBOX_TOP_RATIO)).coerceAtLeast(1f).dp
    val controlsH = (innerH.value * (PosterArtProcessor.CONTROLS_BOTTOM_RATIO - PosterArtProcessor.MIDDLE_BOTTOM_RATIO)).coerceAtLeast(1f).dp
    val bottomH = (innerH.value * (1f - PosterArtProcessor.CONTROLS_BOTTOM_RATIO)).coerceAtLeast(1f).dp

    val likeLeftW = (innerW.value * PosterArtProcessor.LIKE_HITBOX_LEFT_RATIO).coerceAtLeast(1f).dp
    val likeW = (innerW.value * (PosterArtProcessor.LIKE_HITBOX_RIGHT_RATIO - PosterArtProcessor.LIKE_HITBOX_LEFT_RATIO)).coerceAtLeast(1f).dp
    val controlCellW = (innerW.value / 3f).coerceAtLeast(1f).dp
    val restartW = (innerW.value * 0.45f).coerceAtLeast(1f).dp
    val rightBottomW = (innerW.value * 0.55f).coerceAtLeast(1f).dp

    Box(
        modifier = GlanceModifier
            .fillMaxSize()
            .background(ColorProvider(POSTER_BG_COLOR))
    ) {
        // Layer 1: Rendered 480x360 RGB_565 poster bitmap filling the entire widget bounds.
        Image(
            provider = ImageProvider(posterBitmap),
            contentDescription = "YTM Poster Widget",
            contentScale = ContentScale.FillBounds,
            modifier = GlanceModifier.fillMaxSize()
        )

        // Layer 2: Invisible clickable hitboxes aligned inside the 4% safe inset.
        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = insetX, vertical = insetY)
        ) {
            // Header band: tap to open MainActivity
            Box(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .height(headerH)
                    .clickable(actionStartActivity<MainActivity>())
            ) {
                Spacer(GlanceModifier.fillMaxSize())
            }

            // Upper middle spacer
            Spacer(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .height(middleTopH)
            )

            // Middle-right LIKE stamp row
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
                Box(
                    modifier = GlanceModifier
                        .width(likeW)
                        .fillMaxHeight()
                        .clickable(actionRunCallback<ToggleLikeAction>())
                ) {
                    Spacer(GlanceModifier.fillMaxSize())
                }
            }

            // Control bar: |<  |  play/pause  |  >|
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
                ) {
                    Spacer(GlanceModifier.fillMaxSize())
                }
                Box(
                    modifier = GlanceModifier
                        .width(controlCellW)
                        .fillMaxHeight()
                        .clickable(actionRunCallback<PlayPauseAction>())
                ) {
                    Spacer(GlanceModifier.fillMaxSize())
                }
                Box(
                    modifier = GlanceModifier
                        .width(controlCellW)
                        .fillMaxHeight()
                        .clickable(actionRunCallback<NextAction>())
                ) {
                    Spacer(GlanceModifier.fillMaxSize())
                }
            }

            // Bottom strip: left timestamp resets to 00:00
            Row(
                modifier = GlanceModifier
                    .fillMaxWidth()
                    .height(bottomH)
            ) {
                Box(
                    modifier = GlanceModifier
                        .width(restartW)
                        .fillMaxHeight()
                        .clickable(actionRunCallback<RestartAction>())
                ) {
                    Spacer(GlanceModifier.fillMaxSize())
                }
                Spacer(
                    modifier = GlanceModifier
                        .width(rightBottomW)
                        .fillMaxHeight()
                )
            }
        }
    }
}

class PreviousOrRestartAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.previousOrRestart()
        YtmPosterWidget.refreshAfterAction(context, "previousOrRestart")
    }
}

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.playPause()
        YtmPosterWidget.refreshAfterAction(context, "playPause")
    }
}

class NextAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.next()
        YtmPosterWidget.refreshAfterAction(context, "next")
    }
}

class ToggleLikeAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.toggleLike()
        YtmPosterWidget.refreshAfterAction(context, "toggleLike")
    }
}

class RestartAction : ActionCallback {
    override suspend fun onAction(
        context: Context,
        glanceId: GlanceId,
        parameters: ActionParameters
    ) {
        MediaControlsHelper.restart()
        YtmPosterWidget.refreshAfterAction(context, "restart")
    }
}
