// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\KaraokeFrameRenderer.kt
package com.banoi.karaoke

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import kotlin.math.sin

sealed class SlideSource(val durationMs: Long) {
    abstract fun getFrameBitmap(localTimeMs: Long): Bitmap?
    abstract fun release()

    class PhotoSource(private val bitmap: Bitmap, durationMs: Long) : SlideSource(durationMs) {
        override fun getFrameBitmap(localTimeMs: Long): Bitmap = bitmap
        override fun release() {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    class VideoSource(
        ctx: Context,
        uri: Uri,
        private val targetW: Int,
        private val targetH: Int,
        durationMs: Long
    ) : SlideSource(durationMs) {
        private val retriever = MediaMetadataRetriever().apply {
            setDataSource(ctx, uri)
        }
        private var cachedStep = -1L
        private var cachedBitmap: Bitmap? = null

        override fun getFrameBitmap(localTimeMs: Long): Bitmap? {
            val clampedMs = localTimeMs.coerceIn(0L, (durationMs - 50L).coerceAtLeast(0L))
            val step = clampedMs / 50L
            if (step == cachedStep && cachedBitmap != null && !cachedBitmap!!.isRecycled) {
                return cachedBitmap
            }
            val timeUs = step * 50_000L
            val bmp = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(
                        timeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST,
                        targetW,
                        targetH
                    )
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                cachedBitmap?.let { if (!it.isRecycled) it.recycle() }
                cachedBitmap = bmp
                cachedStep = step
            }
            return cachedBitmap
        }

        override fun release() {
            cachedBitmap?.let { if (!it.isRecycled) it.recycle() }
            cachedBitmap = null
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }
}

class KaraokeFrameRenderer(
    private val width: Int,
    private val height: Int,
    private val slides: List<SlideSource>,
    private val lyrics: List<LyricLine>,
    private val songTitle: String,
    private val effect: SlideEffect,
    private val colorStyle: KaraokeColorStyle = KaraokeColorStyle.BLUE_WHITE,
    private val lyricOffsetMs: Long = 0L
) {
    private data class Particle(
        val seedX: Float,
        val seedY: Float,
        val radius: Float,
        val speedY: Float,
        val swayAmp: Float,
        val phase: Float,
        val color: Int
    )

    private val uiScale = width / 1280f
    private val transitionMs = 1000L
    private val cycleDurationMs: Long = slides.sumOf { it.durationMs }.coerceAtLeast(1000L)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgDimPaint = Paint().apply { color = Color.argb(145, 18, 12, 10) }
    private val frameBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * uiScale
        color = Color.argb(190, 255, 244, 214)
    }

    private val bottomScrimPaint = Paint().apply {
        shader = LinearGradient(
            0f, height * 0.60f, 0f, height.toFloat(),
            intArrayOf(Color.TRANSPARENT, Color.argb(170, 0, 0, 0), Color.argb(230, 0, 0, 0)),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDE68A")
        textSize = 48f * uiScale
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        setShadowLayer(8f * uiScale, 0f, 3f * uiScale, Color.BLACK)
    }

    // Classic Vietnamese Karaoke Paints (Arirang / Trong Hieu style)
    private val unsungOuterStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f * uiScale
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = when (colorStyle) {
            KaraokeColorStyle.BLUE_WHITE -> Color.parseColor("#001933")
            KaraokeColorStyle.GOLD_RED -> Color.parseColor("#1A0500")
            KaraokeColorStyle.PINK_WHITE -> Color.parseColor("#2B0022")
        }
    }

    private val unsungFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
    }

    // Sung text has a crisp contrasting outer halo + vibrant fill (iconic Vietnamese karaoke look)
    private val sungOuterStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 11f * uiScale
        strokeJoin = Paint.Join.ROUND
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = when (colorStyle) {
            KaraokeColorStyle.BLUE_WHITE -> Color.WHITE
            KaraokeColorStyle.GOLD_RED -> Color.parseColor("#991B1B")
            KaraokeColorStyle.PINK_WHITE -> Color.WHITE
        }
    }

    private val sungFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.LEFT
        color = when (colorStyle) {
            KaraokeColorStyle.BLUE_WHITE -> Color.parseColor("#0066FF") // Royal blue karaoke sweep
            KaraokeColorStyle.GOLD_RED -> Color.parseColor("#FACC15")   // Bright gold
            KaraokeColorStyle.PINK_WHITE -> Color.parseColor("#EC4899") // Vibrant lotus pink
        }
    }

    private val countdownDotFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = when (colorStyle) {
            KaraokeColorStyle.BLUE_WHITE -> Color.parseColor("#38BDF8")
            KaraokeColorStyle.GOLD_RED -> Color.parseColor("#FACC15")
            KaraokeColorStyle.PINK_WHITE -> Color.parseColor("#F472B6")
        }
    }

    private val countdownDotStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * uiScale
        color = Color.WHITE
    }

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val particles: List<Particle> = List(28) { i ->
        val colors = intArrayOf(
            Color.argb(140, 255, 226, 138),
            Color.argb(130, 255, 182, 193),
            Color.argb(120, 255, 255, 224)
        )
        Particle(
            seedX = ((i * 73) % 100) / 100f,
            seedY = ((i * 41) % 100) / 100f,
            radius = (5f + (i % 5) * 3.5f) * uiScale,
            speedY = 0.04f + (i % 4) * 0.015f,
            swayAmp = (18f + (i % 3) * 14f) * uiScale,
            phase = i * 0.7f,
            color = colors[i % colors.size]
        )
    }

    private val matrix = Matrix()

    fun drawFrame(canvas: Canvas, timeMs: Long) {
        canvas.drawColor(Color.parseColor("#120E0C"))

        if (slides.isNotEmpty()) {
            val cycleIdx = (timeMs / cycleDurationMs).toInt()
            var offsetInCycle = timeMs % cycleDurationMs

            var curIdx = 0
            for (i in slides.indices) {
                val dur = slides[i].durationMs
                if (offsetInCycle < dur || i == slides.lastIndex) {
                    curIdx = i
                    break
                }
                offsetInCycle -= dur
            }

            val curSlide = slides[curIdx]
            val nextIdx = (curIdx + 1) % slides.size
            val nextSlide = slides[nextIdx]
            val localMs = offsetInCycle.coerceAtMost(curSlide.durationMs)
            val slideProgress = (localMs.toFloat() / curSlide.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val globalSlideNum = cycleIdx * slides.size + curIdx

            val activeEffect = resolveEffect(globalSlideNum)
            val effTransMs = transitionMs.coerceAtMost(curSlide.durationMs / 3)
            val inTransition = slides.size > 1 && localMs >= (curSlide.durationMs - effTransMs)
            val transT = if (inTransition) {
                easeInOutCubic(((localMs - (curSlide.durationMs - effTransMs)).toFloat() / effTransMs.coerceAtLeast(1L)).coerceIn(0f, 1f))
            } else {
                0f
            }

            val curBmp = curSlide.getFrameBitmap(localMs)
            val isCurVideo = curSlide is SlideSource.VideoSource

            if (activeEffect == SlideEffect.SLIDE && inTransition) {
                curBmp?.let {
                    drawMediaFrame(canvas, it, isCurVideo, globalSlideNum, slideProgress, 1f - transT * 0.4f, -width * transT)
                }
                nextSlide.getFrameBitmap(0L)?.let {
                    drawMediaFrame(canvas, it, nextSlide is SlideSource.VideoSource, globalSlideNum + 1, 0f, 1f, width * (1f - transT))
                }
            } else {
                curBmp?.let {
                    drawMediaFrame(canvas, it, isCurVideo, globalSlideNum, slideProgress, 1f, 0f)
                }
                if (inTransition) {
                    nextSlide.getFrameBitmap(0L)?.let {
                        drawMediaFrame(canvas, it, nextSlide is SlideSource.VideoSource, globalSlideNum + 1, 0f, transT, 0f)
                    }
                }
            }

            if (activeEffect == SlideEffect.ROMANTIC || effect == SlideEffect.AUTO) {
                drawParticles(canvas, timeMs)
            }
        }

        canvas.drawRect(0f, height * 0.58f, width.toFloat(), height.toFloat(), bottomScrimPaint)

        if (timeMs < 4200L && songTitle.isNotBlank()) {
            val alpha = when {
                timeMs < 600L -> (timeMs / 600f)
                timeMs > 3400L -> ((4200L - timeMs) / 800f)
                else -> 1f
            }.coerceIn(0f, 1f)
            titlePaint.alpha = (alpha * 255).toInt()
            canvas.drawText(songTitle, width / 2f, height * 0.13f, titlePaint)
        }

        drawVietnameseKaraokeLyrics(canvas, timeMs - lyricOffsetMs)
    }

    private fun resolveEffect(slideIndex: Int): SlideEffect {
        return when (effect) {
            SlideEffect.AUTO -> when (slideIndex % 3) {
                0 -> SlideEffect.KEN_BURNS
                1 -> SlideEffect.ROMANTIC
                else -> SlideEffect.SLIDE
            }
            else -> effect
        }
    }

    private fun drawMediaFrame(
        canvas: Canvas,
        bmp: Bitmap,
        isVideo: Boolean,
        slideIndex: Int,
        progress: Float,
        alpha: Float,
        offsetX: Float
    ) {
        if (alpha <= 0.01f || bmp.isRecycled) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return

        val cw = width.toFloat()
        val ch = height.toFloat()
        val isPortrait = bh > bw * 0.92f

        canvas.save()
        if (offsetX != 0f) canvas.translate(offsetX, 0f)

        if (isPortrait) {
            val coverScale = maxOf(cw / bw, ch / bh) * 1.12f
            matrix.reset()
            matrix.postScale(coverScale, coverScale)
            matrix.postTranslate((cw - bw * coverScale) / 2f, (ch - bh * coverScale) / 2f)
            bitmapPaint.alpha = (alpha * 115).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)
            bgDimPaint.alpha = (alpha * 110).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, cw, ch, bgDimPaint)

            val zoom = if (isVideo) 1.0f else (1.0f + 0.07f * progress)
            val fitScale = minOf((cw * 0.74f) / bw, (ch * 0.86f) / bh) * zoom
            val drawW = bw * fitScale
            val drawH = bh * fitScale
            val dx = (cw - drawW) / 2f
            val dy = (ch - drawH) / 2f - ch * 0.04f

            matrix.reset()
            matrix.postScale(fitScale, fitScale)
            matrix.postTranslate(dx, dy)
            bitmapPaint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)

            frameBorderPaint.alpha = (alpha * 190).toInt().coerceIn(0, 255)
            canvas.drawRect(RectF(dx, dy, dx + drawW, dy + drawH), frameBorderPaint)
        } else {
            val zoomIn = (slideIndex % 2 == 0)
            val scaleFactor = if (isVideo) {
                1.0f
            } else if (zoomIn) {
                1.04f + 0.10f * progress
            } else {
                1.14f - 0.10f * progress
            }
            val baseScale = maxOf(cw / bw, ch / bh) * scaleFactor
            val panDir = if (slideIndex % 2 == 0) 1f else -1f
            val panX = if (isVideo) 0f else panDir * (progress - 0.5f) * cw * 0.05f

            matrix.reset()
            matrix.postScale(baseScale, baseScale)
            matrix.postTranslate((cw - bw * baseScale) / 2f + panX, (ch - bh * baseScale) / 2f)
            bitmapPaint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)
        }

        canvas.restore()
    }

    private fun drawParticles(canvas: Canvas, timeMs: Long) {
        val tSec = timeMs / 1000f
        for (p in particles) {
            val y = ((p.seedY + tSec * p.speedY) % 1.0f) * height
            val x = p.seedX * width + sin((tSec * 1.4f + p.phase).toDouble()).toFloat() * p.swayAmp
            particlePaint.color = p.color
            canvas.drawCircle(x, y, p.radius, particlePaint)
        }
    }

    /**
     * Classic Vietnamese 2-line alternating ("ping-pong") karaoke renderer:
     * - Even index (0, 2, 4...) sits on TOP line (left-aligned margin)
     * - Odd index (1, 3, 5...) sits on BOTTOM line (right-aligned margin)
     * - Next line stays visible on the opposite row before it starts so eyes never jump
     * - Shows 3-dot countdown (● ● ●) before intro or after long musical interludes
     */
    private fun drawVietnameseKaraokeLyrics(canvas: Canvas, tMs: Long) {
        if (lyrics.isEmpty()) return

        // Find current or next upcoming line index
        var activeIdx = -1
        for (i in lyrics.indices) {
            if (tMs <= lyrics[i].endMs) {
                activeIdx = i
                break
            }
        }
        if (activeIdx == -1) return

        val cur = lyrics[activeIdx]
        val prevEnd = if (activeIdx > 0) lyrics[activeIdx - 1].endMs else -10_000L
        val gapBeforeCur = cur.startMs - prevEnd

        // Hide lines during very long musical interludes until 3.6 seconds before singing starts
        if (tMs < cur.startMs - 3600L) return

        // Determine which line occupies TOP (even) and which occupies BOTTOM (odd)
        val topIdx: Int
        val bottomIdx: Int
        if (activeIdx % 2 == 0) {
            topIdx = activeIdx
            bottomIdx = if (activeIdx + 1 < lyrics.size) activeIdx + 1 else -1
        } else {
            bottomIdx = activeIdx
            topIdx = if (activeIdx + 1 < lyrics.size) activeIdx + 1 else -1
        }

        val topY = height * 0.825f
        val bottomY = height * 0.925f

        // Draw 3-dot countdown above the active line if coming out of intro or >= 3.5s gap
        val msUntilStart = cur.startMs - tMs
        if (gapBeforeCur >= 3500L && msUntilStart in 1L..3200L) {
            val dotsRemaining = when {
                msUntilStart > 2100L -> 3
                msUntilStart > 1050L -> 2
                else -> 1
            }
            val dotY = if (activeIdx % 2 == 0) topY - 56f * uiScale else bottomY - 56f * uiScale
            val startX = if (activeIdx % 2 == 0) width * 0.08f else width * 0.50f
            val r = 11f * uiScale
            val spacing = 32f * uiScale
            for (d in 0 until dotsRemaining) {
                val cx = startX + d * spacing
                canvas.drawCircle(cx, dotY, r, countdownDotFill)
                canvas.drawCircle(cx, dotY, r, countdownDotStroke)
            }
        }

        if (topIdx >= 0) {
            val line = lyrics[topIdx]
            drawKaraokeLine(canvas, line, topY, alignLeft = true, tMs = tMs)
        }

        if (bottomIdx >= 0) {
            val line = lyrics[bottomIdx]
            drawKaraokeLine(canvas, line, bottomY, alignLeft = false, tMs = tMs)
        }
    }

    private fun computeWipePixelWidth(line: LyricLine, tMs: Long, totalTextW: Float): Float {
        if (tMs <= line.startMs) return 0f
        if (tMs >= line.endMs) return totalTextW

        val words = line.words
        if (words.isEmpty()) {
            val p = ((tMs - line.startMs).toFloat() / (line.endMs - line.startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
            return totalTextW * p
        }

        val spaceW = unsungFill.measureText(" ")
        var cursorX = 0f

        for (i in words.indices) {
            val w = words[i]
            val wWidth = unsungFill.measureText(w.text)
            val wordEndX = cursorX + wWidth

            if (tMs < w.startMs) {
                // In a breath pause before this syllable -> hold cleanly at previous word end
                return cursorX
            }
            if (tMs <= w.endMs) {
                val frac = ((tMs - w.startMs).toFloat() / (w.endMs - w.startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
                return cursorX + wWidth * frac
            }
            cursorX = wordEndX + spaceW
        }
        return totalTextW
    }

    private fun drawKaraokeLine(
        canvas: Canvas,
        line: LyricLine,
        baselineY: Float,
        alignLeft: Boolean,
        tMs: Long
    ) {
        val text = line.text
        val marginX = width * 0.06f
        val maxTextW = width * 0.86f

        var fontSize = 46f * uiScale
        val minFontSize = 26f * uiScale
        unsungFill.textSize = fontSize
        while (unsungFill.measureText(text) > maxTextW && fontSize > minFontSize) {
            fontSize -= 2f * uiScale
            unsungFill.textSize = fontSize
        }
        unsungOuterStroke.textSize = fontSize
        sungOuterStroke.textSize = fontSize
        sungFill.textSize = fontSize

        val textW = unsungFill.measureText(text)
        val x = if (alignLeft) {
            marginX
        } else {
            (width - marginX - textW).coerceAtLeast(marginX)
        }

        // 1. Base un-sung text (white fill + thick dark outline)
        canvas.drawText(text, x, baselineY, unsungOuterStroke)
        canvas.drawText(text, x, baselineY, unsungFill)

        // 2. Piecewise word-by-word karaoke sweep (fast on fast words, lingering on melisma/luyến dài)
        val wipePx = computeWipePixelWidth(line, tMs, textW)
        if (wipePx > 0.5f) {
            canvas.save()
            canvas.clipRect(
                x - 10f * uiScale,
                baselineY - fontSize * 1.25f,
                x + wipePx,
                baselineY + fontSize * 0.45f
            )
            canvas.drawText(text, x, baselineY, sungOuterStroke)
            canvas.drawText(text, x, baselineY, sungFill)
            canvas.restore()
        }
    }

    private fun easeInOutCubic(t: Float): Float {
        return if (t < 0.5f) 4f * t * t * t else 1f - ((-2f * t + 2f) * (-2f * t + 2f) * (-2f * t + 2f)) / 2f
    }
}
