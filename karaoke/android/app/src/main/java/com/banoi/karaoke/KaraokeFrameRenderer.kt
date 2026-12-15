// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\KaraokeFrameRenderer.kt
package com.banoi.karaoke

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class KaraokeFrameRenderer(
    private val width: Int,
    private val height: Int,
    private val photos: List<Bitmap>,
    private val lyrics: List<LyricLine>,
    private val songTitle: String,
    private val effect: SlideEffect,
    private val totalDurationMs: Long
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

    private val slideDurationMs: Long = run {
        val count = photos.size.coerceAtLeast(1)
        // Aim for ~5.5s to 8s per photo, looping cleanly through the song
        val ideal = (totalDurationMs / count).coerceIn(5000L, 8500L)
        ideal
    }
    private val transitionMs = 1100L

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgDimPaint = Paint().apply { color = Color.argb(145, 18, 12, 10) }
    private val frameBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f
        color = Color.argb(190, 255, 244, 214)
    }

    private val bottomScrimPaint = Paint().apply {
        shader = LinearGradient(
            0f, height * 0.62f, 0f, height.toFloat(),
            intArrayOf(Color.TRANSPARENT, Color.argb(190, 0, 0, 0), Color.argb(230, 0, 0, 0)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDE68A")
        textSize = 48f
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
        setShadowLayer(8f, 0f, 3f, Color.BLACK)
    }

    private val lyricStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 9f
        strokeJoin = Paint.Join.ROUND
        textSize = 44f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val lyricBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textSize = 44f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val lyricFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15") // Bright warm gold karaoke wipe
        style = Paint.Style.FILL
        textSize = 44f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val nextLyricStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeJoin = Paint.Join.ROUND
        textSize = 34f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val nextLyricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E5E7EB")
        style = Paint.Style.FILL
        textSize = 34f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val particles: List<Particle> = List(26) { i ->
        val colors = intArrayOf(
            Color.argb(140, 255, 226, 138),
            Color.argb(130, 255, 182, 193),
            Color.argb(120, 255, 255, 224)
        )
        Particle(
            seedX = ((i * 73) % 100) / 100f,
            seedY = ((i * 41) % 100) / 100f,
            radius = 5f + (i % 5) * 3.5f,
            speedY = 0.04f + (i % 4) * 0.015f,
            swayAmp = 18f + (i % 3) * 14f,
            phase = i * 0.7f,
            color = colors[i % colors.size]
        )
    }

    private val matrix = Matrix()

    fun drawFrame(canvas: Canvas, timeMs: Long) {
        canvas.drawColor(Color.parseColor("#120E0C"))

        if (photos.isNotEmpty()) {
            val rawSlideIdx = (timeMs / slideDurationMs).toInt()
            val curIdx = rawSlideIdx % photos.size
            val nextIdx = (rawSlideIdx + 1) % photos.size
            val localMs = timeMs % slideDurationMs
            val slideProgress = (localMs.toFloat() / slideDurationMs.toFloat()).coerceIn(0f, 1f)

            val activeEffect = resolveEffect(rawSlideIdx)

            // Draw current slide
            val inTransition = photos.size > 1 && localMs >= (slideDurationMs - transitionMs)
            val transT = if (inTransition) {
                easeInOutCubic(((localMs - (slideDurationMs - transitionMs)).toFloat() / transitionMs).coerceIn(0f, 1f))
            } else {
                0f
            }

            if (activeEffect == SlideEffect.SLIDE && inTransition) {
                drawPhotoSlide(canvas, photos[curIdx], rawSlideIdx, slideProgress, 1f - transT * 0.4f, -width * transT)
                drawPhotoSlide(canvas, photos[nextIdx], rawSlideIdx + 1, 0f, 1f, width * (1f - transT))
            } else {
                drawPhotoSlide(canvas, photos[curIdx], rawSlideIdx, slideProgress, 1f, 0f)
                if (inTransition) {
                    drawPhotoSlide(canvas, photos[nextIdx], rawSlideIdx + 1, 0f, transT, 0f)
                }
            }

            if (activeEffect == SlideEffect.ROMANTIC || effect == SlideEffect.AUTO) {
                drawParticles(canvas, timeMs)
            }
        }

        // Bottom gradient scrim for readable karaoke text
        canvas.drawRect(0f, height * 0.60f, width.toFloat(), height.toFloat(), bottomScrimPaint)

        // Intro song title during first 4.2 seconds
        if (timeMs < 4200L && songTitle.isNotBlank()) {
            val alpha = when {
                timeMs < 600L -> (timeMs / 600f)
                timeMs > 3400L -> ((4200L - timeMs) / 800f)
                else -> 1f
            }.coerceIn(0f, 1f)
            titlePaint.alpha = (alpha * 255).toInt()
            canvas.drawText(songTitle, width / 2f, height * 0.14f, titlePaint)
        }

        drawKaraokeLyrics(canvas, timeMs)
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

    private fun drawPhotoSlide(
        canvas: Canvas,
        bmp: Bitmap,
        slideIndex: Int,
        progress: Float,
        alpha: Float,
        offsetX: Float
    ) {
        if (alpha <= 0.01f) return
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        if (bw <= 0f || bh <= 0f) return

        val cw = width.toFloat()
        val ch = height.toFloat()
        val isPortrait = bh > bw * 0.92f

        canvas.save()
        if (offsetX != 0f) canvas.translate(offsetX, 0f)

        if (isPortrait) {
            // Soft dimmed ambient backdrop so portrait photos have no black bars
            val coverScale = maxOf(cw / bw, ch / bh) * 1.12f
            matrix.reset()
            matrix.postScale(coverScale, coverScale)
            matrix.postTranslate((cw - bw * coverScale) / 2f, (ch - bh * coverScale) / 2f)
            bitmapPaint.alpha = (alpha * 115).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)
            bgDimPaint.alpha = (alpha * 110).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, cw, ch, bgDimPaint)

            // Foreground framed photo with gentle Ken Burns zoom
            val zoom = 1.0f + 0.07f * progress
            val fitScale = minOf((cw * 0.74f) / bw, (ch * 0.86f) / bh) * zoom
            val drawW = bw * fitScale
            val drawH = bh * fitScale
            val dx = (cw - drawW) / 2f
            val dy = (ch - drawH) / 2f - ch * 0.03f

            matrix.reset()
            matrix.postScale(fitScale, fitScale)
            matrix.postTranslate(dx, dy)
            bitmapPaint.alpha = (alpha * 255).toInt().coerceIn(0, 255)
            canvas.drawBitmap(bmp, matrix, bitmapPaint)

            frameBorderPaint.alpha = (alpha * 190).toInt().coerceIn(0, 255)
            canvas.drawRect(RectF(dx, dy, dx + drawW, dy + drawH), frameBorderPaint)
        } else {
            // Landscape photo: full-bleed Ken Burns smooth zoom & pan
            val zoomIn = (slideIndex % 2 == 0)
            val scaleFactor = if (zoomIn) 1.04f + 0.10f * progress else 1.14f - 0.10f * progress
            val baseScale = maxOf(cw / bw, ch / bh) * scaleFactor
            val panDir = if (slideIndex % 2 == 0) 1f else -1f
            val panX = panDir * (progress - 0.5f) * cw * 0.05f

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

    private fun drawKaraokeLyrics(canvas: Canvas, timeMs: Long) {
        if (lyrics.isEmpty()) return

        // Find active or upcoming lyric line
        var activeIdx = -1
        for (i in lyrics.indices) {
            val l = lyrics[i]
            if (timeMs in l.startMs..l.endMs) {
                activeIdx = i
                break
            }
            if (timeMs < l.startMs) {
                // Show upcoming line slightly early (within 1.2s)
                if (l.startMs - timeMs <= 1200L) {
                    activeIdx = i
                }
                break
            }
        }
        if (activeIdx == -1) return

        val cur = lyrics[activeIdx]
        val next = lyrics.getOrNull(activeIdx + 1)

        val curY = height * 0.855f
        val nextY = height * 0.935f
        val centerX = width / 2f

        // Fit long Vietnamese lyric lines automatically
        val maxTextWidth = width * 0.90f
        var fontSize = 44f
        lyricBasePaint.textSize = fontSize
        while (lyricBasePaint.measureText(cur.text) > maxTextWidth && fontSize > 26f) {
            fontSize -= 2f
            lyricBasePaint.textSize = fontSize
        }
        lyricStrokePaint.textSize = fontSize
        lyricFillPaint.textSize = fontSize

        val textWidth = lyricBasePaint.measureText(cur.text)
        val textLeft = centerX - textWidth / 2f
        val wipeProgress = if (timeMs <= cur.startMs) {
            0f
        } else {
            ((timeMs - cur.startMs).toFloat() / (cur.endMs - cur.startMs).coerceAtLeast(1L)).coerceIn(0f, 1f)
        }

        // 1. Black outline + white base text
        canvas.drawText(cur.text, centerX, curY, lyricStrokePaint)
        canvas.drawText(cur.text, centerX, curY, lyricBasePaint)

        // 2. Smooth left-to-right golden karaoke color wipe
        if (wipeProgress > 0f) {
            canvas.save()
            canvas.clipRect(textLeft, curY - fontSize * 1.2f, textLeft + textWidth * wipeProgress, curY + fontSize * 0.4f)
            canvas.drawText(cur.text, centerX, curY, lyricFillPaint)
            canvas.restore()
        }

        // 3. Next line preview below
        if (next != null) {
            var nextSize = 33f
            nextLyricPaint.textSize = nextSize
            while (nextLyricPaint.measureText(next.text) > maxTextWidth && nextSize > 22f) {
                nextSize -= 2f
                nextLyricPaint.textSize = nextSize
            }
            nextLyricStrokePaint.textSize = nextSize
            canvas.drawText(next.text, centerX, nextY, nextLyricStrokePaint)
            canvas.drawText(next.text, centerX, nextY, nextLyricPaint)
        }
    }

    private fun easeInOutCubic(t: Float): Float {
        return if (t < 0.5f) 4f * t * t * t else 1f - ((-2f * t + 2f) * (-2f * t + 2f) * (-2f * t + 2f)) / 2f
    }
}
