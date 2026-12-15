// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\SyncPreviewDialog.kt
package com.banoi.karaoke

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

class SyncPreviewDialog(
    private val ctx: Context,
    private val audioUri: Uri,
    private val previewPhoto: Bitmap?,
    initialLyrics: List<LyricLine>,
    private val songTitle: String,
    private val effect: SlideEffect,
    private val colorStyle: KaraokeColorStyle,
    initialOffsetMs: Long,
    private val onSaved: (syncedLyrics: List<LyricLine>, offsetMs: Long) -> Unit
) {
    private enum class SyncMode { NONE, LINE_TAP, WORD_HOLD }

    private var lyrics: MutableList<LyricLine> = initialLyrics.toMutableList()
    private var offsetMs: Long = initialOffsetMs
    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    private var syncMode = SyncMode.NONE
    private var tapLineIdx = 0
    private val tappedLineStarts = mutableListOf<Long>()

    // Word-by-word press-and-hold state
    private var wordLineIdx = 0
    private var wordIdx = 0
    private var currentWordDownMs = 0L
    private val currentLineWords = mutableListOf<WordSpan>()
    private val rebuiltLines = mutableListOf<LyricLine>()

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        val density = ctx.resources.displayMetrics.density
        val pad = (14 * density).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#FFFBF5"))
        }

        val slides = if (previewPhoto != null) {
            listOf(SlideSource.PhotoSource(previewPhoto, 60_000L))
        } else {
            emptyList()
        }

        var renderer = buildRenderer(slides)

        val previewView = object : View(ctx) {
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val posMs = mediaPlayer?.currentPosition?.toLong() ?: 0L
                canvas.save()
                val scale = width.toFloat() / 1280f
                canvas.scale(scale, scale)
                renderer.drawFrame(canvas, posMs)
                canvas.restore()
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec)
                val h = (w * 9) / 16
                setMeasuredDimension(w, h)
            }
        }
        root.addView(previewView)

        val tvTime = TextView(ctx).apply {
            text = "00:00 / 00:00  •  Lệch nhịp: ${formatOffset(offsetMs)}"
            textSize = 15f
            setTextColor(Color.parseColor("#1F2937"))
            gravity = Gravity.CENTER
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
        }
        root.addView(tvTime)

        val seekBar = SeekBar(ctx).apply { max = 1000 }
        root.addView(seekBar)

        // Quick offset nudge row
        val offsetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * density).toInt(), 0, (4 * density).toInt())
        }

        fun makeNudgeBtn(label: String, deltaMs: Long): Button {
            return Button(ctx).apply {
                text = label
                textSize = 13f
                setPadding(4, 4, 4, 4)
                layoutParams = LinearLayout.LayoutParams(0, (46 * density).toInt(), 1f).apply {
                    marginEnd = (4 * density).toInt()
                }
                setOnClickListener {
                    offsetMs += deltaMs
                    renderer = buildRenderer(slides)
                    previewView.invalidate()
                }
            }
        }

        offsetRow.addView(makeNudgeBtn("-2s", -2000L))
        offsetRow.addView(makeNudgeBtn("-0.5s", -500L))
        offsetRow.addView(makeNudgeBtn("+0.5s", 500L))
        offsetRow.addView(makeNudgeBtn("+2s", 2000L))
        root.addView(offsetRow)

        val tvSyncPrompt = TextView(ctx).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#9A3412"))
            gravity = Gravity.CENTER
            setPadding(0, (8 * density).toInt(), 0, (6 * density).toInt())
            text = "Chỉnh nhanh bằng nút +/- ở trên, hoặc chọn 1 trong 2 chế độ căn nhịp bên dưới:"
        }
        root.addView(tvSyncPrompt)

        // Mode buttons row: Line Tap vs Word Press-and-Hold
        val modeRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val btnLineSync = Button(ctx).apply {
            text = "🥁 Căn theo CÂU"
            textSize = 14f
            setBackgroundColor(Color.parseColor("#D97706"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, (52 * density).toInt(), 1f).apply {
                marginEnd = (6 * density).toInt()
            }
        }

        val btnWordSync = Button(ctx).apply {
            text = "🎤 Căn TỪNG CHỮ\n(luyến dài / nhanh)"
            textSize = 13f
            setBackgroundColor(Color.parseColor("#7C3AED"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, (52 * density).toInt(), 1.2f)
        }

        modeRow.addView(btnLineSync)
        modeRow.addView(btnWordSync)
        root.addView(modeRow)

        // Giant active tap/hold pad (hidden until user starts Line or Word sync)
        val btnTapPad = Button(ctx).apply {
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#16A34A"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (76 * density).toInt()
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }
        root.addView(btnTapPad)

        fun getLineTokens(idx: Int): List<String> {
            return lyrics[idx].text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        }

        fun updateWordPrompt() {
            if (wordLineIdx >= lyrics.size) {
                lyrics = rebuiltLines.toMutableList()
                syncMode = SyncMode.NONE
                btnTapPad.visibility = View.GONE
                renderer = buildRenderer(slides)
                tvSyncPrompt.text = "✓ Đã căn khớp TỪNG CHỮ (cả luyến dài & hát nhanh) cho ${lyrics.size} câu!"
                return
            }
            val tokens = getLineTokens(wordLineIdx)
            val highlighted = tokens.mapIndexed { i, tok ->
                if (i == wordIdx) "【${tok.uppercase()}】" else tok
            }.joinToString(" ")
            tvSyncPrompt.text = "Câu ${wordLineIdx + 1}/${lyrics.size}:\n$highlighted"
            btnTapPad.text = "👆 NHẤN & GIỮ CHỮ: \"${tokens[wordIdx]}\""
        }

        btnLineSync.setOnClickListener {
            if (lyrics.isEmpty()) return@setOnClickListener
            syncMode = SyncMode.LINE_TAP
            tapLineIdx = 0
            tappedLineStarts.clear()
            offsetMs = 0L
            mediaPlayer?.seekTo(0)
            mediaPlayer?.start()
            btnTapPad.visibility = View.VISIBLE
            btnTapPad.setBackgroundColor(Color.parseColor("#16A34A"))
            tvSyncPrompt.text = "Câu 1/${lyrics.size}: \"${lyrics[0].text}\""
            btnTapPad.text = "👆 BẤM KHI VÀO CÂU 1/${lyrics.size}"
        }

        btnWordSync.setOnClickListener {
            if (lyrics.isEmpty()) return@setOnClickListener
            syncMode = SyncMode.WORD_HOLD
            wordLineIdx = 0
            wordIdx = 0
            currentLineWords.clear()
            rebuiltLines.clear()
            offsetMs = 0L
            mediaPlayer?.seekTo(0)
            mediaPlayer?.start()
            btnTapPad.visibility = View.VISIBLE
            btnTapPad.setBackgroundColor(Color.parseColor("#7C3AED"))
            updateWordPrompt()
        }

        btnTapPad.setOnTouchListener { _, event ->
            val nowMs = mediaPlayer?.currentPosition?.toLong() ?: 0L
            when (syncMode) {
                SyncMode.LINE_TAP -> {
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        tappedLineStarts.add(nowMs)
                        tapLineIdx++
                        if (tapLineIdx < lyrics.size) {
                            tvSyncPrompt.text = "Câu ${tapLineIdx + 1}/${lyrics.size}: \"${lyrics[tapLineIdx].text}\""
                            btnTapPad.text = "👆 BẤM KHI VÀO CÂU ${tapLineIdx + 1}/${lyrics.size}"
                        } else {
                            val durMs = mediaPlayer?.duration?.toLong() ?: 240_000L
                            val updated = mutableListOf<LyricLine>()
                            for (i in lyrics.indices) {
                                val s = tappedLineStarts[i]
                                val nextS = if (i + 1 < tappedLineStarts.size) tappedLineStarts[i + 1] else durMs
                                val words = LrcParser.buildVietnameseProsodyWords(lyrics[i].text, s, (nextS - s).coerceAtLeast(1200L))
                                val e = words.lastOrNull()?.endMs ?: (nextS - 100L).coerceAtLeast(s + 1200L)
                                updated.add(LyricLine(s, e, lyrics[i].text, words))
                            }
                            lyrics = updated
                            syncMode = SyncMode.NONE
                            btnTapPad.visibility = View.GONE
                            renderer = buildRenderer(slides)
                            tvSyncPrompt.text = "✓ Đã căn khớp ${lyrics.size} câu với beat!"
                        }
                    }
                    true
                }

                SyncMode.WORD_HOLD -> {
                    if (wordLineIdx >= lyrics.size) return@setOnTouchListener true
                    val tokens = getLineTokens(wordLineIdx)
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        currentWordDownMs = nowMs
                        btnTapPad.setBackgroundColor(Color.parseColor("#16A34A"))
                    } else if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) {
                        btnTapPad.setBackgroundColor(Color.parseColor("#7C3AED"))
                        val endMs = nowMs.coerceAtLeast(currentWordDownMs + 90L)
                        currentLineWords.add(WordSpan(tokens[wordIdx], currentWordDownMs, endMs))
                        wordIdx++
                        if (wordIdx >= tokens.size) {
                            val lineStart = currentLineWords.first().startMs
                            val lineEnd = currentLineWords.last().endMs
                            rebuiltLines.add(
                                LyricLine(lineStart, lineEnd, lyrics[wordLineIdx].text, currentLineWords.toList())
                            )
                            currentLineWords.clear()
                            wordLineIdx++
                            wordIdx = 0
                            // Live-update preview as each line completes
                            val previewMerged = rebuiltLines + lyrics.drop(rebuiltLines.size)
                            lyrics = previewMerged.toMutableList()
                            renderer = buildRenderer(slides)
                        }
                        updateWordPrompt()
                    }
                    true
                }

                SyncMode.NONE -> false
            }
        }

        try {
            mediaPlayer = MediaPlayer().apply {
                setDataSource(ctx, audioUri)
                prepare()
                start()
            }
        } catch (_: Exception) {
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val mp = mediaPlayer ?: return
                    mp.seekTo((mp.duration * progress) / 1000)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val tickRunnable = object : Runnable {
            override fun run() {
                if (!running) return
                val mp = mediaPlayer
                if (mp != null) {
                    val pos = try { mp.currentPosition } catch (_: Exception) { 0 }
                    val dur = try { mp.duration } catch (_: Exception) { 1 }.coerceAtLeast(1)
                    seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                    tvTime.text = "${formatTime(pos)} / ${formatTime(dur)}  •  Lệch: ${formatOffset(offsetMs)}"
                }
                previewView.invalidate()
                handler.postDelayed(this, 33L)
            }
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Xem thử & Căn nhịp Karaoke")
            .setView(root)
            .setPositiveButton("✓ Lưu nhịp này") { _, _ ->
                val finalLyrics = if (offsetMs != 0L) {
                    lyrics.map { line ->
                        LyricLine(
                            startMs = (line.startMs + offsetMs).coerceAtLeast(0L),
                            endMs = (line.endMs + offsetMs).coerceAtLeast(500L),
                            text = line.text,
                            words = line.words.map { w ->
                                WordSpan(
                                    w.text,
                                    (w.startMs + offsetMs).coerceAtLeast(0L),
                                    (w.endMs + offsetMs).coerceAtLeast(100L)
                                )
                            }
                        )
                    }
                } else {
                    lyrics.toList()
                }
                onSaved(finalLyrics, 0L)
            }
            .setNegativeButton("Đóng", null)
            .create()

        dialog.setOnDismissListener {
            running = false
            handler.removeCallbacksAndMessages(null)
            try { mediaPlayer?.stop() } catch (_: Exception) {}
            mediaPlayer?.release()
            mediaPlayer = null
        }

        running = true
        dialog.show()
        handler.post(tickRunnable)
    }

    private fun buildRenderer(slides: List<SlideSource>): KaraokeFrameRenderer {
        return KaraokeFrameRenderer(
            width = 1280,
            height = 720,
            slides = slides,
            lyrics = lyrics,
            songTitle = songTitle,
            effect = effect,
            colorStyle = colorStyle,
            lyricOffsetMs = offsetMs
        )
    }

    private fun formatTime(ms: Int): String {
        val sec = (ms / 1000).coerceAtLeast(0)
        return "%02d:%02d".format(sec / 60, sec % 60)
    }

    private fun formatOffset(ms: Long): String {
        val s = ms / 1000.0
        return if (ms >= 0) "+%.1fs".format(s) else "%.1fs".format(s)
    }
}
