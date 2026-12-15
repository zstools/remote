// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\SyncPreviewDialog.kt
package com.banoi.karaoke

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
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
    private var lyrics: MutableList<LyricLine> = initialLyrics.toMutableList()
    private var offsetMs: Long = initialOffsetMs
    private var mediaPlayer: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var running = false

    // Tap-to-sync state
    private var tapSyncMode = false
    private var tapLineIdx = 0
    private val tappedStarts = mutableListOf<Long>()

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

        val seekBar = SeekBar(ctx).apply {
            max = 1000
        }
        root.addView(seekBar)

        // Play / Pause + Quick Offset Row
        val offsetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (8 * density).toInt(), 0, (6 * density).toInt())
        }

        fun makeNudgeBtn(label: String, deltaMs: Long): Button {
            return Button(ctx).apply {
                text = label
                textSize = 13f
                setPadding(4, 4, 4, 4)
                layoutParams = LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f).apply {
                    marginEnd = (4 * density).toInt()
                }
                setOnClickListener {
                    offsetMs += deltaMs
                    renderer = buildRenderer(slides)
                    tvTime.text = "${formatTime(mediaPlayer?.currentPosition ?: 0)} / ${formatTime(mediaPlayer?.duration ?: 0)}  •  Lệch: ${formatOffset(offsetMs)}"
                    previewView.invalidate()
                }
            }
        }

        offsetRow.addView(makeNudgeBtn("-2s", -2000L))
        offsetRow.addView(makeNudgeBtn("-0.5s", -500L))
        offsetRow.addView(makeNudgeBtn("+0.5s", 500L))
        offsetRow.addView(makeNudgeBtn("+2s", 2000L))
        root.addView(offsetRow)

        val tvHint = TextView(ctx).apply {
            text = "Nếu chữ chạy SỚM hơn nhạc -> bấm +0.5s / +2s. Nếu chữ TRỄ hơn -> bấm -0.5s / -2s."
            textSize = 13f
            setTextColor(Color.parseColor("#57534E"))
            gravity = Gravity.CENTER
        }
        root.addView(tvHint)

        // Tap-to-Sync panel for custom live-band beats
        val tvTapPrompt = TextView(ctx).apply {
            textSize = 16f
            setTextColor(Color.parseColor("#9A3412"))
            gravity = Gravity.CENTER
            setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
            visibility = View.GONE
        }
        root.addView(tvTapPrompt)

        val btnTapSync = Button(ctx).apply {
            text = "🥁 Bấm tự căn từng câu theo beat nhạc sống"
            textSize = 15f
            setBackgroundColor(Color.parseColor("#D97706"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt()
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }
        root.addView(btnTapSync)

        btnTapSync.setOnClickListener {
            if (lyrics.isEmpty()) return@setOnClickListener
            if (!tapSyncMode) {
                tapSyncMode = true
                tapLineIdx = 0
                tappedStarts.clear()
                offsetMs = 0L
                mediaPlayer?.seekTo(0)
                mediaPlayer?.start()
                tvTapPrompt.visibility = View.VISIBLE
                tvTapPrompt.text = "Câu 1/${lyrics.size}: \"${lyrics[0].text}\""
                btnTapSync.text = "👆 BẤM ĐÚNG LÚC VÀO CÂU NÀY (1/${lyrics.size})"
                btnTapSync.setBackgroundColor(Color.parseColor("#16A34A"))
            } else {
                val nowMs = mediaPlayer?.currentPosition?.toLong() ?: 0L
                tappedStarts.add(nowMs)
                tapLineIdx++
                if (tapLineIdx < lyrics.size) {
                    tvTapPrompt.text = "Câu ${tapLineIdx + 1}/${lyrics.size}: \"${lyrics[tapLineIdx].text}\""
                    btnTapSync.text = "👆 BẤM ĐÚNG LÚC VÀO CÂU NÀY (${tapLineIdx + 1}/${lyrics.size})"
                } else {
                    // Apply all tapped timestamps cleanly
                    val durMs = mediaPlayer?.duration?.toLong() ?: 240_000L
                    val updated = mutableListOf<LyricLine>()
                    for (i in lyrics.indices) {
                        val s = tappedStarts[i]
                        val nextS = if (i + 1 < tappedStarts.size) tappedStarts[i + 1] else durMs
                        val e = (nextS - 100L).coerceAtLeast(s + 1200L).coerceAtMost(s + 8500L)
                        updated.add(LyricLine(s, e, lyrics[i].text))
                    }
                    lyrics = updated
                    tapSyncMode = false
                    renderer = buildRenderer(slides)
                    tvTapPrompt.text = "✓ Đã căn khớp toàn bộ ${lyrics.size} câu với beat!"
                    btnTapSync.text = "🥁 Căn lại từ đầu"
                    btnTapSync.setBackgroundColor(Color.parseColor("#D97706"))
                }
            }
        }

        // Start MediaPlayer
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
                    val target = (mp.duration * progress) / 1000
                    mp.seekTo(target)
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
                handler.postDelayed(this, 33L) // ~30fps live preview
            }
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Xem thử & Căn nhịp Karaoke")
            .setView(root)
            .setPositiveButton("✓ Lưu nhịp này") { _, _ ->
                // Bake offset into lyrics so export is 100% synced
                val finalLyrics = if (offsetMs != 0L) {
                    lyrics.map {
                        LyricLine(
                            (it.startMs + offsetMs).coerceAtLeast(0L),
                            (it.endMs + offsetMs).coerceAtLeast(500L),
                            it.text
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
