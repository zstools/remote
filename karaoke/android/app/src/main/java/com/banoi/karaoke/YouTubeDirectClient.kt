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

    fun downloadYouTubeAudioToCache(
        ctx: Context,
        videoId: String,
        onProgress: ((Int) -> Unit)? = null
    ): Pair<String, File> {
        ensureInit()
        val watchUrl = "https://www.youtube.com/watch?v=$videoId"
        val info = StreamInfo.getInfo(ServiceList.YouTube, watchUrl)
        val title = info.name ?: "Bài hát YouTube"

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
        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"

        // Extract total length from query param 'clen' if present to enable fast 1MB ranged chunks
        val clen = Regex("[?&]clen=(\\d+)").find(downloadUrl)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
        val chunkSize = 1024L * 1024L // 1 MB chunks avoid YouTube single-stream bandwidth throttling

        if (clen > chunkSize) {
            outFile.outputStream().use { out ->
                var pos = 0L
                val buf = ByteArray(32 * 1024)
                while (pos < clen) {
                    val end = (pos + chunkSize - 1L).coerceAtMost(clen - 1L)
                    val req = Request.Builder()
                        .url(downloadUrl)
                        .header("User-Agent", ua)
                        .header("Range", "bytes=$pos-$end")
                        .build()

                    NewPipeDownloader.httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("Lỗi tải âm thanh YouTube (HTTP ${resp.code})")
                        }
                        val stream = resp.body?.byteStream() ?: throw IllegalStateException("Luồng âm thanh rỗng")
                        while (true) {
                            val read = stream.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            pos += read
                            onProgress?.invoke(((pos * 100L) / clen).toInt().coerceIn(1, 100))
                        }
                    }
                }
            }
            return Pair(title, outFile)
        }

        // Fallback single-stream download with progress
        val req = Request.Builder()
            .url(downloadUrl)
            .header("User-Agent", ua)
            .build()

        NewPipeDownloader.httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Lỗi tải âm thanh YouTube (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Luồng âm thanh rỗng")
            val total = body.contentLength()
            outFile.outputStream().use { out ->
                val buf = ByteArray(32 * 1024)
                var copied = 0L
                val stream = body.byteStream()
                while (true) {
                    val read = stream.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    copied += read
                    if (total > 0L) {
                        onProgress?.invoke(((copied * 100L) / total).toInt().coerceIn(1, 100))
                    }
                }
            }
        }
        return Pair(title, outFile)
    }
}
