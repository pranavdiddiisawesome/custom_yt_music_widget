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
     * Renders the compact 2:3 vertical music-card layout (540x810 ARGB_8888) off the main thread.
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
        val theme = extractTheme(albumArt)
        val accent = theme.accent
        val isPaused = state.hasActiveSession && !state.isPlaying
        val effectiveAccent = if (isPaused) desaturateColor(accent, 0.55f) else accent

        // 1. Matte charcoal background (#141414) + subtle grain
        canvas.drawColor(Color.parseColor("#141414"))
        drawFilmGrain(canvas, w, h)

        // Generous rounded-corner safe inset matching ytm_poster_widget_compact.xml
        val insetX = w * 0.055f
        val insetY = h * 0.045f
        val innerLeft = insetX
        val innerTop = insetY
        val innerRight = w - insetX
        val innerBottom = h - insetY
        val innerW = innerRight - innerLeft
        val innerH = innerBottom - innerTop

        val artBottom = innerTop + innerH * 0.55f
        val midBottom = innerTop + innerH * 0.83f
        val midSplitX = innerLeft + innerW * 0.34f

        // 2. Top ~55%: Large square album art with slightly rounded corners
        drawCompactAlbumArt(
            canvas = canvas,
            albumArt = albumArt,
            accent = effectiveAccent,
            isPaused = isPaused,
            left = innerLeft,
            top = innerTop,
            right = innerRight,
            bottom = artBottom
        )

        // 3. Middle-left (~34% width): Minimalist monochrome rotating vinyl disc
        drawCompactVinylDisc(
            canvas = canvas,
            displayPositionMs = displayPositionMs,
            isPaused = isPaused,
            left = innerLeft,
            top = artBottom,
            right = midSplitX,
            bottom = midBottom
        )

        // 4. Middle-right (~66% width): Bold title, accent artist, retro M.SS - M.SS timestamp
        drawCompactTrackMeta(
            canvas = canvas,
            state = state,
            displayPositionMs = displayPositionMs,
            accent = effectiveAccent,
            fonts = fonts,
            left = midSplitX,
            top = artBottom,
            right = innerRight,
            bottom = midBottom
        )

        // 5. Bottom ~17%: Evenly spaced 5-icon control bar (SHF, Prev, Play/Pause pill, Next, RPT)
        drawCompactControlBar(
            canvas = canvas,
            state = state,
            accent = effectiveAccent,
            fonts = fonts,
            left = innerLeft,
            top = midBottom,
            right = innerRight,
            bottom = innerBottom
        )

        bitmap
    }

    private fun drawCompactAlbumArt(
        canvas: Canvas,
        albumArt: Bitmap?,
        accent: Int,
        isPaused: Boolean,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val bandW = right - left
        val bandH = bottom - top
        val side = min(bandW, bandH * 0.96f)
        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val rect = RectF(cx - side / 2f, cy - side / 2f, cx + side / 2f, cy + side / 2f)
        val radius = side * 0.085f

        val clipPath = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }

        canvas.save()
        canvas.clipPath(clipPath)
        if (albumArt != null && !albumArt.isRecycled) {
            val srcRect = centerCropSquareRect(albumArt.width, albumArt.height)
            val artPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            if (isPaused) {
                val cm = ColorMatrix().apply { setSaturation(0.38f) }
                artPaint.colorFilter = ColorMatrixColorFilter(cm)
                artPaint.alpha = 215
            }
            canvas.drawBitmap(albumArt, srcRect, rect, artPaint)
        } else {
            canvas.drawColor(Color.parseColor("#1E1E22"))
            val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = ColorUtils.setAlphaComponent(accent, 90)
                strokeWidth = 2.5f
            }
            canvas.drawCircle(cx, cy, side * 0.34f, groovePaint)
            canvas.drawCircle(cx, cy, side * 0.21f, groovePaint)
            canvas.drawCircle(cx, cy, side * 0.08f, groovePaint)
        }
        canvas.restore()

        // Subtle crisp outline around the rounded album art card
        val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, 36)
            strokeWidth = 2f
        }
        canvas.drawRoundRect(rect, radius, radius, outlinePaint)
    }

    private fun drawCompactVinylDisc(
        canvas: Canvas,
        displayPositionMs: Long,
        isPaused: Boolean,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val w = right - left
        val h = bottom - top
        val cx = left + w * 0.46f
        val cy = (top + bottom) / 2f
        val outerR = min(w, h) * 0.39f
        val innerR = outerR * 0.46f
        val holeR = outerR * 0.14f

        val rotationDeg = ((displayPositionMs / 1000f) * 18f) % 360f
        val discAlpha = if (isPaused) 140 else 225

        canvas.save()
        canvas.rotate(rotationDeg, cx, cy)

        // Subtle filled dark disc base
        val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1B1B1F")
        }
        canvas.drawCircle(cx, cy, outerR, basePaint)

        // Outer monochrome ring
        val outerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, discAlpha)
            strokeWidth = (outerR * 0.065f).coerceAtLeast(2.2f)
        }
        canvas.drawCircle(cx, cy, outerR, outerRingPaint)

        // Subtle mid groove ring
        val midGroovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_MUTED, (discAlpha * 0.45f).toInt())
            strokeWidth = (outerR * 0.03f).coerceAtLeast(1.2f)
        }
        canvas.drawCircle(cx, cy, outerR * 0.73f, midGroovePaint)

        // Inner label ring
        val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, (discAlpha * 0.85f).toInt())
            strokeWidth = (outerR * 0.05f).coerceAtLeast(1.8f)
        }
        canvas.drawCircle(cx, cy, innerR, innerRingPaint)

        // Two diagonal highlight slashes (specular vinyl sheen)
        val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, (discAlpha * 0.75f).toInt())
            strokeWidth = (outerR * 0.055f).coerceAtLeast(2f)
            strokeCap = Paint.Cap.ROUND
        }
        val slashArcRect = RectF(cx - outerR * 0.78f, cy - outerR * 0.78f, cx + outerR * 0.78f, cy + outerR * 0.78f)
        canvas.drawArc(slashArcRect, -58f, 26f, false, slashPaint)
        canvas.drawArc(slashArcRect, 122f, 26f, false, slashPaint)

        // Subtle center spindle hole
        val holeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#141414")
        }
        canvas.drawCircle(cx, cy, holeR, holeFill)
        canvas.drawCircle(cx, cy, holeR, innerRingPaint)

        canvas.restore()
    }

    private fun drawCompactTrackMeta(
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
        val w = right - left
        val h = bottom - top
        val padLeft = w * 0.04f
        val padRight = w * 0.02f
        val startX = left + padLeft
        val availW = (w - padLeft - padRight).coerceAtLeast(10f)

        // 1. Clean bold title (single line with ellipsis)
        val rawTitle = when {
            state.title.isNotBlank() -> state.title
            state.hasActiveSession -> "Untitled Track"
            else -> "No Signal"
        }
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = h * 0.195f
            color = FG_PAPER_WHITE
        }
        val ellipsizedTitle = TextUtils.ellipsize(rawTitle, titlePaint, availW, TextUtils.TruncateAt.END).toString()
        val titleY = top + h * 0.34f
        canvas.drawText(ellipsizedTitle, startX, titleY, titlePaint)

        // 2. Artist name tinted in dynamic extracted accent color (single line with ellipsis)
        val rawArtist = when {
            state.artist.isNotBlank() -> state.artist
            state.hasActiveSession -> "Unknown Artist"
            else -> "Open YT Music"
        }
        val artistPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = h * 0.145f
            color = accent
        }
        val ellipsizedArtist = TextUtils.ellipsize(rawArtist, artistPaint, availW, TextUtils.TruncateAt.END).toString()
        val artistY = titleY + h * 0.21f
        canvas.drawText(ellipsizedArtist, startX, artistY, artistPaint)

        // 3. Stylized retro monospace / dot-matrix timestamp ("M.SS - M.SS" or "-M.SS - M.SS")
        val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = fonts.mono
            textSize = h * 0.135f
            letterSpacing = 0.08f
            color = ColorUtils.setAlphaComponent(FG_PAPER_WHITE, 215)
        }
        val leftPart = if (state.showRemainingTime && state.durationMs > 0L) {
            val remainingMs = (state.durationMs - displayPositionMs).coerceAtLeast(0L)
            "-${formatCompactMs(remainingMs)}"
        } else {
            formatCompactMs(displayPositionMs)
        }
        val rightPart = if (state.durationMs > 0L) formatCompactMs(state.durationMs) else "0.00"
        val timeY = artistY + h * 0.24f
        canvas.drawText("$leftPart - $rightPart", startX, timeY, timePaint)
    }

    private fun drawCompactControlBar(
        canvas: Canvas,
        state: MediaTrackState,
        accent: Int,
        fonts: PosterFonts,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float
    ) {
        val totalW = right - left
        val cellW = totalW / 5f
        val h = bottom - top
        val cy = (top + bottom) / 2f
        val iconR = min(cellW, h) * 0.24f
        val mutedColor = Color.parseColor("#8A8A92")

        // Cell 0: Shuffle icon
        val shfCx = left + cellW * 0.5f
        drawCompactShuffleIcon(
            canvas = canvas,
            cx = shfCx,
            cy = cy,
            r = iconR * 0.92f,
            color = if (state.isShuffleEnabled) accent else mutedColor
        )

        // Cell 1: Prev icon (|<)
        val prevCx = left + cellW * 1.5f
        val navPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FG_PAPER_WHITE
            style = Paint.Style.FILL
        }
        val barW = iconR * 0.24f
        canvas.drawRect(prevCx - iconR * 0.72f, cy - iconR * 0.65f, prevCx - iconR * 0.72f + barW, cy + iconR * 0.65f, navPaint)
        val prevTri = Path().apply {
            moveTo(prevCx - iconR * 0.36f, cy)
            lineTo(prevCx + iconR * 0.66f, cy - iconR * 0.65f)
            lineTo(prevCx + iconR * 0.66f, cy + iconR * 0.65f)
            close()
        }
        canvas.drawPath(prevTri, navPaint)

        // Cell 2: Bold Play/Pause pill tinted with dynamic accent color + crisp white glyph
        val playCx = left + cellW * 2.5f
        val pillHalfW = (cellW * 0.44f).coerceAtLeast(iconR * 1.35f)
        val pillHalfH = (h * 0.34f).coerceAtLeast(iconR * 1.05f)
        val pillRect = RectF(playCx - pillHalfW, cy - pillHalfH, playCx + pillHalfW, cy + pillHalfH)
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = accent
        }
        canvas.drawRoundRect(pillRect, pillHalfH, pillHalfH, pillPaint)

        val whiteGlyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        if (state.isPlaying) {
            val pBarW = iconR * 0.30f
            val gap = iconR * 0.18f
            canvas.drawRect(playCx - gap - pBarW, cy - iconR * 0.58f, playCx - gap, cy + iconR * 0.58f, whiteGlyph)
            canvas.drawRect(playCx + gap, cy - iconR * 0.58f, playCx + gap + pBarW, cy + iconR * 0.58f, whiteGlyph)
        } else {
            val playTri = Path().apply {
                moveTo(playCx - iconR * 0.36f, cy - iconR * 0.62f)
                lineTo(playCx + iconR * 0.62f, cy)
                lineTo(playCx - iconR * 0.36f, cy + iconR * 0.62f)
                close()
            }
            canvas.drawPath(playTri, whiteGlyph)
        }

        // Cell 3: Next icon (>|)
        val nextCx = left + cellW * 3.5f
        val nextTri = Path().apply {
            moveTo(nextCx + iconR * 0.36f, cy)
            lineTo(nextCx - iconR * 0.66f, cy - iconR * 0.65f)
            lineTo(nextCx - iconR * 0.66f, cy + iconR * 0.65f)
            close()
        }
        canvas.drawPath(nextTri, navPaint)
        canvas.drawRect(nextCx + iconR * 0.72f - barW, cy - iconR * 0.65f, nextCx + iconR * 0.72f, cy + iconR * 0.65f, navPaint)

        // Cell 4: Repeat icon (+ "1" badge if RPT 1)
        val rptCx = left + cellW * 4.5f
        drawCompactRepeatIcon(
            canvas = canvas,
            cx = rptCx,
            cy = cy,
            r = iconR * 0.92f,
            color = if (state.isRepeatActive) accent else mutedColor,
            isRepeatOne = state.repeatModeLabel == "RPT 1",
            fonts = fonts
        )
    }

    private fun drawCompactShuffleIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int
    ) {
        val stroke = (r * 0.17f).coerceAtLeast(2.4f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dx = r * 0.78f
        val dy = r * 0.52f
        val arrow = r * 0.28f

        // Crossing lines
        canvas.drawLine(cx - dx, cy + dy, cx + dx, cy - dy, p)
        canvas.drawLine(cx - dx, cy - dy, cx + dx, cy + dy, p)

        // Top-right arrowhead
        canvas.drawLine(cx + dx - arrow, cy - dy - arrow * 0.35f, cx + dx, cy - dy, p)
        canvas.drawLine(cx + dx - arrow * 0.35f, cy - dy + arrow, cx + dx, cy - dy, p)

        // Bottom-right arrowhead
        canvas.drawLine(cx + dx - arrow, cy + dy + arrow * 0.35f, cx + dx, cy + dy, p)
        canvas.drawLine(cx + dx - arrow * 0.35f, cy + dy - arrow, cx + dx, cy + dy, p)
    }

    private fun drawCompactRepeatIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        color: Int,
        isRepeatOne: Boolean,
        fonts: PosterFonts
    ) {
        val stroke = (r * 0.17f).coerceAtLeast(2.4f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val dx = r * 0.76f
        val dy = r * 0.48f
        val arrow = r * 0.26f

        // Top horizontal track -> right
        val topPath = Path().apply {
            moveTo(cx - dx, cy)
            lineTo(cx - dx, cy - dy)
            lineTo(cx + dx, cy - dy)
        }
        canvas.drawPath(topPath, p)
        canvas.drawLine(cx + dx - arrow, cy - dy - arrow, cx + dx, cy - dy, p)
        canvas.drawLine(cx + dx - arrow, cy - dy + arrow, cx + dx, cy - dy, p)

        // Bottom horizontal track -> left
        val bottomPath = Path().apply {
            moveTo(cx + dx, cy)
            lineTo(cx + dx, cy + dy)
            lineTo(cx - dx, cy + dy)
        }
        canvas.drawPath(bottomPath, p)
        canvas.drawLine(cx - dx + arrow, cy + dy - arrow, cx - dx, cy + dy, p)
        canvas.drawLine(cx - dx + arrow, cy + dy + arrow, cx - dx, cy + dy, p)

        if (isRepeatOne) {
            val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = fonts.mono
                textSize = r * 0.62f
                this.color = color
                textAlign = Paint.Align.CENTER
            }
            val baseline = cy - (badgePaint.descent() + badgePaint.ascent()) / 2f
            canvas.drawText("1", cx, baseline, badgePaint)
        }
    }
}
