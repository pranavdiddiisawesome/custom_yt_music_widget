package com.pranav.ytmposterwidget.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import com.pranav.ytmposterwidget.media.MediaTrackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Offscreen brutalist 4:3 poster renderer ("Amber Nocturne / 35mm Noir").
 *
 * Renders the full widget poster into a single Bitmap off the main thread
 * using procedural CRT scanlines, monochrome film grain, dynamic Palette accents,
 * and sharp 0dp brutalist grid geometry.
 */
object PosterArtProcessor {

    const val POSTER_ASPECT_RATIO = 4f / 3f

    // Exact normalized grid boundaries shared with YtmPosterWidget hitboxes
    const val HEADER_BOTTOM_RATIO = 0.305f
    const val MIDDLE_BOTTOM_RATIO = 0.775f
    const val CONTROLS_BOTTOM_RATIO = 0.925f
    const val MIDDLE_SPLIT_X_RATIO = 0.47f

    // Middle-right tilted LIKE stamp region (relative to the full poster bounds)
    const val LIKE_HITBOX_TOP_RATIO = 0.62f
    const val LIKE_HITBOX_BOTTOM_RATIO = MIDDLE_BOTTOM_RATIO
    const val LIKE_HITBOX_LEFT_RATIO = 0.66f
    const val LIKE_HITBOX_RIGHT_RATIO = 1.00f

    private val BG_MATTE_BLACK = Color.parseColor("#0B0B0D")
    private val FG_PAPER_WHITE = Color.parseColor("#F5F2EB")
    private val FG_MUTED = Color.parseColor("#9A9790")
    private val FALLBACK_AMBER = Color.parseColor("#F29F05")
    private val STAMP_CRIMSON = Color.parseColor("#FF3B30")

    private const val FONT_TITLE = "anton_regular"
    private const val FONT_TYPEWRITER = "special_elite"
    private const val FONT_MONO = "jetbrains_mono"

    private data class PosterTheme(
        val accent: Int,
        val name: String
    )

    private data class PosterFonts(
        val title: Typeface,
        val typewriter: Typeface,
        val mono: Typeface
    )

    @Volatile
    private var cachedGrainShader: BitmapShader? = null

    @Volatile
    private var cachedFonts: PosterFonts? = null

    /**
     * Renders the 4:3 brutalist poster Bitmap on Dispatchers.Default.
     */
    suspend fun render(
        context: Context,
        state: MediaTrackState,
        displayPositionMs: Long = state.currentPositionMs(),
        width: Int = 1080,
        height: Int = 810
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = width.toFloat()
        val h = height.toFloat()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val fonts = loadFonts(context.applicationContext)
        val theme = extractTheme(state.albumArtBitmap)
        val accent = theme.accent
        val isPaused = state.hasActiveSession && !state.isPlaying
        val effectiveAccent = if (isPaused) desaturateColor(accent, 0.45f) else accent

        val stroke = (w * 0.0022f).coerceAtLeast(2f)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = effectiveAccent
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeJoin = Paint.Join.MITER
            strokeCap = Paint.Cap.SQUARE
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ColorUtils.setAlphaComponent(effectiveAccent, 185)
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeJoin = Paint.Join.MITER
            strokeCap = Paint.Cap.SQUARE
        }

        // 1. Background matte film black + subtle CRT scanlines + monochrome film grain
        canvas.drawColor(BG_MATTE_BLACK)
        drawScanlines(canvas, w, h)
        drawFilmGrain(canvas, w, h)

        // Layout band boundaries (4:3 grid with ~4% safe inset for rounded launcher corners)
        val insetX = w * 0.04f
        val insetY = h * 0.04f
        val pad = stroke / 2f
        val innerLeft = insetX + pad
        val innerTop = insetY + pad
        val innerRight = w - insetX - pad
        val innerBottom = h - insetY - pad
        val innerW = innerRight - innerLeft
        val innerH = innerBottom - innerTop

        val headerBottom = innerTop + innerH * HEADER_BOTTOM_RATIO
        val middleBottom = innerTop + innerH * MIDDLE_BOTTOM_RATIO
        val controlsBottom = innerTop + innerH * CONTROLS_BOTTOM_RATIO
        val middleSplitX = innerLeft + innerW * MIDDLE_SPLIT_X_RATIO

        // 2. Grid dividers
        canvas.drawLine(innerLeft, headerBottom, innerRight, headerBottom, dividerPaint)
        canvas.drawLine(innerLeft, middleBottom, innerRight, middleBottom, dividerPaint)
        canvas.drawLine(innerLeft, controlsBottom, innerRight, controlsBottom, dividerPaint)
        canvas.drawLine(middleSplitX, headerBottom, middleSplitX, middleBottom, dividerPaint)

        // 3. Top Header Band (SIDE A tag + giant auto-shrunk title with offset accent shadow)
        drawHeaderBand(
            canvas = canvas,
            state = state,
            themeName = theme.name,
            accent = effectiveAccent,
            fonts = fonts,
            left = innerLeft,
            top = innerTop,
            right = innerRight,
            bottom = headerBottom
        )

        // 4. Middle Left (circular album art + tick ring + corner brackets + paused badge)
        drawArtCell(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            isPaused = isPaused,
            fonts = fonts,
            left = innerLeft,
            top = headerBottom,
            right = middleSplitX,
            bottom = middleBottom
        )

        // 5. Middle Right (typewriter artist + duration + waveform bars + tilted LIKE stamp)
        drawInfoCell(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            isPaused = isPaused,
            fonts = fonts,
            left = middleSplitX,
            top = headerBottom,
            right = innerRight,
            bottom = middleBottom
        )

        // 6. Control Bar (|< | play/pause inverted solid cell | >|)
        drawControlBar(
            canvas = canvas,
            isPlaying = state.isPlaying,
            accent = effectiveAccent,
            stroke = stroke,
            left = innerLeft,
            top = middleBottom,
            right = innerRight,
            bottom = controlsBottom
        )

        // 7. Bottom Micro-Strip (MM:SS / MM:SS | YT MUSIC • PREMIUM // HI-FI)
        drawBottomStrip(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            fonts = fonts,
            left = innerLeft,
            top = controlsBottom,
            right = innerRight,
            bottom = innerBottom
        )

        // 8. Outer crisp 0dp border frame drawn last so edges stay razor sharp
        canvas.drawRect(innerLeft, innerTop, innerRight, innerBottom, borderPaint)

        bitmap
    }

    private fun drawScanlines(canvas: Canvas, width: Float, height: Float) {
        val scanPaint = Paint().apply {
            color = Color.argb(26, 0, 0, 0)
            strokeWidth = (height / 270f).coerceAtLeast(1.5f)
        }
        val step = (height / 135f).coerceAtLeast(4f)
        var y = 0f
        while (y < height) {
            canvas.drawLine(0f, y, width, y, scanPaint)
            y += step
        }
    }

    private fun drawFilmGrain(canvas: Canvas, width: Float, height: Float) {
        val shader = cachedGrainShader ?: buildGrainShader().also { cachedGrainShader = it }
        val grainPaint = Paint().apply {
            this.shader = shader
            alpha = 20
        }
        canvas.drawRect(0f, 0f, width, height, grainPaint)
    }

    private fun buildGrainShader(): BitmapShader {
        val size = 128
        val noise = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(size * size)
        val rng = Random(3501)
        for (i in pixels.indices) {
            val v = rng.nextInt(256)
            pixels[i] = Color.argb(255, v, v, v)
        }
        noise.setPixels(pixels, 0, size, 0, 0, size, size)
        return BitmapShader(noise, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
    }

    private fun drawHeaderBand(
        canvas: Canvas,
        state: MediaTrackState,
        themeName: String,
        accent: Int,
        fonts: PosterFonts,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val w = right - left
        val h = bottom - top
        val padX = w * 0.024f
        val topTagY = top + h * 0.20f

        val tagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.mono
            textSize = h * 0.112f
            letterSpacing = 0.09f
            color = accent
        }

        // Top-left technical tag
        tagPaint.textAlign = Paint.Align.LEFT
        val leftTag = when {
            !state.hasActiveSession -> "CH-00 // STANDBY"
            !state.isPlaying -> "CH-00 // PAUSED"
            else -> "CH-01 // PLAYING"
        }
        canvas.drawText(leftTag, left + padX, topTagY, tagPaint)

        // Top-right theme tag
        tagPaint.textAlign = Paint.Align.RIGHT
        canvas.drawText("SIDE A // $themeName", right - padX, topTagY, tagPaint)

        // Subtle underline below top metadata row
        val ruleY = topTagY + h * 0.055f
        val rulePaint = Paint().apply {
            color = ColorUtils.setAlphaComponent(accent, 90)
            strokeWidth = (w * 0.0014f).coerceAtLeast(1f)
        }
        canvas.drawLine(left + padX, ruleY, right - padX, ruleY, rulePaint)

        // Giant ultra-condensed title (auto-shrinks to fit 1–2 lines)
        val rawTitle = when {
            state.title.isNotBlank() -> state.title.uppercase(Locale.US)
            state.hasActiveSession -> "UNTITLED TRACK"
            else -> "NO SIGNAL"
        }

        val titleAreaLeft = left + padX
        val titleAreaRight = right - padX
        val titleAreaTop = ruleY + h * 0.04f
        val titleAreaBottom = bottom - h * 0.05f
        val availableW = (titleAreaRight - titleAreaLeft).toInt().coerceAtLeast(10)
        val availableH = (titleAreaBottom - titleAreaTop).coerceAtLeast(10f)

        val maxSize = h * 0.64f
        val minSize = h * 0.22f
        val fittedSize = fitTitleTextSize(
            text = rawTitle,
            typeface = fonts.title,
            maxWidth = availableW,
            maxHeight = availableH,
            maxTextSize = maxSize,
            minTextSize = minSize
        )

        val shadowOffset = (w * 0.0042f).coerceIn(2f, 5f)
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.title
            textSize = fittedSize
            letterSpacing = 0.01f
            color = FG_PAPER_WHITE
        }

        val fgLayout = StaticLayout.Builder
            .obtain(rawTitle, 0, rawTitle.length, titlePaint, availableW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 0.90f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

        val shadowPaint = TextPaint(titlePaint).apply {
            color = accent
        }
        val bgLayout = StaticLayout.Builder
            .obtain(rawTitle, 0, rawTitle.length, shadowPaint, availableW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 0.90f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

        val drawY = titleAreaTop + ((availableH - fgLayout.height) / 2f).coerceAtLeast(0f)

        // Offset accent shadow pass
        canvas.save()
        canvas.translate(titleAreaLeft + shadowOffset, drawY + shadowOffset)
        bgLayout.draw(canvas)
        canvas.restore()

        // Crisp paper-white foreground pass
        canvas.save()
        canvas.translate(titleAreaLeft, drawY)
        fgLayout.draw(canvas)
        canvas.restore()
    }

    private fun fitTitleTextSize(
        text: String,
        typeface: Typeface,
        maxWidth: Int,
        maxHeight: Float,
        maxTextSize: Float,
        minTextSize: Float
    ): Float {
        var size = maxTextSize
        val step = 2f
        val probePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            letterSpacing = 0.01f
        }
        while (size > minTextSize) {
            probePaint.textSize = size
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, probePaint, maxWidth)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 0.90f)
                .setIncludePad(false)
                .build()
            if (layout.lineCount <= 2 && layout.height <= maxHeight) {
                return size
            }
            size -= step
        }
        return minTextSize
    }

    private fun drawArtCell(
        canvas: Canvas,
        state: MediaTrackState,
        displayPositionMs: Long,
        accent: Int,
        isPaused: Boolean,
        fonts: PosterFonts,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val cellW = right - left
        val cellH = bottom - top
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val pad = min(cellW, cellH) * 0.045f

        // Corner framing L-brackets inside the art chamber
        drawCornerBrackets(
            canvas = canvas,
            left = left + pad,
            top = top + pad,
            right = right - pad,
            bottom = bottom - pad,
            arm = min(cellW, cellH) * 0.075f,
            color = accent,
            stroke = (cellW * 0.005f).coerceAtLeast(2f)
        )

        val outerRadius = min(cellW, cellH) * 0.425f
        val ringRadius = outerRadius * 0.945f
        val artRadius = outerRadius * 0.835f

        val progress = if (state.durationMs > 0L) {
            (displayPositionMs.toFloat() / state.durationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

        // 8-segment bold clickable seek ring ONLY (0=12:00/0% .. 7=10:30/87.5%)
        val segmentCount = 8
        val arcSweepDeg = 32f
        val arcRect = RectF(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)
        val segmentArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (cellW * 0.024f).coerceAtLeast(4.5f)
            strokeCap = Paint.Cap.BUTT
        }
        val segmentTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (cellW * 0.012f).coerceAtLeast(2.5f)
            strokeCap = Paint.Cap.SQUARE
        }
        for (i in 0 until segmentCount) {
            val centerAngleDeg = -90f + (i * 45f)
            val startAngleDeg = centerAngleDeg - (arcSweepDeg / 2f)
            val segmentFraction = i * 0.125f
            val isElapsed = state.hasActiveSession && progress > 0f && segmentFraction <= progress
            val segColor = if (isElapsed) {
                accent
            } else {
                ColorUtils.setAlphaComponent(FG_MUTED, 105)
            }

            segmentArcPaint.color = segColor
            canvas.drawArc(arcRect, startAngleDeg, arcSweepDeg, false, segmentArcPaint)

            // Crisp radial index marker centered on each of the 8 clickable positions
            val rad = Math.toRadians(centerAngleDeg.toDouble())
            val rIn = ringRadius - segmentArcPaint.strokeWidth * 0.65f
            val rOut = outerRadius + segmentArcPaint.strokeWidth * 0.25f
            segmentTickPaint.color = if (isElapsed) FG_PAPER_WHITE else segColor
            canvas.drawLine(
                cx + (rIn * cos(rad)).toFloat(),
                cy + (rIn * sin(rad)).toFloat(),
                cx + (rOut * cos(rad)).toFloat(),
                cy + (rOut * sin(rad)).toFloat(),
                segmentTickPaint
            )
        }

        // Circular-masked rotating album art (fixed clip mask, rotates smoothly clockwise, no center dot)
        val circlePath = Path().apply { addCircle(cx, cy, artRadius, Path.Direction.CW) }
        val artBitmap = state.albumArtBitmap
        val rotationDeg = ((displayPositionMs / 1000f) * 12f) % 360f

        canvas.save()
        canvas.clipPath(circlePath)
        if (artBitmap != null && !artBitmap.isRecycled) {
            canvas.rotate(rotationDeg, cx, cy)
            val destRect = RectF(cx - artRadius, cy - artRadius, cx + artRadius, cy + artRadius)
            val srcRect = centerCropSquareRect(artBitmap.width, artBitmap.height)
            val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (isPaused) {
                val cm = ColorMatrix().apply { setSaturation(0.28f) }
                artPaint.colorFilter = ColorMatrixColorFilter(cm)
                artPaint.alpha = 205
            }
            canvas.drawBitmap(artBitmap, srcRect, destRect, artPaint)
        } else {
            // Minimalist dark reel placeholder
            canvas.drawColor(Color.parseColor("#18181D"))
            val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = ColorUtils.setAlphaComponent(accent, 90)
                strokeWidth = 2f
            }
            canvas.drawCircle(cx, cy, artRadius * 0.72f, groovePaint)
            canvas.drawCircle(cx, cy, artRadius * 0.45f, groovePaint)
            canvas.drawCircle(cx, cy, artRadius * 0.16f, groovePaint)
        }
        canvas.restore()

        // Crisp ring around album art
        val artRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(accent, 210)
            strokeWidth = (cellW * 0.004f).coerceAtLeast(2f)
        }
        canvas.drawCircle(cx, cy, artRadius, artRingPaint)

        // Tilted "PAUSED" badge overlaid when playback is paused
        if (isPaused) {
            drawStampBadge(
                canvas = canvas,
                label = "PAUSED",
                cx = cx,
                cy = cy,
                angleDeg = -8f,
                borderColor = FG_PAPER_WHITE,
                fillColor = Color.argb(215, 11, 11, 13),
                textColor = FG_PAPER_WHITE,
                textSize = cellH * 0.072f,
                typeface = fonts.mono,
                stroke = (cellW * 0.005f).coerceAtLeast(2f)
            )
        }
    }

    private fun drawCornerBrackets(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        arm: Float,
        color: Int,
        stroke: Float
    ) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            strokeWidth = stroke
            strokeCap = Paint.Cap.SQUARE
            style = Paint.Style.STROKE
        }
        // Top-left
        canvas.drawLine(left, top, left + arm, top, p)
        canvas.drawLine(left, top, left, top + arm, p)
        // Top-right
        canvas.drawLine(right, top, right - arm, top, p)
        canvas.drawLine(right, top, right, top + arm, p)
        // Bottom-left
        canvas.drawLine(left, bottom, left + arm, bottom, p)
        canvas.drawLine(left, bottom, left, bottom - arm, p)
        // Bottom-right
        canvas.drawLine(right, bottom, right - arm, bottom, p)
        canvas.drawLine(right, bottom, right, bottom - arm, p)
    }

    private fun drawInfoCell(
        canvas: Canvas,
        state: MediaTrackState,
        displayPositionMs: Long,
        accent: Int,
        isPaused: Boolean,
        fonts: PosterFonts,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val w = right - left
        val h = bottom - top
        val padX = w * 0.075f
        val contentW = (w - padX * 2f).toInt().coerceAtLeast(10)
        val startX = left + padX

        // Micro label
        val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.mono
            textSize = h * 0.048f
            letterSpacing = 0.14f
            color = accent
        }
        val artistHeaderY = top + h * 0.14f
        canvas.drawText("ARTIST //", startX, artistHeaderY, labelPaint)

        // Typewriter-style artist name
        val artistText = when {
            state.artist.isNotBlank() -> state.artist.uppercase(Locale.US)
            state.hasActiveSession -> "UNKNOWN ARTIST"
            else -> "OPEN YT MUSIC"
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.typewriter
            textSize = h * 0.10f
            color = if (isPaused) FG_MUTED else FG_PAPER_WHITE
        }
        val artistLayout = StaticLayout.Builder
            .obtain(artistText, 0, artistText.length, artistPaint, contentW)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .setMaxLines(2)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()

        val artistTop = artistHeaderY + h * 0.04f
        canvas.save()
        canvas.translate(startX, artistTop)
        artistLayout.draw(canvas)
        canvas.restore()

        // Monospace duration / album line
        val metaY = artistTop + artistLayout.height + h * 0.085f
        val metaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.mono
            textSize = h * 0.052f
            letterSpacing = 0.06f
            color = FG_MUTED
        }
        val durText = if (state.durationMs > 0L) "DUR ${formatMs(state.durationMs)}" else "DUR --:--"
        val statusTag = when {
            !state.hasActiveSession -> "IDLE"
            state.isPlaying -> "LIVE"
            else -> "PAUSED"
        }
        canvas.drawText("$durText  •  $statusTag", startX, metaY, metaPaint)

        // Deterministic per-song waveform bars that animate subtly per second while playing
        val waveTop = metaY + h * 0.09f
        val waveHeight = h * 0.18f
        drawWaveformBars(
            canvas = canvas,
            seedText = "${state.title}:${state.artist}",
            accent = accent,
            isPlaying = state.isPlaying,
            isPaused = isPaused,
            displayPositionMs = displayPositionMs,
            left = startX,
            top = waveTop,
            width = w - padX * 2f,
            height = waveHeight
        )

        // Bottom stamp row aligned with widget XML hitboxes (weights 0.15 / 0.17 / 0.21 of 0.53)
        val stampY = bottom - h * 0.155f
        val stampStroke = (w * 0.0055f).coerceAtLeast(2f)

        // 1. SHF stamp (left column: 0.00 -> 0.283 of info cell)
        val shfActive = state.isShuffleEnabled
        drawStampBadge(
            canvas = canvas,
            label = "SHF",
            cx = left + w * 0.145f,
            cy = stampY,
            angleDeg = 0f,
            borderColor = if (shfActive) accent else ColorUtils.setAlphaComponent(FG_MUTED, 140),
            fillColor = if (shfActive) ColorUtils.setAlphaComponent(accent, 48) else Color.TRANSPARENT,
            textColor = if (shfActive) accent else FG_MUTED,
            textSize = h * 0.062f,
            typeface = fonts.mono,
            stroke = stampStroke
        )

        // 2. RPT stamp (middle column: 0.283 -> 0.604 of info cell)
        val rptActive = state.isRepeatActive
        val rptLabel = state.repeatModeLabel.ifBlank { "RPT" }
        drawStampBadge(
            canvas = canvas,
            label = rptLabel,
            cx = left + w * 0.445f,
            cy = stampY,
            angleDeg = 0f,
            borderColor = if (rptActive) accent else ColorUtils.setAlphaComponent(FG_MUTED, 140),
            fillColor = if (rptActive) ColorUtils.setAlphaComponent(accent, 48) else Color.TRANSPARENT,
            textColor = if (rptActive) accent else FG_MUTED,
            textSize = h * 0.058f,
            typeface = fonts.mono,
            stroke = stampStroke
        )

        // 3. Tilted (-7°) rectangular stamp: LIKED or + LIKE (right column: 0.604 -> 1.00 of info cell)
        val isLiked = state.isLiked == true
        val stampLabel = if (isLiked) "LIKED" else "+ LIKE"
        val stampBorder = if (isLiked) STAMP_CRIMSON else accent
        val stampFill = if (isLiked) ColorUtils.setAlphaComponent(STAMP_CRIMSON, 42) else Color.TRANSPARENT
        val stampText = if (isLiked) STAMP_CRIMSON else accent

        drawStampBadge(
            canvas = canvas,
            label = stampLabel,
            cx = left + w * 0.805f,
            cy = stampY,
            angleDeg = -7f,
            borderColor = stampBorder,
            fillColor = stampFill,
            textColor = stampText,
            textSize = h * 0.072f,
            typeface = fonts.mono,
            stroke = (w * 0.006f).coerceAtLeast(2.2f)
        )
    }

    private fun drawWaveformBars(
        canvas: Canvas,
        seedText: String,
        accent: Int,
        isPlaying: Boolean,
        isPaused: Boolean,
        displayPositionMs: Long,
        left: Float,
        top: Float,
        width: Float,
        height: Float
    ) {
        val barCount = 26
        val slotW = width / barCount
        val barW = slotW * 0.56f
        val rng = Random(seedText.hashCode())
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val midY = top + height / 2f
        val secondPhase = (displayPositionMs / 1_000L).toInt()

        for (i in 0 until barCount) {
            val env = sin(Math.PI * (i + 0.5) / barCount).toFloat().coerceAtLeast(0.25f)
            val baseNorm = (0.22f + rng.nextFloat() * 0.78f) * env
            val animatedNorm = if (isPlaying) {
                val pulse = 0.78f + 0.34f * sin((i * 0.65 + secondPhase * 0.9)).toFloat()
                (baseNorm * pulse).coerceIn(0.14f, 1.0f)
            } else {
                baseNorm
            }
            val bh = (height * animatedNorm).coerceAtLeast(height * 0.14f)
            val bx = left + i * slotW
            barPaint.color = if (isPlaying && (i + secondPhase) % 3 == 0) {
                accent
            } else if (!isPlaying && i % 3 == 0 && !isPaused) {
                accent
            } else {
                ColorUtils.setAlphaComponent(accent, if (isPaused) 95 else 165)
            }
            canvas.drawRect(bx, midY - bh / 2f, bx + barW, midY + bh / 2f, barPaint)
        }
    }

    private fun drawStampBadge(
        canvas: Canvas,
        label: String,
        cx: Float,
        cy: Float,
        angleDeg: Float,
        borderColor: Int,
        fillColor: Int,
        textColor: Int,
        textSize: Float,
        typeface: Typeface,
        stroke: Float
    ) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            this.textSize = textSize
            color = textColor
            letterSpacing = 0.14f
            textAlign = Paint.Align.CENTER
        }
        val textBounds = Rect()
        textPaint.getTextBounds(label, 0, label.length, textBounds)
        val padH = textSize * 0.65f
        val padV = textSize * 0.38f
        val halfW = textBounds.width() / 2f + padH
        val halfH = textBounds.height() / 2f + padV

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = borderColor
            strokeWidth = stroke
            strokeJoin = Paint.Join.MITER
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angleDeg)
        if (Color.alpha(fillColor) > 0) {
            canvas.drawRect(-halfW, -halfH, halfW, halfH, fillPaint)
        }
        canvas.drawRect(-halfW, -halfH, halfW, halfH, borderPaint)
        val baseline = -(textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, 0f, baseline, textPaint)
        canvas.restore()
    }

    private fun drawControlBar(
        canvas: Canvas,
        isPlaying: Boolean,
        accent: Int,
        stroke: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val totalW = right - left
        val cellW = totalW / 3f
        val x1 = left + cellW
        val x2 = left + cellW * 2f
        val cy = (top + bottom) / 2f
        val iconSize = (bottom - top) * 0.43f

        // Center solid accent-filled play/pause cell
        val centerFill = Paint().apply {
            style = Paint.Style.FILL
            color = accent
        }
        canvas.drawRect(x1, top, x2, bottom, centerFill)

        // Vertical brutalist dividers
        val divPaint = Paint().apply {
            color = accent
            strokeWidth = stroke
            style = Paint.Style.STROKE
        }
        canvas.drawLine(x1, top, x1, bottom, divPaint)
        canvas.drawLine(x2, top, x2, bottom, divPaint)

        // Left: |< Previous
        val iconAccent = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FG_PAPER_WHITE
            style = Paint.Style.FILL
        }
        val prevCx = left + cellW / 2f
        val barW = iconSize * 0.22f
        canvas.drawRect(
            prevCx - iconSize * 0.62f,
            cy - iconSize * 0.55f,
            prevCx - iconSize * 0.62f + barW,
            cy + iconSize * 0.55f,
            iconAccent
        )
        val prevTri = Path().apply {
            moveTo(prevCx - iconSize * 0.32f, cy)
            lineTo(prevCx + iconSize * 0.58f, cy - iconSize * 0.55f)
            lineTo(prevCx + iconSize * 0.58f, cy + iconSize * 0.55f)
            close()
        }
        canvas.drawPath(prevTri, iconAccent)

        // Center: inverted Play or Pause glyph on solid accent fill
        val invertedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BG_MATTE_BLACK
            style = Paint.Style.FILL
        }
        val centerCx = x1 + cellW / 2f
        if (isPlaying) {
            val pauseBarW = iconSize * 0.28f
            val gap = iconSize * 0.16f
            canvas.drawRect(
                centerCx - gap - pauseBarW,
                cy - iconSize * 0.55f,
                centerCx - gap,
                cy + iconSize * 0.55f,
                invertedPaint
            )
            canvas.drawRect(
                centerCx + gap,
                cy - iconSize * 0.55f,
                centerCx + gap + pauseBarW,
                cy + iconSize * 0.55f,
                invertedPaint
            )
        } else {
            val playTri = Path().apply {
                moveTo(centerCx - iconSize * 0.38f, cy - iconSize * 0.58f)
                lineTo(centerCx + iconSize * 0.56f, cy)
                lineTo(centerCx - iconSize * 0.38f, cy + iconSize * 0.58f)
                close()
            }
            canvas.drawPath(playTri, invertedPaint)
        }

        // Right: >| Next
        val nextCx = x2 + cellW / 2f
        val nextTri = Path().apply {
            moveTo(nextCx + iconSize * 0.32f, cy)
            lineTo(nextCx - iconSize * 0.58f, cy - iconSize * 0.55f)
            lineTo(nextCx - iconSize * 0.58f, cy + iconSize * 0.55f)
            close()
        }
        canvas.drawPath(nextTri, iconAccent)
        canvas.drawRect(
            nextCx + iconSize * 0.62f - barW,
            cy - iconSize * 0.55f,
            nextCx + iconSize * 0.62f,
            cy + iconSize * 0.55f,
            iconAccent
        )
    }

    private fun drawBottomStrip(
        canvas: Canvas,
        state: MediaTrackState,
        displayPositionMs: Long,
        accent: Int,
        fonts: PosterFonts,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val h = bottom - top
        val padX = (right - left) * 0.024f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.mono
            textSize = h * 0.46f
            letterSpacing = 0.07f
        }
        val baseline = top + h / 2f - (paint.descent() + paint.ascent()) / 2f

        paint.textAlign = Paint.Align.LEFT
        paint.color = FG_PAPER_WHITE
        val timeText = if (state.showRemainingTime && state.durationMs > 0L) {
            val remainingMs = (state.durationMs - displayPositionMs).coerceAtLeast(0L)
            "-${formatMs(remainingMs)} / ${formatMs(state.durationMs)}"
        } else {
            "${formatMs(displayPositionMs)} / ${formatMs(state.durationMs)}"
        }
        canvas.drawText(timeText, left + padX, baseline, paint)

        paint.textAlign = Paint.Align.RIGHT
        paint.color = accent
        canvas.drawText("YT MUSIC • PREMIUM // HI-FI", right - padX, baseline, paint)
    }

    private fun extractTheme(bitmap: Bitmap?): PosterTheme {
        if (bitmap == null || bitmap.isRecycled) return PosterTheme(FALLBACK_AMBER, "AMBER NOCTURNE")

        val palette = Palette.from(bitmap)
            .maximumColorCount(16)
            .generate()

        val rawColor = palette.vibrantSwatch?.rgb
            ?: palette.lightVibrantSwatch?.rgb
            ?: palette.dominantSwatch?.rgb
            ?: palette.mutedSwatch?.rgb
            ?: FALLBACK_AMBER

        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(rawColor, hsl)

        // Grayscale / very muted cover -> keep signature Amber Nocturne fallback
        if (hsl[1] < 0.14f) {
            return PosterTheme(FALLBACK_AMBER, "AMBER NOCTURNE")
        }

        // Clamp saturation and lightness for high contrast on #0B0B0D
        hsl[1] = hsl[1].coerceIn(0.55f, 0.90f)
        hsl[2] = hsl[2].coerceIn(0.56f, 0.72f)
        val clamped = ColorUtils.HSLToColor(hsl)

        val name = when {
            hsl[0] < 20f || hsl[0] >= 340f -> "CRIMSON NOIR"
            hsl[0] < 48f -> "AMBER NOCTURNE"
            hsl[0] < 72f -> "SODIUM GOLD"
            hsl[0] < 160f -> "EMERALD TAPE"
            hsl[0] < 205f -> "CYAN STATIC"
            hsl[0] < 255f -> "COBALT HAZE"
            hsl[0] < 305f -> "VIOLET FILM"
            else -> "ROSE 35MM"
        }
        return PosterTheme(clamped, name)
    }

    private fun desaturateColor(color: Int, factor: Float): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color, hsl)
        hsl[1] = (hsl[1] * factor).coerceIn(0f, 1f)
        hsl[2] = (hsl[2] * 0.85f).coerceIn(0.35f, 0.65f)
        return ColorUtils.HSLToColor(hsl)
    }

    private fun centerCropSquareRect(width: Int, height: Int): Rect {
        return if (width >= height) {
            val offset = (width - height) / 2
            Rect(offset, 0, offset + height, height)
        } else {
            val offset = (height - width) / 2
            Rect(0, offset, width, offset + width)
        }
    }

    private fun loadFonts(context: Context): PosterFonts {
        cachedFonts?.let { return it }
        val fonts = PosterFonts(
            title = loadFontOrFallback(
                context = context,
                name = FONT_TITLE,
                fallback = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            ),
            typewriter = loadFontOrFallback(
                context = context,
                name = FONT_TYPEWRITER,
                fallback = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            ),
            mono = loadFontOrFallback(
                context = context,
                name = FONT_MONO,
                fallback = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            )
        )
        cachedFonts = fonts
        return fonts
    }

    private fun loadFontOrFallback(context: Context, name: String, fallback: Typeface): Typeface {
        val resId = context.resources.getIdentifier(name, "font", context.packageName)
        if (resId == 0) return fallback
        return runCatching { ResourcesCompat.getFont(context, resId) }.getOrNull() ?: fallback
    }

    private fun formatMs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }

    private fun formatCompactMs(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%d.%02d", minutes, seconds)
    }

    /**
     * Renders the compact 2:3 vertical brutalist poster layout (540x810 ARGB_8888) off the main thread.
     * Kept completely separate from the 4:3 brutalist render() pipeline.
     */
    suspend fun renderCompactPoster(
        context: Context,
        state: MediaTrackState,
        albumArt: Bitmap? = state.albumArtBitmap,
        displayPositionMs: Long = state.currentPositionMs(),
        width: Int = 540,
        height: Int = 810
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = width.toFloat()
        val h = height.toFloat()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        val fonts = loadFonts(context.applicationContext)
        val monoBold = Typeface.create(fonts.mono, Typeface.BOLD)
        val theme = extractBoostedCompactTheme(albumArt)
        val accent = theme.accent
        val isPaused = state.hasActiveSession && !state.isPlaying
        val effectiveAccent = if (isPaused) desaturateColor(accent, 0.62f) else accent
        val onAccentColor = contrastColorFor(effectiveAccent)

        val stroke = (w * 0.0042f).coerceAtLeast(2.2f)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = effectiveAccent
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeJoin = Paint.Join.MITER
            strokeCap = Paint.Cap.SQUARE
        }
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ColorUtils.setAlphaComponent(effectiveAccent, 210)
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeJoin = Paint.Join.MITER
            strokeCap = Paint.Cap.SQUARE
        }

        // 1. Deep matte obsidian background (#0B0B0D) + faint horizontal scanlines + film grain
        canvas.drawColor(BG_MATTE_BLACK)
        drawScanlines(canvas, w, h)
        drawFilmGrain(canvas, w, h)

        // ~4% safe inset margin so Pixel Launcher's rounded corners never clip the brutalist frame
        val insetX = w * 0.04f
        val insetY = h * 0.04f
        val pad = stroke / 2f
        val innerLeft = insetX + pad
        val innerTop = insetY + pad
        val innerRight = w - insetX - pad
        val innerBottom = h - insetY - pad
        val innerW = innerRight - innerLeft
        val innerH = innerBottom - innerTop

        // Exact normalized grid boundaries matching ytm_poster_widget_compact.xml
        val topStripBottom = innerTop + innerH * 0.065f
        val artBottom = innerTop + innerH * 0.495f
        val midBottom = innerTop + innerH * 0.705f
        val stampBottom = innerTop + innerH * 0.805f
        val midSplitX = innerLeft + innerW * 0.32f

        // 2. Slim top metadata strip (CH-01 // LIVE | SIDE A // <THEME>)
        drawCompactTopStrip(
            canvas = canvas,
            state = state,
            themeName = theme.name,
            accent = effectiveAccent,
            monoBold = monoBold,
            left = innerLeft,
            top = innerTop,
            right = innerRight,
            bottom = topStripBottom
        )

        // 3. Album art chamber (0dp sharp square + L-bracket framing marks)
        drawCompactAlbumArt(
            canvas = canvas,
            albumArt = albumArt,
            accent = effectiveAccent,
            isPaused = isPaused,
            monoBold = monoBold,
            left = innerLeft,
            top = topStripBottom,
            right = innerRight,
            bottom = artBottom
        )

        // 4. Middle-left (32%): Rotating monochrome vinyl disc + accent progress ring
        drawCompactVinylDisc(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            isPaused = isPaused,
            left = innerLeft,
            top = artBottom,
            right = midSplitX,
            bottom = midBottom
        )

        // 5. Middle-right (68%): Heavy condensed title w/ offset shadow, accent uppercase artist, bold mono clock
        drawCompactTrackMeta(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            fonts = fonts,
            monoBold = monoBold,
            left = midSplitX,
            top = artBottom,
            right = innerRight,
            bottom = midBottom
        )

        // 6. Stamp row (3 chunky brutalist cells: SHF | RPT | + LIKE / LIKED)
        drawCompactStampRow(
            canvas = canvas,
            state = state,
            accent = effectiveAccent,
            onAccentColor = onAccentColor,
            monoBold = monoBold,
            stroke = stroke,
            left = innerLeft,
            top = midBottom,
            right = innerRight,
            bottom = stampBottom
        )

        // 7. Bottom ~20% main transport row (3 oversized blocks: |< | solid-accent Play/Pause | >|)
        drawCompactControlBar(
            canvas = canvas,
            state = state,
            accent = effectiveAccent,
            onAccentColor = onAccentColor,
            stroke = stroke,
            left = innerLeft,
            top = stampBottom,
            right = innerRight,
            bottom = innerBottom
        )

        // 8. Sharp 0dp internal horizontal/vertical grid dividers + outer accent border
        canvas.drawLine(innerLeft, topStripBottom, innerRight, topStripBottom, dividerPaint)
        canvas.drawLine(innerLeft, artBottom, innerRight, artBottom, dividerPaint)
        canvas.drawLine(innerLeft, midBottom, innerRight, midBottom, dividerPaint)
        canvas.drawLine(innerLeft, stampBottom, innerRight, stampBottom, dividerPaint)
        canvas.drawLine(midSplitX, artBottom, midSplitX, midBottom, dividerPaint)
        canvas.drawRect(innerLeft, innerTop, innerRight, innerBottom, borderPaint)

        bitmap
    }

    private fun extractBoostedCompactTheme(bitmap: Bitmap?): PosterTheme {
        if (bitmap == null || bitmap.isRecycled) return PosterTheme(FALLBACK_AMBER, "AMBER NOCTURNE")

        val palette = Palette.from(bitmap)
            .maximumColorCount(16)
            .generate()

        val rawColor = palette.vibrantSwatch?.rgb
            ?: palette.lightVibrantSwatch?.rgb
            ?: palette.dominantSwatch?.rgb
            ?: palette.darkVibrantSwatch?.rgb
            ?: palette.mutedSwatch?.rgb
            ?: FALLBACK_AMBER

        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(rawColor, hsl)

        // Keep signature Amber Nocturne for near-monochrome covers
        if (hsl[1] < 0.12f) {
            return PosterTheme(FALLBACK_AMBER, "AMBER NOCTURNE")
        }

        // Higher saturation and brightness floor so muted covers pop vividly on #0B0B0D
        hsl[1] = hsl[1].coerceIn(0.72f, 0.96f)
        hsl[2] = hsl[2].coerceIn(0.55f, 0.70f)
        val boosted = ColorUtils.HSLToColor(hsl)

        val name = when {
            hsl[0] < 20f || hsl[0] >= 340f -> "CRIMSON NOIR"
            hsl[0] < 48f -> "AMBER NOCTURNE"
            hsl[0] < 72f -> "SODIUM GOLD"
            hsl[0] < 160f -> "EMERALD TAPE"
            hsl[0] < 205f -> "CYAN STATIC"
            hsl[0] < 255f -> "COBALT HAZE"
            hsl[0] < 305f -> "VIOLET FILM"
            else -> "ROSE 35MM"
        }
        return PosterTheme(boosted, name)
    }

    private fun contrastColorFor(bgColor: Int): Int {
        return if (ColorUtils.calculateLuminance(bgColor) > 0.36) BG_MATTE_BLACK else Color.WHITE
    }

    private fun drawCompactTopStrip(
        canvas: Canvas,
        state: MediaTrackState,
        themeName: String,
        accent: Int,
        monoBold: Typeface,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val h = bottom - top
        val padX = (right - left) * 0.032f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = monoBold
            textSize = h * 0.42f
            letterSpacing = 0.08f
            color = accent
        }
        val baseline = top + h / 2f - (paint.descent() + paint.ascent()) / 2f

        paint.textAlign = Paint.Align.LEFT
        val leftTag = when {
            !state.hasActiveSession -> "CH-00 // STANDBY"
            state.isPlaying -> "CH-01 // LIVE"
            else -> "CH-00 // PAUSED"
        }
        canvas.drawText(leftTag, left + padX, baseline, paint)

        paint.textAlign = Paint.Align.RIGHT
        canvas.drawText("SIDE A // $themeName", right - padX, baseline, paint)
    }

    private fun drawCompactAlbumArt(
        canvas: Canvas,
        albumArt: Bitmap?,
        accent: Int,
        isPaused: Boolean,
        monoBold: Typeface,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val bandW = right - left
        val bandH = bottom - top
        val framePad = min(bandW, bandH) * 0.042f

        // Corner L-bracket framing marks around the art chamber
        drawCornerBrackets(
            canvas = canvas,
            left = left + framePad,
            top = top + framePad,
            right = right - framePad,
            bottom = bottom - framePad,
            arm = min(bandW, bandH) * 0.075f,
            color = accent,
            stroke = (bandW * 0.0055f).coerceAtLeast(2.2f)
        )

        val artMargin = framePad * 1.65f
        val side = min(bandW - artMargin * 2f, bandH - artMargin * 2f).coerceAtLeast(10f)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rect = RectF(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)

        // Sharp 0dp brutalist album cover
        if (albumArt != null && !albumArt.isRecycled) {
            val srcRect = centerCropSquareRect(albumArt.width, albumArt.height)
            val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (isPaused) {
                val cm = ColorMatrix().apply { setSaturation(0.28f) }
                artPaint.colorFilter = ColorMatrixColorFilter(cm)
                artPaint.alpha = 205
            }
            canvas.drawBitmap(albumArt, srcRect, rect, artPaint)
        } else {
            val bgPaint = Paint().apply { color = Color.parseColor("#16161A") }
            canvas.drawRect(rect, bgPaint)
            val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = ColorUtils.setAlphaComponent(accent, 95)
                strokeWidth = 2.2f
            }
            canvas.drawCircle(cx, cy, side * 0.34f, groovePaint)
            canvas.drawCircle(cx, cy, side * 0.21f, groovePaint)
            canvas.drawCircle(cx, cy, side * 0.08f, groovePaint)
        }

        // Crisp 0dp accent border around the art square
        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(accent, 220)
            strokeWidth = (bandW * 0.0045f).coerceAtLeast(2f)
        }
        canvas.drawRect(rect, outlinePaint)

        // Tilted brutalist PAUSED stamp when paused
        if (isPaused) {
            drawStampBadge(
                canvas = canvas,
                label = "PAUSED",
                cx = cx,
                cy = cy,
                angleDeg = -7f,
                borderColor = FG_PAPER_WHITE,
                fillColor = Color.argb(220, 11, 11, 13),
                textColor = FG_PAPER_WHITE,
                textSize = side * 0.095f,
                typeface = monoBold,
                stroke = 2.5f
            )
        }
    }

    private fun drawCompactVinylDisc(
        canvas: Canvas,
        state: MediaTrackState,
        displayPositionMs: Long,
        accent: Int,
        isPaused: Boolean,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val w = right - left
        val h = bottom - top
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val ringR = min(w, h) * 0.40f
        val outerR = ringR * 0.86f
        val innerR = outerR * 0.46f
        val holeR = outerR * 0.14f

        // Accent progress ring surrounding the rotating vinyl disc
        val progress = if (state.durationMs > 0L) {
            (displayPositionMs.toFloat() / state.durationMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val ringRect = RectF(cx - ringR, cy - ringR, cx + ringR, cy + ringR)
        val trackRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_MUTED, 75)
            strokeWidth = (ringR * 0.095f).coerceAtLeast(3f)
        }
        canvas.drawCircle(cx, cy, ringR, trackRingPaint)

        if (state.hasActiveSession && progress > 0f) {
            val progressRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = accent
                strokeWidth = (ringR * 0.095f).coerceAtLeast(3f)
                strokeCap = Paint.Cap.BUTT
            }
            canvas.drawArc(ringRect, -90f, progress * 360f, false, progressRingPaint)
        }

        // Rotating monochrome vinyl disc inside the accent ring
        val rotationDeg = ((displayPositionMs / 1000f) * 18f) % 360f
        val discAlpha = if (isPaused) 145 else 235

        canvas.save()
        canvas.rotate(rotationDeg, cx, cy)

        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#16161A")
        }
        canvas.drawCircle(cx, cy, outerR, basePaint)

        val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, discAlpha)
            strokeWidth = (outerR * 0.06f).coerceAtLeast(2f)
        }
        canvas.drawCircle(cx, cy, outerR, outerRingPaint)

        val midGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_MUTED, (discAlpha * 0.45f).toInt())
            strokeWidth = (outerR * 0.03f).coerceAtLeast(1.2f)
        }
        canvas.drawCircle(cx, cy, outerR * 0.72f, midGroovePaint)

        val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(accent, discAlpha)
            strokeWidth = (outerR * 0.055f).coerceAtLeast(1.8f)
        }
        canvas.drawCircle(cx, cy, innerR, innerRingPaint)

        // Two diagonal highlight slashes
        val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, (discAlpha * 0.80f).toInt())
            strokeWidth = (outerR * 0.055f).coerceAtLeast(2f)
            strokeCap = Paint.Cap.SQUARE
        }
        val slashArcRect = RectF(cx - outerR * 0.78f, cy - outerR * 0.78f, cx + outerR * 0.78f, cy + outerR * 0.78f)
        canvas.drawArc(slashArcRect, -58f, 26f, false, slashPaint)
        canvas.drawArc(slashArcRect, 122f, 26f, false, slashPaint)

        // Center spindle hole
        val holeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = BG_MATTE_BLACK
        }
        canvas.drawCircle(cx, cy, holeR, holeFill)
        canvas.drawCircle(cx, cy, holeR, outerRingPaint)

        canvas.restore()
    }

    private fun drawCompactTrackMeta(
        canvas: Canvas,
        state: MediaTrackState,
        displayPositionMs: Long,
        accent: Int,
        fonts: PosterFonts,
        monoBold: Typeface,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val w = right - left
        val h = bottom - top
        val padX = w * 0.055f
        val startX = left + padX
        val availW = (w - padX * 2f).coerceAtLeast(10f)

        // 1. Heavy condensed uppercase display title with hard offset accent drop-shadow
        val rawTitle = when {
            state.title.isNotBlank() -> state.title.uppercase(Locale.US)
            state.hasActiveSession -> "UNTITLED TRACK"
            else -> "NO SIGNAL"
        }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.title
            textSize = h * 0.275f
            letterSpacing = 0.02f
            color = FG_PAPER_WHITE
        }
        val ellipsizedTitle = TextUtils.ellipsize(rawTitle, titlePaint, availW, TextUtils.TruncateAt.END).toString()
        val titleY = top + h * 0.34f
        val shadowOffset = (w * 0.008f).coerceIn(2f, 3.5f)

        val shadowPaint = TextPaint(titlePaint).apply {
            color = accent
        }
        canvas.drawText(ellipsizedTitle, startX + shadowOffset, titleY + shadowOffset, shadowPaint)
        canvas.drawText(ellipsizedTitle, startX, titleY, titlePaint)

        // 2. Wide letter-spaced uppercase artist name in boosted accent color
        val rawArtist = when {
            state.artist.isNotBlank() -> state.artist.uppercase(Locale.US)
            state.hasActiveSession -> "UNKNOWN ARTIST"
            else -> "OPEN YT MUSIC"
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = h * 0.135f
            letterSpacing = 0.14f
            color = accent
        }
        val ellipsizedArtist = TextUtils.ellipsize(rawArtist, artistPaint, availW, TextUtils.TruncateAt.END).toString()
        val artistY = titleY + h * 0.23f
        canvas.drawText(ellipsizedArtist, startX, artistY, artistPaint)

        // Subtle horizontal hairline above timestamp readout
        val ruleY = top + h * 0.67f
        val rulePaint = Paint().apply {
            color = ColorUtils.setAlphaComponent(accent, 95)
            strokeWidth = 1.5f
        }
        canvas.drawLine(startX, ruleY, right - padX, ruleY, rulePaint)

        // 3. Bold monospace cassette/sampler timestamp readout (honors showRemainingTime)
        val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = monoBold
            textSize = h * 0.145f
            letterSpacing = 0.08f
            color = FG_PAPER_WHITE
        }
        val timeText = if (state.showRemainingTime && state.durationMs > 0L) {
            val remainingMs = (state.durationMs - displayPositionMs).coerceAtLeast(0L)
            "-${formatMs(remainingMs)} / ${formatMs(state.durationMs)}"
        } else {
            "${formatMs(displayPositionMs)} / ${formatMs(state.durationMs)}"
        }
        val timeCenterY = (ruleY + bottom) / 2f
        val timeBaseline = timeCenterY - (timePaint.descent() + timePaint.ascent()) / 2f
        canvas.drawText(timeText, startX, timeBaseline, timePaint)
    }

    private fun drawCompactStampRow(
        canvas: Canvas,
        state: MediaTrackState,
        accent: Int,
        onAccentColor: Int,
        monoBold: Typeface,
        stroke: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val totalW = right - left
        val cellW = totalW / 3f
        val h = bottom - top
        val x1 = left + cellW
        val x2 = left + cellW * 2f

        val fillPaint = Paint().apply { style = Paint.Style.FILL }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = monoBold
            textSize = h * 0.34f
            letterSpacing = 0.10f
            textAlign = Paint.Align.CENTER
        }
        val baseline = top + h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f

        // Cell 0: SHF
        val shfActive = state.isShuffleEnabled
        if (shfActive) {
            fillPaint.color = accent
            canvas.drawRect(left, top, x1, bottom, fillPaint)
            textPaint.color = onAccentColor
        } else {
            textPaint.color = FG_MUTED
        }
        canvas.drawText("SHF", left + cellW / 2f, baseline, textPaint)

        // Cell 1: RPT / RPT 1 / RPT ALL
        val rptActive = state.isRepeatActive
        val rptLabel = state.repeatModeLabel.ifBlank { "RPT" }
        if (rptActive) {
            fillPaint.color = accent
            canvas.drawRect(x1, top, x2, bottom, fillPaint)
            textPaint.color = onAccentColor
        } else {
            textPaint.color = FG_MUTED
        }
        canvas.drawText(rptLabel, x1 + cellW / 2f, baseline, textPaint)

        // Cell 2: + LIKE / LIKED (solid accent fill when liked, accent-tinted outline text when not liked)
        val isLiked = state.isLiked == true
        val likeLabel = if (isLiked) "LIKED" else "+ LIKE"
        if (isLiked) {
            fillPaint.color = accent
            canvas.drawRect(x2, top, right, bottom, fillPaint)
            textPaint.color = onAccentColor
        } else {
            textPaint.color = accent
        }
        canvas.drawText(likeLabel, x2 + cellW / 2f, baseline, textPaint)

        // Crisp 2px vertical dividers between the 3 stamp cells
        val divPaint = Paint().apply {
            color = ColorUtils.setAlphaComponent(accent, 210)
            strokeWidth = stroke
            style = Paint.Style.STROKE
        }
        canvas.drawLine(x1, top, x1, bottom, divPaint)
        canvas.drawLine(x2, top, x2, bottom, divPaint)
    }

    private fun drawCompactControlBar(
        canvas: Canvas,
        state: MediaTrackState,
        accent: Int,
        onAccentColor: Int,
        stroke: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val totalW = right - left
        val cellW = totalW / 3f
        val h = bottom - top
        val x1 = left + cellW
        val x2 = left + cellW * 2f
        val cy = (top + bottom) / 2f
        val iconSize = min(cellW, h) * 0.44f

        // Center cell: full solid-accent Play/Pause transport block
        val centerFill = Paint().apply {
            style = Paint.Style.FILL
            color = accent
        }
        canvas.drawRect(x1, top, x2, bottom, centerFill)

        // Crisp vertical dividers
        val divPaint = Paint().apply {
            color = accent
            strokeWidth = stroke
            style = Paint.Style.STROKE
        }
        canvas.drawLine(x1, top, x1, bottom, divPaint)
        canvas.drawLine(x2, top, x2, bottom, divPaint)

        // Cell 0: Oversized |< Prev
        val navPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FG_PAPER_WHITE
            style = Paint.Style.FILL
        }
        val prevCx = left + cellW / 2f
        val barW = iconSize * 0.24f
        canvas.drawRect(
            prevCx - iconSize * 0.64f,
            cy - iconSize * 0.56f,
            prevCx - iconSize * 0.64f + barW,
            cy + iconSize * 0.56f,
            navPaint
        )
        val prevTri = Path().apply {
            moveTo(prevCx - iconSize * 0.30f, cy)
            lineTo(prevCx + iconSize * 0.60f, cy - iconSize * 0.56f)
            lineTo(prevCx + iconSize * 0.60f, cy + iconSize * 0.56f)
            close()
        }
        canvas.drawPath(prevTri, navPaint)

        // Cell 1: Oversized high-contrast Play/Pause glyph on solid accent block
        val centerIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = onAccentColor
            style = Paint.Style.FILL
        }
        val playCx = x1 + cellW / 2f
        if (state.isPlaying) {
            val pBarW = iconSize * 0.30f
            val gap = iconSize * 0.16f
            canvas.drawRect(playCx - gap - pBarW, cy - iconSize * 0.58f, playCx - gap, cy + iconSize * 0.58f, centerIconPaint)
            canvas.drawRect(playCx + gap, cy - iconSize * 0.58f, playCx + gap + pBarW, cy + iconSize * 0.58f, centerIconPaint)
        } else {
            val playTri = Path().apply {
                moveTo(playCx - iconSize * 0.38f, cy - iconSize * 0.60f)
                lineTo(playCx + iconSize * 0.60f, cy)
                lineTo(playCx - iconSize * 0.38f, cy + iconSize * 0.60f)
                close()
            }
            canvas.drawPath(playTri, centerIconPaint)
        }

        // Cell 2: Oversized >| Next
        val nextCx = x2 + cellW / 2f
        val nextTri = Path().apply {
            moveTo(nextCx + iconSize * 0.30f, cy)
            lineTo(nextCx - iconSize * 0.60f, cy - iconSize * 0.56f)
            lineTo(nextCx - iconSize * 0.60f, cy + iconSize * 0.56f)
            close()
        }
        canvas.drawPath(nextTri, navPaint)
        canvas.drawRect(
            nextCx + iconSize * 0.64f - barW,
            cy - iconSize * 0.56f,
            nextCx + iconSize * 0.64f,
            cy + iconSize * 0.56f,
            navPaint
        )
    }
}
