// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\YouTubeDirectClient.kt
package com.banoi.karaoke

import android.content.Context
import okhttp3.Request
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.io.File

object YouTubeDirectClient {

    @Volatile
    private var initialized = false

    @Synchronized
    private fun ensureInit() {
        if (!initialized) {
            NewPipe.init(NewPipeDownloader, Localization("vi", "VN"), ContentCountry("VN"))
            initialized = true
        }
    }

    fun extractVideoId(urlOrId: String): String? {
        val s = urlOrId.trim()
        val patterns = listOf(
            Regex("(?:v=|/v/|youtu\\.be/|/embed/|/shorts/)([A-Za-z0-9_-]{11})"),
            Regex("^([A-Za-z0-9_-]{11})$")
        )
        for (p in patterns) {
            val m = p.find(s)
            if (m != null) return m.groupValues[1]
        }
        return null
    }

    fun search(query: String, limit: Int = 10): List<OnlineSongItem> {
        ensureInit()
        val extractor = ServiceList.YouTube.getSearchExtractor(query.trim())
        extractor.fetchPage()

        val results = mutableListOf<OnlineSongItem>()
        for (item in extractor.initialPage.items) {
            if (item !is StreamInfoItem) continue
            val durSec = item.duration.toInt()
            if (durSec <= 0) continue // skip livestreams
            val vid = extractVideoId(item.url) ?: continue

            results.add(
                OnlineSongItem(
                    id = vid,
                    title = item.name ?: "",
                    author = item.uploaderName ?: "",
                    durationSec = durSec,
                    streamUrl = "yt:$vid"
                )
            )
            if (results.size >= limit) break
        }
        return results
    }

    fun downloadYouTubeAudioToCache(ctx: Context, videoId: String): Pair<String, File> {
        ensureInit()
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)
        val title = info.name ?: "Bài hát YouTube"

        // Prefer M4A (AAC) audio stream, fallback to any audio stream, then progressive MP4
        val audioStreams = info.audioStreams.orEmpty().filter { !it.content.isNullOrBlank() }
        val chosenStream = audioStreams
            .filter { it.format == MediaFormat.M4A }
            .maxByOrNull { it.averageBitrate }
            ?: audioStreams.maxByOrNull { it.averageBitrate }

        val downloadUrl = chosenStream?.content
            ?: info.videoStreams.orEmpty().firstOrNull { !it.content.isNullOrBlank() }?.content
            ?: throw IllegalStateException("Không tìm thấy luồng âm thanh hợp lệ trên YouTube")

        val ext = when (chosenStream?.format) {
            MediaFormat.WEBMA, MediaFormat.WEBMA_OPUS -> "webm"
            else -> "m4a"
        }
        val outFile = File(ctx.cacheDir, "yt_${videoId}.$ext")

        val req = Request.Builder()
            .url(downloadUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
            )
            .build()

        NewPipeDownloader.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Lỗi tải âm thanh YouTube (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Luồng âm thanh rỗng")
            outFile.outputStream().use { out ->
                body.byteStream().copyTo(out)
            }
        }
        return Pair(title, outFile)
    }
}
