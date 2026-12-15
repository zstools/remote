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
            // Quantize to 50ms (20fps motion) to keep hardware decode fast and smooth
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
    private val effect: SlideEffect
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
            0f, height * 0.62f, 0f, height.toFloat(),
            intArrayOf(Color.TRANSPARENT, Color.argb(190, 0, 0, 0), Color.argb(235, 0, 0, 0)),
            floatArrayOf(0f, 0.55f, 1f),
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

    private val lyricStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 9f * uiScale
        strokeJoin = Paint.Join.ROUND
        textSize = 44f * uiScale
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val lyricBasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        textSize = 44f * uiScale
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val lyricFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        style = Paint.Style.FILL
        textSize = 44f * uiScale
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val nextLyricStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 7f * uiScale
        strokeJoin = Paint.Join.ROUND
        textSize = 34f * uiScale
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val nextLyricPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E5E7EB")
        style = Paint.Style.FILL
        textSize = 34f * uiScale
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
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

        canvas.drawRect(0f, height * 0.60f, width.toFloat(), height.toFloat(), bottomScrimPaint)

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

            // Video clips stay steady; photos get gentle Ken Burns zoom
            val zoom = if (isVideo) 1.0f else (1.0f + 0.07f * progress)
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

    private fun drawKaraokeLyrics(canvas: Canvas, timeMs: Long) {
        if (lyrics.isEmpty()) return

        var activeIdx = -1
        for (i in lyrics.indices) {
            val l = lyrics[i]
            if (timeMs in l.startMs..l.endMs) {
                activeIdx = i
                break
            }
            if (timeMs < l.startMs) {
                if (l.startMs - timeMs <= 1200L) activeIdx = i
                break
            }
        }
        if (activeIdx == -1) return

        val cur = lyrics[activeIdx]
        val next = lyrics.getOrNull(activeIdx + 1)

        val curY = height * 0.855f
        val nextY = height * 0.935f
        val centerX = width / 2f
        val maxTextWidth = width * 0.90f

        var fontSize = 44f * uiScale
        val minFontSize = 26f * uiScale
        lyricBasePaint.textSize = fontSize
        while (lyricBasePaint.measureText(cur.text) > maxTextWidth && fontSize > minFontSize) {
            fontSize -= 2f * uiScale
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

        canvas.drawText(cur.text, centerX, curY, lyricStrokePaint)
        canvas.drawText(cur.text, centerX, curY, lyricBasePaint)

        if (wipeProgress > 0f) {
            canvas.save()
            canvas.clipRect(textLeft, curY - fontSize * 1.2f, textLeft + textWidth * wipeProgress, curY + fontSize * 0.4f)
            canvas.drawText(cur.text, centerX, curY, lyricFillPaint)
            canvas.restore()
        }

        if (next != null) {
            var nextSize = 33f * uiScale
            val minNext = 22f * uiScale
            nextLyricPaint.textSize = nextSize
            while (nextLyricPaint.measureText(next.text) > maxTextWidth && nextSize > minNext) {
                nextSize -= 2f * uiScale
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
