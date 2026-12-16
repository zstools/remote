// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\MainActivity.kt
package com.banoi.karaoke

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var etSongQuery: EditText
    private lateinit var btnVoiceSearch: Button
    private lateinit var btnPickAudio: Button
    private lateinit var btnSearchOnline: Button
    private lateinit var tvSongStatus: TextView
    private lateinit var btnEditLyrics: Button
    private lateinit var btnSyncPreview: Button
    private lateinit var btnAiWordSync: Button
    private lateinit var rgColorStyle: RadioGroup
    private lateinit var btnPickPhotos: Button
    private lateinit var tvPhotoCount: TextView
    private lateinit var llPhotoStrip: LinearLayout
    private lateinit var rgEffect: RadioGroup
    private lateinit var btnCreateVideo: Button
    private lateinit var progressExport: ProgressBar
    private lateinit var tvExportStatus: TextView
    private lateinit var llResultActions: LinearLayout
    private lateinit var btnPlayVideo: Button
    private lateinit var btnShareVideo: Button
    private lateinit var btnGroqKeyConfig: Button
    private lateinit var btnMusicServerConfig: Button

    private val executor = Executors.newSingleThreadExecutor()

    private var selectedAudioUri: Uri? = null
    private var selectedSongTitle: String = ""
    private var rawLyricsText: String = ""
    private var parsedLyrics: List<LyricLine> = emptyList()
    private var hasCustomSyncedLyrics: Boolean = false
    private val selectedMedia = mutableListOf<MediaItem>()
    private var lastExportedVideoUri: Uri? = null
    private var isExporting = false

    private val voiceLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim()
            if (!spoken.isNullOrEmpty()) {
                etSongQuery.setText(spoken)
                searchSongAndLyrics(spoken)
            }
        }
    }

    private val audioPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            selectedAudioUri = uri
            hasCustomSyncedLyrics = false
            val name = queryFileName(uri).substringBeforeLast(".")
            selectedSongTitle = name
            if (etSongQuery.text.isNullOrBlank()) {
                etSongQuery.setText(name)
            }
            updateSongStatus("✓ Đã chọn nhạc: $name\nĐang tự tìm lời karaoke...")
            fetchLyricsOnly(name)
        }
    }

    private val mediaPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            selectedMedia.clear()
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                val mime = contentResolver.getType(uri) ?: ""
                val isVideo = mime.startsWith("video/")
                val dur = if (isVideo) VideoExportEngine.getMediaDurationMs(this, uri) else 0L
                selectedMedia.add(MediaItem(uri, isVideo, dur))
            }
            renderMediaStrip()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etSongQuery = findViewById(R.id.etSongQuery)
        btnVoiceSearch = findViewById(R.id.btnVoiceSearch)
        btnPickAudio = findViewById(R.id.btnPickAudio)
        btnSearchOnline = findViewById(R.id.btnSearchOnline)
        tvSongStatus = findViewById(R.id.tvSongStatus)
        btnEditLyrics = findViewById(R.id.btnEditLyrics)
        btnSyncPreview = findViewById(R.id.btnSyncPreview)
        btnAiWordSync = findViewById(R.id.btnAiWordSync)
        rgColorStyle = findViewById(R.id.rgColorStyle)
        btnPickPhotos = findViewById(R.id.btnPickPhotos)
        tvPhotoCount = findViewById(R.id.tvPhotoCount)
        llPhotoStrip = findViewById(R.id.llPhotoStrip)
        rgEffect = findViewById(R.id.rgEffect)
        btnCreateVideo = findViewById(R.id.btnCreateVideo)
        progressExport = findViewById(R.id.progressExport)
        tvExportStatus = findViewById(R.id.tvExportStatus)
        llResultActions = findViewById(R.id.llResultActions)
        btnPlayVideo = findViewById(R.id.btnPlayVideo)
        btnShareVideo = findViewById(R.id.btnShareVideo)
        btnGroqKeyConfig = findViewById(R.id.btnGroqKeyConfig)
        btnMusicServerConfig = findViewById(R.id.btnMusicServerConfig)

        btnVoiceSearch.setOnClickListener { startVoiceInput() }
        btnPickAudio.setOnClickListener { audioPicker.launch(arrayOf("audio/*")) }

        btnSearchOnline.setOnClickListener {
            val q = etSongQuery.text.toString().trim()
            if (q.isEmpty()) {
                Toast.makeText(this, "Bà hãy gõ hoặc bấm Micro nói tên bài hát nhé!", Toast.LENGTH_LONG).show()
            } else {
                searchSongAndLyrics(q)
            }
        }

        btnEditLyrics.setOnClickListener { showLyricsEditorDialog() }
        btnSyncPreview.setOnClickListener { openSyncPreview() }
        btnAiWordSync.setOnClickListener { runGroqAiWordSync() }
        btnPickPhotos.setOnClickListener { mediaPicker.launch(arrayOf("image/*", "video/*")) }
        btnCreateVideo.setOnClickListener { startVideoExport() }

        btnPlayVideo.setOnClickListener {
            val uri = lastExportedVideoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Xem video Karaoke"))
        }

        btnShareVideo.setOnClickListener {
            val uri = lastExportedVideoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Gửi video qua Zalo / Facebook"))
        }

        btnGroqKeyConfig.setOnClickListener { showGroqKeyDialog(runSyncAfterSave = false) }
        btnMusicServerConfig.setOnClickListener { showMusicServerDialog() }
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Bà hãy nói tên bài hát muốn làm Karaoke...")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Máy chưa hỗ trợ nhập giọng nói, bà gõ tên bài nhé!", Toast.LENGTH_LONG).show()
        }
    }

    private fun searchSongAndLyrics(query: String) {
        // Direct YouTube URL or direct audio URL pasted
        if (query.startsWith("http://") || query.startsWith("https://")) {
            val ytId = YouTubeDirectClient.extractVideoId(query)
            updateSongStatus("Đang tải nhạc từ đường dẫn...")
            executor.execute {
                try {
                    val (title, file) = if (ytId != null) {
                        YouTubeDirectClient.downloadYouTubeAudioToCache(this, ytId)
                    } else {
                        Pair("Bài hát của bà", OnlineAudioClient.downloadAudioToCache(this, query, "online_song.m4a"))
                    }
                    val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                    runOnUiThread {
                        selectedAudioUri = uri
                        selectedSongTitle = title
                        updateSongStatus("✓ Đã tải nhạc: $title\nĐang tự tìm lời karaoke...")
                        fetchLyricsOnly(title)
                    }
                } catch (e: Exception) {
                    runOnUiThread { updateSongStatus("⚠ Lỗi tải nhạc: ${e.message}") }
                }
            }
            return
        }

        val serverUrl = OnlineAudioClient.getMusicServerUrl(this)
        updateSongStatus("Đang tìm nhạc YouTube & lời Karaoke cho \"$query\"...")

        executor.execute {
            val lrcList = try {
                LrclibClient.searchLyrics(query)
            } catch (_: Exception) {
                emptyList()
            }

            // Search YouTube with exact user query (supports both vocal tracks for AI sync & karaoke beats)
            var onlineSongs = try {
                YouTubeDirectClient.search(query, limit = 10)
            } catch (_: Exception) {
                emptyList()
            }
            if (onlineSongs.isEmpty() && serverUrl.isNotEmpty()) {
                onlineSongs = try {
                    OnlineAudioClient.searchOnlineSongs(serverUrl, query)
                } catch (_: Exception) {
                    emptyList()
                }
            }

            runOnUiThread {
                if (lrcList.isNotEmpty()) {
                    val best = lrcList.first()
                    selectedSongTitle = best.trackName
                    rawLyricsText = best.syncedLyrics ?: best.plainLyrics ?: ""
                    val durMs = selectedAudioUri?.let { VideoExportEngine.getAudioDurationMs(this, it) }
                        ?: (best.durationSec * 1000L).coerceAtLeast(180_000L)
                    parsedLyrics = LrcParser.parseLrc(rawLyricsText, durMs)
                    hasCustomSyncedLyrics = false
                }

                if (onlineSongs.isNotEmpty()) {
                    showOnlineSongPickerDialog(onlineSongs, lrcList.isNotEmpty())
                } else {
                    val audioState = if (selectedAudioUri != null) "✓ Đã có file nhạc" else "⚠ Chưa tìm thấy nhạc YouTube (thử từ khóa khác hoặc chọn 'Nhạc trong máy')"
                    val lyricState = if (parsedLyrics.isNotEmpty()) {
                        "✓ Đã tìm thấy ${parsedLyrics.size} câu lời Karaoke!"
                    } else {
                        "Chưa thấy lời tự động (bà có thể bấm 'Xem / Sửa lời' để dán vào)"
                    }
                    updateSongStatus("$audioState\n$lyricState")
                }
            }
        }
    }

    private fun fetchLyricsOnly(title: String) {
        executor.execute {
            val lrcList = try {
                LrclibClient.searchLyrics(title)
            } catch (_: Exception) {
                emptyList()
            }
            runOnUiThread {
                if (lrcList.isNotEmpty()) {
                    val best = lrcList.first()
                    rawLyricsText = best.syncedLyrics ?: best.plainLyrics ?: ""
                    val durMs = selectedAudioUri?.let { VideoExportEngine.getAudioDurationMs(this, it) } ?: 180_000L
                    parsedLyrics = LrcParser.parseLrc(rawLyricsText, durMs)
                    val syncedTag = if (best.syncedLyrics != null) "(khớp nhịp chuẩn)" else "(tự chia nhịp)"
                    updateSongStatus("✓ Nhạc: $selectedSongTitle\n✓ Đã tải ${parsedLyrics.size} câu lời $syncedTag")
                } else {
                    updateSongStatus("✓ Nhạc: $selectedSongTitle\nChưa thấy lời tự động — bà gõ tên bài rồi bấm 'Tìm nhạc & lời' hoặc dán lời.")
                }
            }
        }
    }

    private fun showOnlineSongPickerDialog(songs: List<OnlineSongItem>, hasLyrics: Boolean) {
        val labels = songs.map { "${it.title} (${it.durationSec / 60}:${(it.durationSec % 60).toString().padStart(2, '0')})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Chọn bản nhạc Karaoke trên YouTube")
            .setItems(labels) { _, which ->
                val chosen = songs[which]
                updateSongStatus("Đang tải nhạc YouTube \"${chosen.title}\"...")
                executor.execute {
                    try {
                        val file = if (chosen.streamUrl.startsWith("yt:")) {
                            var lastPct = -1
                            YouTubeDirectClient.downloadYouTubeAudioToCache(this, chosen.id) { pct ->
                                if (pct != lastPct && pct % 5 == 0) {
                                    lastPct = pct
                                    runOnUiThread {
                                        updateSongStatus("Đang tải nhạc YouTube \"${chosen.title}\"... $pct%")
                                    }
                                }
                            }.second
                        } else {
                            OnlineAudioClient.downloadAudioToCache(this, chosen.streamUrl, "yt_${chosen.id}.m4a")
                        }
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                        val durMs = VideoExportEngine.getAudioDurationMs(this, uri)
                        if (rawLyricsText.isNotEmpty()) {
                            parsedLyrics = LrcParser.parseLrc(rawLyricsText, durMs)
                        }
                        runOnUiThread {
                            selectedAudioUri = uri
                            if (selectedSongTitle.isBlank()) selectedSongTitle = chosen.title
                            val lrcInfo = if (hasLyrics) "✓ Đã có ${parsedLyrics.size} câu lời Karaoke!" else "Bấm 'Xem / Sửa lời' nếu muốn thêm lời"
                            updateSongStatus("✓ Đã tải nhạc: ${chosen.title}\n$lrcInfo")
                        }
                    } catch (e: Exception) {
                        runOnUiThread { updateSongStatus("⚠ Không tải được nhạc: ${e.message}") }
                    }
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showLyricsEditorDialog() {
        val input = EditText(this).apply {
            setText(rawLyricsText)
            hint = "Dán lời bài hát hoặc lời định dạng [00:15.00] câu hát..."
            minLines = 8
            maxLines = 14
            textSize = 15f
        }
        AlertDialog.Builder(this)
            .setTitle("Lời Karaoke (có thể sửa hoặc dán thêm)")
            .setView(input)
            .setPositiveButton("Lưu lời") { _, _ ->
                rawLyricsText = input.text.toString()
                val durMs = selectedAudioUri?.let { VideoExportEngine.getAudioDurationMs(this, it) } ?: 180_000L
                parsedLyrics = LrcParser.parseLrc(rawLyricsText, durMs)
                hasCustomSyncedLyrics = false
                val audioName = if (selectedSongTitle.isNotBlank()) selectedSongTitle else "Chưa chọn nhạc"
                updateSongStatus("✓ Nhạc: $audioName\n✓ Đã lưu ${parsedLyrics.size} câu lời Karaoke")
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun renderMediaStrip() {
        val photoCnt = selectedMedia.count { !it.isVideo }
        val videoCnt = selectedMedia.count { it.isVideo }
        val parts = mutableListOf<String>()
        if (photoCnt > 0) parts.add("$photoCnt ảnh")
        if (videoCnt > 0) parts.add("$videoCnt video")
        tvPhotoCount.text = "✓ Đã chọn ${parts.joinToString(" + ")} kỷ niệm"

        llPhotoStrip.removeAllViews()
        val sizePx = (78 * resources.displayMetrics.density).toInt()
        val marginPx = (6 * resources.displayMetrics.density).toInt()

        for (item in selectedMedia.take(20)) {
            val container = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    marginEnd = marginPx
                }
            }
            val iv = ImageView(this).apply {
                layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            if (item.isVideo) {
                val thumb = try {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(this, item.uri)
                    val bmp = mmr.getFrameAtTime(0L)
                    mmr.release()
                    bmp
                } catch (_: Exception) {
                    null
                }
                if (thumb != null) iv.setImageBitmap(thumb) else iv.setBackgroundColor(Color.DKGRAY)
                container.addView(iv)

                val badge = TextView(this).apply {
                    text = "▶"
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.argb(160, 0, 0, 0))
                    textSize = 14f
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        Gravity.BOTTOM or Gravity.END
                    ).apply { setPadding(6, 2, 6, 2) }
                }
                container.addView(badge)
            } else {
                iv.setImageURI(item.uri)
                container.addView(iv)
            }
            llPhotoStrip.addView(container)
        }
    }

    private fun selectedEffect(): SlideEffect {
        return when (rgEffect.checkedRadioButtonId) {
            R.id.rbKenBurns -> SlideEffect.KEN_BURNS
            R.id.rbRomantic -> SlideEffect.ROMANTIC
            R.id.rbSlide -> SlideEffect.SLIDE
            else -> SlideEffect.AUTO
        }
    }

    private fun selectedColorStyle(): KaraokeColorStyle {
        return when (rgColorStyle.checkedRadioButtonId) {
            R.id.rbColorGold -> KaraokeColorStyle.GOLD_RED
            R.id.rbColorPink -> KaraokeColorStyle.PINK_WHITE
            else -> KaraokeColorStyle.BLUE_WHITE
        }
    }

    private fun openSyncPreview() {
        val audioUri = selectedAudioUri
        if (audioUri == null) {
            Toast.makeText(this, "Bà hãy chọn hoặc tải 1 bài nhạc trước nhé!", Toast.LENGTH_LONG).show()
            return
        }
        val durMs = VideoExportEngine.getAudioDurationMs(this, audioUri)
        val currentLyrics = if (hasCustomSyncedLyrics && parsedLyrics.isNotEmpty()) {
            parsedLyrics
        } else if (rawLyricsText.isNotBlank()) {
            LrcParser.parseLrc(rawLyricsText, durMs)
        } else {
            parsedLyrics
        }
        if (currentLyrics.isEmpty()) {
            Toast.makeText(this, "Chưa có lời bài hát! Bấm 'Sửa lời' để dán lời vào trước.", Toast.LENGTH_LONG).show()
            return
        }

        // Grab first photo (or video frame) for the live preview backdrop
        val previewBmp = selectedMedia.firstOrNull()?.let { item ->
            try {
                if (item.isVideo) {
                    val mmr = MediaMetadataRetriever()
                    mmr.setDataSource(this, item.uri)
                    val b = mmr.getFrameAtTime(0L)
                    mmr.release()
                    b
                } else {
                    contentResolver.openInputStream(item.uri)?.use {
                        android.graphics.BitmapFactory.decodeStream(it)
                    }
                }
            } catch (_: Exception) {
                null
            }
        }

        val title = selectedSongTitle.ifBlank { etSongQuery.text.toString().trim().ifEmpty { "Karaoke Của Bà" } }
        SyncPreviewDialog(
            ctx = this,
            audioUri = audioUri,
            previewPhoto = previewBmp,
            initialLyrics = currentLyrics,
            songTitle = title,
            effect = selectedEffect(),
            colorStyle = selectedColorStyle(),
            initialOffsetMs = 0L
        ) { syncedLyrics, _ ->
            parsedLyrics = syncedLyrics
            hasCustomSyncedLyrics = true
            updateSongStatus("✓ Nhạc: $title\n✓ Đã căn khớp nhịp ${syncedLyrics.size} câu Karaoke!")
        }.show()
    }

    private fun startVideoExport() {
        if (isExporting) return
        val audioUri = selectedAudioUri
        if (audioUri == null) {
            Toast.makeText(this, "Bà hãy chọn 1 bài nhạc ở Bước 1 trước nhé!", Toast.LENGTH_LONG).show()
            return
        }
        if (selectedMedia.isEmpty()) {
            Toast.makeText(this, "Bà hãy chọn ít nhất 1 ảnh hoặc video ở Bước 2 nhé!", Toast.LENGTH_LONG).show()
            return
        }

        isExporting = true
        btnCreateVideo.isEnabled = false
        llResultActions.visibility = View.GONE
        progressExport.visibility = View.VISIBLE
        progressExport.progress = 0
        tvExportStatus.text = "Đang bắt đầu làm video Full HD 1080p cho bà..."

        val mediaCopy = selectedMedia.toList()
        val effect = selectedEffect()
        val colorStyle = selectedColorStyle()
        val title = selectedSongTitle.ifBlank { etSongQuery.text.toString().trim().ifEmpty { "Karaoke Cua Ba" } }
        val durMs = VideoExportEngine.getAudioDurationMs(this, audioUri)
        val finalLyrics = if (hasCustomSyncedLyrics && parsedLyrics.isNotEmpty()) {
            parsedLyrics
        } else if (rawLyricsText.isNotBlank()) {
            LrcParser.parseLrc(rawLyricsText, durMs)
        } else {
            parsedLyrics
        }

        executor.execute {
            try {
                val savedUri = VideoExportEngine.exportKaraokeMp4(
                    ctx = this,
                    audioUri = audioUri,
                    mediaItems = mediaCopy,
                    lyrics = finalLyrics,
                    songTitle = title,
                    effect = effect,
                    colorStyle = colorStyle
                ) { pct, msg ->
                    runOnUiThread {
                        progressExport.progress = pct
                        tvExportStatus.text = msg
                    }
                }

                runOnUiThread {
                    isExporting = false
                    btnCreateVideo.isEnabled = true
                    lastExportedVideoUri = savedUri
                    llResultActions.visibility = View.VISIBLE
                    Toast.makeText(this, "Xong rồi! Video đã lưu vào Thư viện ảnh!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    isExporting = false
                    btnCreateVideo.isEnabled = true
                    tvExportStatus.text = "⚠ Có lỗi khi tạo video: ${e.message}"
                }
            }
        }
    }

    private fun runGroqAiWordSync() {
        val audioUri = selectedAudioUri
        if (audioUri == null) {
            Toast.makeText(this, "Hãy chọn hoặc tải 1 bài nhạc (có giọng hát) ở Bước 1 trước!", Toast.LENGTH_LONG).show()
            return
        }
        val key = GroqWhisperClient.getApiKey(this)
        if (key.isBlank()) {
            showGroqKeyDialog(runSyncAfterSave = true)
            return
        }

        btnAiWordSync.isEnabled = false
        updateSongStatus("🤖 AI Groq đang nghe và căn chính xác từng chữ (~3 giây)...")
        val hint = rawLyricsText

        executor.execute {
            try {
                val aiLines = GroqWhisperClient.transcribeWordLevel(this, audioUri, key, hint)
                val totalWords = aiLines.sumOf { it.words.size }
                runOnUiThread {
                    btnAiWordSync.isEnabled = true
                    if (aiLines.isEmpty()) {
                        updateSongStatus("⚠ AI không nghe thấy giọng hát (lưu ý: AI cần bài CÓ GIỌNG CA SĨ để căn chữ!).")
                    } else {
                        parsedLyrics = aiLines
                        hasCustomSyncedLyrics = true
                        rawLyricsText = aiLines.joinToString("\n") { it.text }
                        updateSongStatus("✓ AI Groq đã căn xong ${aiLines.size} câu ($totalWords chữ khớp từng mili-giây)!\nBấm 'Xem thử & Căn nhịp' để kiểm tra ngay.")
                        Toast.makeText(this, "AI đã căn xong $totalWords chữ!", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btnAiWordSync.isEnabled = true
                    updateSongStatus("⚠ ${e.message}")
                }
            }
        }
    }

    private fun showGroqKeyDialog(runSyncAfterSave: Boolean) {
        val input = EditText(this).apply {
            hint = "gsk_..."
            setText(GroqWhisperClient.getApiKey(this@MainActivity))
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Nhập Groq API Key (Miễn phí)")
            .setMessage("Lấy key miễn phí tại console.groq.com/keys rồi dán vào đây (chỉ cần nhập 1 lần):")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val k = input.text.toString().trim()
                if (k.startsWith("gsk_")) {
                    GroqWhisperClient.setApiKey(this, k)
                    Toast.makeText(this, "Đã lưu Groq AI Key!", Toast.LENGTH_SHORT).show()
                    if (runSyncAfterSave) runGroqAiWordSync()
                } else {
                    Toast.makeText(this, "Key Groq thường bắt đầu bằng gsk_...", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showMusicServerDialog() {
        val input = EditText(this).apply {
            hint = "https://banoi-music.onrender.com"
            setText(OnlineAudioClient.getMusicServerUrl(this@MainActivity))
        }
        AlertDialog.Builder(this)
            .setTitle("Server tìm nhạc YouTube (tùy chọn)")
            .setMessage("Nhập địa chỉ Music Server nếu muốn tìm & tải nhạc beat trực tiếp từ YouTube:")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                OnlineAudioClient.setMusicServerUrl(this, input.text.toString())
                Toast.makeText(this, "Đã lưu địa chỉ Music Server!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun updateSongStatus(msg: String) {
        tvSongStatus.text = msg
    }

    private fun queryFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(idx) ?: "Nhạc của bà"
            }
        }
        return "Nhạc của bà"
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
