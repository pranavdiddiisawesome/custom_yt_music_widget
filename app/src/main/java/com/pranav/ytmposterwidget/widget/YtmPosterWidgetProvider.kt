package com.pranav.ytmposterwidget.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.RemoteViews
import androidx.core.content.FileProvider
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
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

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

            var preferCurrent = false
            var followUpDelayMs = POST_ACTION_REFRESH_DELAY_MS
            var needsFollowUp = true

            when (action) {
                ACTION_PREV -> MediaControlsHelper.previousOrRestart()
                ACTION_PLAY_PAUSE -> MediaControlsHelper.playPause()
                ACTION_NEXT -> MediaControlsHelper.next()
                ACTION_LIKE -> MediaControlsHelper.toggleLike()
                ACTION_RESTART -> MediaControlsHelper.restart()
                ACTION_TOGGLE_SHUFFLE -> {
                    val sent = MediaControlsHelper.toggleShuffle()
                    Log.d(TAG, "Shuffle toggle tap: sent=$sent")
                    followUpDelayMs = SHUFFLE_REPEAT_REFRESH_DELAY_MS
                }
                ACTION_TOGGLE_REPEAT -> {
                    val sent = MediaControlsHelper.toggleRepeat()
                    Log.d(TAG, "Repeat toggle tap: sent=$sent")
                    followUpDelayMs = SHUFFLE_REPEAT_REFRESH_DELAY_MS
                }
                ACTION_TOGGLE_TIME_MODE -> {
                    val remaining = MediaStateRepository.toggleShowRemainingTime(appContext)
                    Log.d(TAG, "Time mode toggle tap: showRemainingTime=$remaining")
                    preferCurrent = true
                    needsFollowUp = false
                }
                ACTION_SEEK_FRACTION -> {
                    preferCurrent = true
                    followUpDelayMs = SEEK_REFRESH_DELAY_MS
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
                        renderAndPush(
                            context = appContext,
                            manager = manager,
                            appWidgetIds = ids,
                            reason = "immediate_$action",
                            preferCurrentState = preferCurrent
                        )
                        if (needsFollowUp) {
                            delay(followUpDelayMs)
                            renderAndPush(
                                context = appContext,
                                manager = manager,
                                appWidgetIds = ids,
                                reason = "delayed${followUpDelayMs}ms_$action"
                            )
                        }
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

        // Crisp native 4:3 ARGB_8888 resolution delivered via FileProvider URI (BIG mode)
        private const val HIGH_RES_BITMAP_WIDTH = 960
        private const val HIGH_RES_BITMAP_HEIGHT = 720
        // Safe Binder fallback (480x360 RGB_565 = ~337 KB) if FileProvider fails
        private const val FALLBACK_BITMAP_WIDTH = 480
        private const val FALLBACK_BITMAP_HEIGHT = 360

        // Crisp native 2:3 ARGB_8888 resolution delivered via FileProvider URI (SMALL mode)
        private const val COMPACT_HIGH_RES_WIDTH = 540
        private const val COMPACT_HIGH_RES_HEIGHT = 810
        private const val COMPACT_FALLBACK_WIDTH = 270
        private const val COMPACT_FALLBACK_HEIGHT = 405

        private const val POSTER_DIR_NAME = "posters"
        private const val POSTER_FILE_A = "poster_a.png"
        private const val POSTER_FILE_B = "poster_b.png"
        private const val POST_ACTION_REFRESH_DELAY_MS = 300L
        private const val SHUFFLE_REPEAT_REFRESH_DELAY_MS = 250L
        private const val SEEK_REFRESH_DELAY_MS = 200L

        private val useSlotA = AtomicBoolean(true)

        const val ACTION_PREV = "com.pranav.ytmposterwidget.action.PREV"
        const val ACTION_PLAY_PAUSE = "com.pranav.ytmposterwidget.action.PLAY_PAUSE"
        const val ACTION_NEXT = "com.pranav.ytmposterwidget.action.NEXT"
        const val ACTION_LIKE = "com.pranav.ytmposterwidget.action.LIKE"
        const val ACTION_RESTART = "com.pranav.ytmposterwidget.action.RESTART"
        const val ACTION_SEEK_FRACTION = "com.pranav.ytmposterwidget.action.SEEK_FRACTION"
        const val ACTION_TOGGLE_SHUFFLE = "com.pranav.ytmposterwidget.action.TOGGLE_SHUFFLE"
        const val ACTION_TOGGLE_REPEAT = "com.pranav.ytmposterwidget.action.TOGGLE_REPEAT"
        const val ACTION_TOGGLE_TIME_MODE = "com.pranav.ytmposterwidget.action.TOGGLE_TIME_MODE"

        const val EXTRA_SEEK_FRACTION = "fraction"
        const val EXTRA_SEEK_ZONE = "zone"

        private val CUSTOM_ACTIONS = setOf(
            ACTION_PREV,
            ACTION_PLAY_PAUSE,
            ACTION_NEXT,
            ACTION_LIKE,
            ACTION_RESTART,
            ACTION_SEEK_FRACTION,
            ACTION_TOGGLE_SHUFFLE,
            ACTION_TOGGLE_REPEAT,
            ACTION_TOGGLE_TIME_MODE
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
                val sizeMode = MediaStateRepository.getWidgetSizeMode(context)
                val isCompact = sizeMode == MediaStateRepository.SIZE_MODE_SMALL

                Log.d(
                    TAG,
                    "renderAndPush(reason=$reason, mode=$sizeMode, ids=${appWidgetIds.contentToString()}): " +
                        "title='${state.title}' isPlaying=${state.isPlaying} isLiked=${state.isLiked} " +
                        "hasSession=${state.hasActiveSession}"
                )

                val highResBitmap = if (isCompact) {
                    PosterArtProcessor.renderCompactPoster(
                        context = context,
                        state = state,
                        albumArt = state.albumArtBitmap,
                        displayPositionMs = state.currentPositionMs(),
                        width = COMPACT_HIGH_RES_WIDTH,
                        height = COMPACT_HIGH_RES_HEIGHT
                    )
                } else {
                    PosterArtProcessor.render(
                        context = context,
                        state = state,
                        displayPositionMs = state.currentPositionMs(),
                        width = HIGH_RES_BITMAP_WIDTH,
                        height = HIGH_RES_BITMAP_HEIGHT
                    )
                }

                val posterUri = writeAndGrantPosterUri(context, highResBitmap)
                val views = if (posterUri != null) {
                    highResBitmap.recycle()
                    buildRemoteViews(
                        context = context,
                        isCompact = isCompact,
                        posterUri = posterUri,
                        fallbackBitmap = null
                    )
                } else {
                    val fbW = if (isCompact) COMPACT_FALLBACK_WIDTH else FALLBACK_BITMAP_WIDTH
                    val fbH = if (isCompact) COMPACT_FALLBACK_HEIGHT else FALLBACK_BITMAP_HEIGHT
                    Log.w(TAG, "FileProvider URI delivery failed; falling back to ${fbW}x${fbH} RGB_565 bitmap")
                    val scaled = Bitmap.createScaledBitmap(highResBitmap, fbW, fbH, true)
                    highResBitmap.recycle()
                    val rgb565 = scaled.copy(Bitmap.Config.RGB_565, false)
                    val fallbackBitmap = if (rgb565 != null) {
                        scaled.recycle()
                        rgb565
                    } else {
                        scaled
                    }
                    buildRemoteViews(
                        context = context,
                        isCompact = isCompact,
                        posterUri = null,
                        fallbackBitmap = fallbackBitmap
                    )
                }

                for (id in appWidgetIds) {
                    manager.updateAppWidget(id, views)
                }
                Log.d(TAG, "renderAndPush DONE reason=$reason mode=$sizeMode count=${appWidgetIds.size} uri=${posterUri != null}")
            } catch (t: Throwable) {
                Log.e(TAG, "renderAndPush FAILED reason=$reason", t)
            }
        }

        private fun writeAndGrantPosterUri(context: Context, bitmap: Bitmap): Uri? {
            return try {
                val posterDir = File(context.cacheDir, POSTER_DIR_NAME)
                if (!posterDir.exists()) {
                    posterDir.mkdirs()
                }
                val fileName = if (useSlotA.getAndSet(!useSlotA.get())) POSTER_FILE_A else POSTER_FILE_B
                val targetFile = File(posterDir, fileName)
                FileOutputStream(targetFile).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                    out.flush()
                }

                val authority = "${context.packageName}.posterprovider"
                val uri = FileProvider.getUriForFile(context, authority, targetFile)
                grantUriToHomeLaunchers(context, uri)

                Log.d(
                    TAG,
                    "writeAndGrantPosterUri OK: ${bitmap.width}x${bitmap.height} ARGB_8888 -> " +
                        "${targetFile.name} (${targetFile.length() / 1024} KB) uri=$uri"
                )
                uri
            } catch (t: Throwable) {
                Log.e(TAG, "writeAndGrantPosterUri FAILED", t)
                null
            }
        }

        private fun grantUriToHomeLaunchers(context: Context, uri: Uri) {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val packages = LinkedHashSet<String>()

            runCatching {
                pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                    .mapNotNull { it.activityInfo?.packageName }
                    .forEach { packages.add(it) }
            }.onFailure { e ->
                Log.w(TAG, "queryIntentActivities(HOME) failed", e)
            }

            runCatching {
                pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName
                    ?.let { packages.add(it) }
            }.onFailure { e ->
                Log.w(TAG, "resolveActivity(HOME) failed", e)
            }

            for (pkg in packages) {
                runCatching {
                    context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.onFailure { e ->
                    Log.w(TAG, "grantUriPermission failed for pkg=$pkg", e)
                }
            }
        }

        private suspend fun resolveWidgetState(
            context: Context,
            preferCurrentState: Boolean = false
        ): MediaTrackState {
            val remaining = MediaStateRepository.isShowRemainingTime(context)
            if (!preferCurrentState) {
                MediaStateRepository.refreshFromActiveController(context, "widget_$TAG")?.let { live ->
                    return live.copy(showRemainingTime = remaining)
                }
            }
            val current = MediaStateRepository.currentState
            if (current.hasActiveSession || current.title.isNotBlank() || current.albumArtBitmap != null) {
                return current.copy(showRemainingTime = remaining)
            }
            val cached = TrackCacheStore.load(context)
            if (cached != null) {
                val hydrated = cached.copy(showRemainingTime = remaining)
                MediaStateRepository.updateState(hydrated)
                return hydrated
            }
            return current.copy(showRemainingTime = remaining)
        }

        private fun buildRemoteViews(
            context: Context,
            isCompact: Boolean,
            posterUri: Uri?,
            fallbackBitmap: Bitmap?
        ): RemoteViews {
            val layoutId = if (isCompact) R.layout.ytm_poster_widget_compact else R.layout.ytm_poster_widget
            val views = RemoteViews(context.packageName, layoutId)
            if (posterUri != null) {
                views.setImageViewUri(R.id.widget_poster_image, posterUri)
            } else if (fallbackBitmap != null) {
                views.setImageViewBitmap(R.id.widget_poster_image, fallbackBitmap)
            }

            // Top band (header in BIG, album art square in SMALL) -> open MainActivity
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

            // Shared interactive hitboxes present in both BIG and SMALL layouts
            views.setOnClickPendingIntent(R.id.hit_prev, actionPendingIntent(context, ACTION_PREV, 101))
            views.setOnClickPendingIntent(R.id.hit_play_pause, actionPendingIntent(context, ACTION_PLAY_PAUSE, 102))
            views.setOnClickPendingIntent(R.id.hit_next, actionPendingIntent(context, ACTION_NEXT, 103))
            views.setOnClickPendingIntent(R.id.hit_restart, actionPendingIntent(context, ACTION_TOGGLE_TIME_MODE, 105))
            views.setOnClickPendingIntent(R.id.hit_shuffle, actionPendingIntent(context, ACTION_TOGGLE_SHUFFLE, 106))
            views.setOnClickPendingIntent(R.id.hit_repeat, actionPendingIntent(context, ACTION_TOGGLE_REPEAT, 107))

            if (!isCompact) {
                // BIG 4x3-only hitboxes: LIKE stamp + 8-segment radial seek ring
                views.setOnClickPendingIntent(R.id.hit_like, actionPendingIntent(context, ACTION_LIKE, 104))
                SEEK_ZONE_VIEW_IDS.forEachIndexed { zone, viewId ->
                    val fraction = zone * 0.125f
                    views.setOnClickPendingIntent(
                        viewId,
                        seekPendingIntent(context, zone, fraction, 200 + zone)
                    )
                }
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
