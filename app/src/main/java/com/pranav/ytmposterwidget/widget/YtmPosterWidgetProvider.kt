package com.pranav.ytmposterwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import android.widget.RemoteViews
import com.pranav.ytmposterwidget.MainActivity
import com.pranav.ytmposterwidget.R
import com.pranav.ytmposterwidget.data.TrackCacheStore
import com.pranav.ytmposterwidget.media.MediaControlsHelper
import com.pranav.ytmposterwidget.media.MediaStateRepository
import com.pranav.ytmposterwidget.media.MediaTrackState
import com.pranav.ytmposterwidget.render.PosterArtProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Standard Android AppWidgetProvider + RemoteViews implementation for the 4x3 YTM Poster Widget.
 * Replaces Jetpack Glance to avoid Android 17 GlanceSessionManager blank/cancellation issues.
 */
class YtmPosterWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        Log.d(TAG, "onUpdate() ids=${appWidgetIds.contentToString()}")
        val appContext = context.applicationContext
        val pendingResult = goAsync()
        widgetScope.launch {
            try {
                renderAndPush(appContext, appWidgetManager, appWidgetIds, reason = "onUpdate")
            } catch (t: Throwable) {
                Log.e(TAG, "onUpdate() FAILED", t)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action in CUSTOM_ACTIONS) {
            Log.d(TAG, "PendingIntent CLICK received: action=$action")
            val appContext = context.applicationContext

            // Ensure active controller is bound before dispatching media commands.
            MediaStateRepository.refreshFromActiveController(appContext, "click_$action")

            var isSeekAction = false
            when (action) {
                ACTION_PREV -> MediaControlsHelper.previousOrRestart()
                ACTION_PLAY_PAUSE -> MediaControlsHelper.playPause()
                ACTION_NEXT -> MediaControlsHelper.next()
                ACTION_LIKE -> MediaControlsHelper.toggleLike()
                ACTION_RESTART -> MediaControlsHelper.restart()
                ACTION_SEEK_FRACTION -> {
                    isSeekAction = true
                    val zone = intent.getIntExtra(EXTRA_SEEK_ZONE, -1)
                    val fraction = intent.getFloatExtra(EXTRA_SEEK_FRACTION, 0f).coerceIn(0f, 1f)
                    val targetMs = MediaControlsHelper.seekToFraction(fraction)
                    Log.d(TAG, "Seek ring tap: zone=$zone fraction=$fraction targetMs=$targetMs")
                    if (targetMs >= 0L) {
                        val current = MediaStateRepository.currentState
                        MediaStateRepository.updateState(
                            current.copy(
                                positionMs = targetMs,
                                lastPositionUpdateTimeMs = SystemClock.elapsedRealtime()
                            )
                        )
                    }
                }
            }

            val pendingResult = goAsync()
            widgetScope.launch {
                try {
                    val manager = AppWidgetManager.getInstance(appContext)
                    val ids = getWidgetIds(appContext, manager)
                    if (ids.isNotEmpty()) {
                        // Immediate refresh (using updated positionMs for seek) + quick follow-up sync.
                        renderAndPush(
                            context = appContext,
                            manager = manager,
                            appWidgetIds = ids,
                            reason = "immediate_$action",
                            preferCurrentState = isSeekAction
                        )
                        val followUpDelay = if (isSeekAction) SEEK_REFRESH_DELAY_MS else POST_ACTION_REFRESH_DELAY_MS
                        delay(followUpDelay)
                        renderAndPush(
                            context = appContext,
                            manager = manager,
                            appWidgetIds = ids,
                            reason = "delayed${followUpDelay}ms_$action"
                        )
                    }
                } finally {
                    pendingResult.finish()
                }
            }
            return
        }

        super.onReceive(context, intent)
    }

    companion object {
        private const val TAG = "YTM_WIDGET"

        // 480x360 RGB_565 = ~337 KB, crisp on Pixel 7 and comfortably under Binder's 1 MB limit.
        private const val WIDGET_BITMAP_WIDTH = 480
        private const val WIDGET_BITMAP_HEIGHT = 360
        private const val POST_ACTION_REFRESH_DELAY_MS = 300L
        private const val SEEK_REFRESH_DELAY_MS = 200L

        const val ACTION_PREV = "com.pranav.ytmposterwidget.action.PREV"
        const val ACTION_PLAY_PAUSE = "com.pranav.ytmposterwidget.action.PLAY_PAUSE"
        const val ACTION_NEXT = "com.pranav.ytmposterwidget.action.NEXT"
        const val ACTION_LIKE = "com.pranav.ytmposterwidget.action.LIKE"
        const val ACTION_RESTART = "com.pranav.ytmposterwidget.action.RESTART"
        const val ACTION_SEEK_FRACTION = "com.pranav.ytmposterwidget.action.SEEK_FRACTION"

        const val EXTRA_SEEK_FRACTION = "fraction"
        const val EXTRA_SEEK_ZONE = "zone"

        private val CUSTOM_ACTIONS = setOf(
            ACTION_PREV,
            ACTION_PLAY_PAUSE,
            ACTION_NEXT,
            ACTION_LIKE,
            ACTION_RESTART,
            ACTION_SEEK_FRACTION
        )

        private val SEEK_ZONE_VIEW_IDS = intArrayOf(
            R.id.hit_seek_0,
            R.id.hit_seek_1,
            R.id.hit_seek_2,
            R.id.hit_seek_3,
            R.id.hit_seek_4,
            R.id.hit_seek_5,
            R.id.hit_seek_6,
            R.id.hit_seek_7
        )

        private val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /**
         * Renders the latest poster Bitmap and pushes RemoteViews to all placed widgets immediately.
         */
        fun updateAll(context: Context, reason: String = "unspecified") {
            val appContext = context.applicationContext
            Log.d(TAG, "updateAll() CALL reason=$reason")
            widgetScope.launch {
                try {
                    val manager = AppWidgetManager.getInstance(appContext)
                    val ids = getWidgetIds(appContext, manager)
                    if (ids.isEmpty()) {
                        Log.d(TAG, "updateAll() SKIP reason=$reason (no widgets placed)")
                        return@launch
                    }
                    renderAndPush(appContext, manager, ids, reason = reason)
                } catch (t: Throwable) {
                    Log.e(TAG, "updateAll() FAILED reason=$reason", t)
                }
            }
        }

        /**
         * Suspend variant for callers already running inside a coroutine scope.
         */
        suspend fun updateAllSuspend(context: Context, reason: String = "unspecified") {
            val appContext = context.applicationContext
            Log.d(TAG, "updateAllSuspend() CALL reason=$reason")
            val manager = AppWidgetManager.getInstance(appContext)
            val ids = getWidgetIds(appContext, manager)
            if (ids.isEmpty()) {
                Log.d(TAG, "updateAllSuspend() SKIP reason=$reason (no widgets placed)")
                return
            }
            renderAndPush(appContext, manager, ids, reason = reason)
        }

        private fun getWidgetIds(context: Context, manager: AppWidgetManager): IntArray {
            val component = ComponentName(context, YtmPosterWidgetProvider::class.java)
            return manager.getAppWidgetIds(component)
        }

        private suspend fun renderAndPush(
            context: Context,
            manager: AppWidgetManager,
            appWidgetIds: IntArray,
            reason: String,
            preferCurrentState: Boolean = false
        ) {
            try {
                val state = resolveWidgetState(context, preferCurrentState)
                Log.d(
                    TAG,
                    "renderAndPush(reason=$reason, ids=${appWidgetIds.contentToString()}): " +
                        "title='${state.title}' isPlaying=${state.isPlaying} isLiked=${state.isLiked} " +
                        "hasSession=${state.hasActiveSession}"
                )

                val rawBitmap = PosterArtProcessor.render(
                    context = context,
                    state = state,
                    displayPositionMs = state.currentPositionMs(),
                    width = WIDGET_BITMAP_WIDTH,
                    height = WIDGET_BITMAP_HEIGHT
                )
                val rgb565 = rawBitmap.copy(Bitmap.Config.RGB_565, false)
                val posterBitmap = if (rgb565 != null) {
                    rawBitmap.recycle()
                    rgb565
                } else {
                    rawBitmap
                }

                Log.d(
                    TAG,
                    "renderAndPush bitmap OK: ${posterBitmap.width}x${posterBitmap.height} " +
                        "config=${posterBitmap.config} bytes=${posterBitmap.allocationByteCount} " +
                        "(${posterBitmap.allocationByteCount / 1024} KB)"
                )

                val views = buildRemoteViews(context, posterBitmap)
                for (id in appWidgetIds) {
                    manager.updateAppWidget(id, views)
                }
                Log.d(TAG, "renderAndPush DONE reason=$reason count=${appWidgetIds.size}")
            } catch (t: Throwable) {
                Log.e(TAG, "renderAndPush FAILED reason=$reason", t)
            }
        }

        private suspend fun resolveWidgetState(
            context: Context,
            preferCurrentState: Boolean = false
        ): MediaTrackState {
            if (!preferCurrentState) {
                MediaStateRepository.refreshFromActiveController(context, "widget_$TAG")?.let { live ->
                    return live
                }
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

        private fun buildRemoteViews(context: Context, posterBitmap: Bitmap): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.ytm_poster_widget)
            views.setImageViewBitmap(R.id.widget_poster_image, posterBitmap)

            // Header band -> open MainActivity
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openAppPendingIntent = PendingIntent.getActivity(
                context,
                100,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.hit_header, openAppPendingIntent)

            // Interactive poster hitboxes -> broadcast PendingIntents to YtmPosterWidgetProvider
            views.setOnClickPendingIntent(R.id.hit_prev, actionPendingIntent(context, ACTION_PREV, 101))
            views.setOnClickPendingIntent(R.id.hit_play_pause, actionPendingIntent(context, ACTION_PLAY_PAUSE, 102))
            views.setOnClickPendingIntent(R.id.hit_next, actionPendingIntent(context, ACTION_NEXT, 103))
            views.setOnClickPendingIntent(R.id.hit_like, actionPendingIntent(context, ACTION_LIKE, 104))
            views.setOnClickPendingIntent(R.id.hit_restart, actionPendingIntent(context, ACTION_RESTART, 105))

            // 8 radial tap-to-seek zones around the 60-tick circular progress ring (clockwise from 12:00)
            SEEK_ZONE_VIEW_IDS.forEachIndexed { zone, viewId ->
                val fraction = zone * 0.125f
                views.setOnClickPendingIntent(
                    viewId,
                    seekPendingIntent(context, zone, fraction, 200 + zone)
                )
            }

            return views
        }

        private fun actionPendingIntent(
            context: Context,
            action: String,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, YtmPosterWidgetProvider::class.java).apply {
                this.action = action
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun seekPendingIntent(
            context: Context,
            zone: Int,
            fraction: Float,
            requestCode: Int
        ): PendingIntent {
            val intent = Intent(context, YtmPosterWidgetProvider::class.java).apply {
                action = ACTION_SEEK_FRACTION
                putExtra(EXTRA_SEEK_ZONE, zone)
                putExtra(EXTRA_SEEK_FRACTION, fraction)
            }
            return PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
