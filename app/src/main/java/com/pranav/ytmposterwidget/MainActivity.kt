package com.pranav.ytmposterwidget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pranav.ytmposterwidget.media.CustomActionInfo
import com.pranav.ytmposterwidget.media.MediaControlsHelper
import com.pranav.ytmposterwidget.media.MediaMonitorService
import com.pranav.ytmposterwidget.media.MediaStateRepository
import com.pranav.ytmposterwidget.render.PosterArtProcessor
import com.pranav.ytmposterwidget.widget.YtmPosterWidgetProvider
import kotlinx.coroutines.delay

private val BgDark = Color(0xFF0B0B0D)
private val CardDark = Color(0xFF151519)
private val BorderDark = Color(0xFF26262E)
private val TextPrimary = Color(0xFFF5F5F7)
private val TextSecondary = Color(0xFF9A9AA2)
private val AccentGreen = Color(0xFF4ADE80)
private val AccentAmber = Color(0xFFFBBF24)
private val AccentRed = Color(0xFFFF4E45)

private val PosterDarkColorScheme = darkColorScheme(
    primary = AccentRed,
    background = BgDark,
    surface = CardDark,
    onPrimary = Color.White,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextSecondary
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = PosterDarkColorScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = BgDark
                ) {
                    StageThreePreviewScreen()
                }
            }
        }
    }
}

@Composable
private fun StageThreePreviewScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val trackState by MediaStateRepository.trackState.collectAsState()

    var hasAccess by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    var lastActionFeedback by remember { mutableStateOf<String?>(null) }
    var displayPositionMs by remember { mutableLongStateOf(0L) }
    var widgetSizeMode by remember { mutableStateOf(MediaStateRepository.getWidgetSizeMode(context)) }
    var posterBitmap by remember { mutableStateOf<Bitmap?>(null) }

    // Refresh notification listener permission status whenever returning from Settings.
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = isNotificationListenerEnabled(context)
                widgetSizeMode = MediaStateRepository.getWidgetSizeMode(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Tick elapsed position gently while playing (1s interval).
    LaunchedEffect(
        trackState.isPlaying,
        trackState.positionMs,
        trackState.lastPositionUpdateTimeMs,
        trackState.durationMs,
        trackState.playbackSpeed
    ) {
        while (true) {
            displayPositionMs = trackState.currentPositionMs()
            if (!trackState.isPlaying) break
            delay(1_000L)
        }
    }

    // Render live preview bitmap (4:3 BIG poster or 2:3 SMALL compact card) off the main thread.
    LaunchedEffect(trackState, displayPositionMs / 1_000L, widgetSizeMode) {
        posterBitmap = if (widgetSizeMode == MediaStateRepository.SIZE_MODE_SMALL) {
            PosterArtProcessor.renderCompactPoster(
                context = context,
                state = trackState,
                albumArt = trackState.albumArtBitmap,
                displayPositionMs = displayPositionMs
            )
        } else {
            PosterArtProcessor.render(
                context = context,
                state = trackState,
                displayPositionMs = displayPositionMs
            )
        }
    }

    val outerScroll = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .verticalScroll(outerScroll)
            .padding(horizontal = 14.dp, vertical = 18.dp)
            .padding(top = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 0. Prominent Widget Size Selector (Big 4x3 Poster vs Small 2x3 Compact)
        WidgetSizeSelectorCard(
            selectedMode = widgetSizeMode,
            onSelectMode = { mode ->
                if (mode != widgetSizeMode) {
                    widgetSizeMode = MediaStateRepository.setWidgetSizeMode(context, mode)
                    YtmPosterWidgetProvider.updateAll(context, "sizeModeChanged")
                    lastActionFeedback = if (mode == MediaStateRepository.SIZE_MODE_SMALL) {
                        "Switched widget to Small (2×3 Compact)"
                    } else {
                        "Switched widget to Big (4×3 Poster)"
                    }
                }
            }
        )

        // 1. Live Rendered Poster Preview (adapts aspect ratio cleanly for 4:3 vs 2:3)
        val isCompact = widgetSizeMode == MediaStateRepository.SIZE_MODE_SMALL
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = if (isCompact) {
                    Modifier
                        .fillMaxWidth(0.68f)
                        .aspectRatio(2f / 3f)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xFF141414))
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(4f / 3f)
                        .background(BgDark)
                },
                contentAlignment = Alignment.Center
            ) {
                val bmp = posterBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Live poster preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Text(
                        text = "RENDERING POSTER...",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
            }
        }

        // 2. Notification Access Status Card
        NotificationAccessCard(
            hasAccess = hasAccess,
            onOpenSettings = {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        )

        // 3. Working Debug Playback Controls
        ControlsCard(
            enabled = trackState.hasActiveSession,
            isPlaying = trackState.isPlaying,
            isLiked = trackState.isLiked,
            feedback = lastActionFeedback,
            onPreviousOrRestart = {
                MediaControlsHelper.previousOrRestart()
                lastActionFeedback = "Sent Prev / Restart (>3s seeks to 00:00)"
            },
            onPlayPause = {
                MediaControlsHelper.playPause()
                lastActionFeedback = if (trackState.isPlaying) "Sent Pause" else "Sent Play"
            },
            onNext = {
                MediaControlsHelper.next()
                lastActionFeedback = "Sent Next"
            },
            onLike = {
                val sent = MediaControlsHelper.toggleLike()
                lastActionFeedback = if (sent) {
                    "Sent thumbs_up_action"
                } else {
                    "No matching Like action found"
                }
            },
            onRestart = {
                MediaControlsHelper.restart()
                lastActionFeedback = "Sent Restart (seekTo 0ms)"
            }
        )

        // 4. Compact Custom Actions Inspector
        CustomActionsInspectorCard(actions = trackState.availableCustomActions)
    }
}

@Composable
private fun WidgetSizeSelectorCard(
    selectedMode: String,
    onSelectMode: (String) -> Unit
) {
    val isBig = selectedMode != MediaStateRepository.SIZE_MODE_SMALL

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Widget Layout Size",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = TextPrimary
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isBig) {
                Button(
                    onClick = { onSelectMode(MediaStateRepository.SIZE_MODE_BIG) },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Big (4×3 Poster)", maxLines = 1, fontSize = 13.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelectMode(MediaStateRepository.SIZE_MODE_BIG) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Big (4×3 Poster)", maxLines = 1, fontSize = 13.sp)
                }
            }

            if (!isBig) {
                Button(
                    onClick = { onSelectMode(MediaStateRepository.SIZE_MODE_SMALL) },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Small (2×3 Compact)", maxLines = 1, fontSize = 13.sp)
                }
            } else {
                OutlinedButton(
                    onClick = { onSelectMode(MediaStateRepository.SIZE_MODE_SMALL) },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Small (2×3 Compact)", maxLines = 1, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun NotificationAccessCard(
    hasAccess: Boolean,
    onOpenSettings: () -> Unit
) {
    val statusColor = if (hasAccess) AccentGreen else AccentAmber
    val statusText = if (hasAccess) "Notification Access: Granted" else "Notification Access: Required"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = statusColor
            )
            Text(
                text = MediaStateRepository.YTM_PACKAGE_NAME,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
        OutlinedButton(onClick = onOpenSettings) {
            Text(text = if (hasAccess) "Settings" else "Grant")
        }
    }
}

@Composable
private fun ControlsCard(
    enabled: Boolean,
    isPlaying: Boolean,
    isLiked: Boolean?,
    feedback: String?,
    onPreviousOrRestart: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onLike: () -> Unit,
    onRestart: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Stage 3 Live Preview Controls",
            style = MaterialTheme.typography.labelLarge,
            color = TextSecondary
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onPreviousOrRestart,
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Prev", maxLines = 1)
            }
            Button(
                onClick = onPlayPause,
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                modifier = Modifier.weight(1.2f)
            ) {
                Text(if (isPlaying) "Pause" else "Play", maxLines = 1)
            }
            OutlinedButton(
                onClick = onNext,
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("Next", maxLines = 1)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onLike,
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = if (isLiked == true) "Unlike" else "Like",
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = onRestart,
                enabled = enabled,
                modifier = Modifier.weight(1f)
            ) {
                Text("00:00 Restart", maxLines = 1)
            }
        }
        if (feedback != null) {
            Text(
                text = feedback,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
        }
    }
}

@Composable
private fun CustomActionsInspectorCard(actions: List<CustomActionInfo>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(12.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(
            text = "YTM customActions (${actions.size})  •  Logcat: YTM_ACTION",
            style = MaterialTheme.typography.labelLarge,
            color = TextSecondary
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(BgDark)
                .border(1.dp, BorderDark, RoundedCornerShape(8.dp))
                .padding(10.dp)
        ) {
            SelectionContainer {
                if (actions.isEmpty()) {
                    Text(
                        text = "No customActions reported yet.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = TextSecondary
                    )
                } else {
                    val dump = buildString {
                        actions.forEachIndexed { index, info ->
                            appendLine("[$index] ${info.action}  |  name: ${info.name.ifBlank { "(empty)" }}")
                        }
                    }.trimEnd()
                    Text(
                        text = dump,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = TextPrimary
                    )
                }
            }
        }
    }
}

private fun isNotificationListenerEnabled(context: Context): Boolean {
    val expected = ComponentName(context, MediaMonitorService::class.java).flattenToString()
    val flat = Settings.Secure.getString(
        context.contentResolver,
        "enabled_notification_listeners"
    ) ?: return false
    return flat.split(":").any { it.equals(expected, ignoreCase = true) }
}
