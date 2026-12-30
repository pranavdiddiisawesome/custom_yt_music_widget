package com.pranav.ytmposterwidget

import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.pranav.ytmposterwidget.media.CustomActionInfo
import com.pranav.ytmposterwidget.media.MediaControlsHelper
import com.pranav.ytmposterwidget.media.MediaMonitorService
import com.pranav.ytmposterwidget.media.MediaStateRepository
import com.pranav.ytmposterwidget.media.MediaTrackState
import kotlinx.coroutines.delay
import java.util.Locale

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
                    StageTwoDebugScreen()
                }
            }
        }
    }
}

@Composable
private fun StageTwoDebugScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val trackState by MediaStateRepository.trackState.collectAsState()

    var hasAccess by remember { mutableStateOf(isNotificationListenerEnabled(context)) }
    var lastActionFeedback by remember { mutableStateOf<String?>(null) }
    var displayPositionMs by remember { mutableLongStateOf(0L) }

    // Refresh notification listener permission status whenever the user returns from Settings.
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasAccess = isNotificationListenerEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Keep elapsed position display ticking while playing.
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
            delay(500L)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BgDark)
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .padding(top = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "YTM Poster Widget",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary
        )

        // 1. Notification Access Status Card
        NotificationAccessCard(
            hasAccess = hasAccess,
            onOpenSettings = {
                context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        )

        // 2. Live Track State Card
        NowPlayingCard(
            state = trackState,
            displayPositionMs = displayPositionMs
        )

        // 3. Test Playback Control Buttons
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
                    "Sent Like custom action"
                } else {
                    "No matching Like action found — inspect list below"
                }
            },
            onRestart = {
                MediaControlsHelper.restart()
                lastActionFeedback = "Sent Restart (seekTo 0ms)"
            }
        )

        // 4. Scrollable Custom Actions Inspector
        CustomActionsInspectorCard(
            actions = trackState.availableCustomActions,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
    }
}

@Composable
private fun NotificationAccessCard(
    hasAccess: Boolean,
    onOpenSettings: () -> Unit
) {
    val statusColor = if (hasAccess) AccentGreen else AccentAmber
    val statusText = if (hasAccess) "Notification Access: Granted" else "Notification Access: Required"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = statusColor
            )
            OutlinedButton(onClick = onOpenSettings) {
                Text(text = if (hasAccess) "Settings" else "Grant Access")
            }
        }
        Text(
            text = "Listening strictly to ${MediaStateRepository.YTM_PACKAGE_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
    }
}

@Composable
private fun NowPlayingCard(
    state: MediaTrackState,
    displayPositionMs: Long
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val art = state.albumArtBitmap
        if (art != null) {
            Image(
                bitmap = art.asImageBitmap(),
                contentDescription = "Album art",
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(10.dp))
            )
        } else {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF1F1F26))
                    .border(1.dp, BorderDark, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "NO ART",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = state.title.ifBlank {
                    if (state.hasActiveSession) "(Untitled track)" else "No active YouTube Music session"
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = state.artist.ifBlank { "—" },
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val playbackLabel = when {
                !state.hasActiveSession -> "IDLE"
                state.isPlaying -> "PLAYING"
                else -> "PAUSED"
            }
            val likedLabel = when (state.isLiked) {
                true -> "LIKED"
                false -> "NOT LIKED"
                null -> "LIKE UNKNOWN"
            }
            Text(
                text = "${formatMs(displayPositionMs)} / ${formatMs(state.durationMs)}  •  $playbackLabel  •  $likedLabel",
                style = MaterialTheme.typography.bodySmall,
                color = if (state.isPlaying) AccentGreen else TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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
            .clip(RoundedCornerShape(14.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Media Controls (Debug)",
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
                    text = when (isLiked) {
                        true -> "Unlike"
                        else -> "Like"
                    },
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
private fun CustomActionsInspectorCard(
    actions: List<CustomActionInfo>,
    modifier: Modifier = Modifier
) {
    val scrollState = rememberScrollState()

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(CardDark)
            .border(1.dp, BorderDark, RoundedCornerShape(14.dp))
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "YTM customActions (${actions.size})  •  Logcat tag: YTM_ACTION",
            style = MaterialTheme.typography.labelLarge,
            color = TextSecondary
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(BgDark)
                .border(1.dp, BorderDark, RoundedCornerShape(10.dp))
                .padding(10.dp)
                .verticalScroll(scrollState)
        ) {
            SelectionContainer {
                if (actions.isEmpty()) {
                    Text(
                        text = "No customActions reported yet.\nPlay a track in YouTube Music with Notification Access granted.",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = TextSecondary
                    )
                } else {
                    val dump = buildString {
                        actions.forEachIndexed { index, info ->
                            appendLine("[$index] action: ${info.action}")
                            appendLine("    name:   ${info.name.ifBlank { "(empty)" }}")
                            appendLine("    extras: ${info.extras}")
                            if (index < actions.lastIndex) appendLine()
                        }
                    }
                    Text(
                        text = dump,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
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

private fun formatMs(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}
