// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\YouTubeDirectClient.kt
package com.banoi.karaoke

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object YouTubeDirectClient {

    private const val IOS_UA = "com.google.ios.youtube/20.03.02 (iPhone16,2; U; CPU iOS 18_2_1 like Mac OS X;)"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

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
        val bodyJson = JSONObject().apply {
            put("query", query.trim())
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20250101.00.00")
                    put("hl", "vi")
                    put("gl", "VN")
                })
            })
        }

        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val text = resp.body?.string() ?: return emptyList()
            val root = JSONObject(text)
            val sections = root
                .optJSONObject("contents")
                ?.optJSONObject("twoColumnSearchResultsRenderer")
                ?.optJSONObject("primaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents") ?: return emptyList()

            val results = mutableListOf<OnlineSongItem>()
            for (i in 0 until sections.length()) {
                val items = sections.optJSONObject(i)
                    ?.optJSONObject("itemSectionRenderer")
                    ?.optJSONArray("contents") ?: continue
                for (j in 0 until items.length()) {
                    val vr = items.optJSONObject(j)?.optJSONObject("videoRenderer") ?: continue
                    val videoId = vr.optString("videoId", "")
                    if (videoId.isEmpty()) continue

                    val title = vr.optJSONObject("title")
                        ?.optJSONArray("runs")
                        ?.optJSONObject(0)
                        ?.optString("text", "") ?: ""
                    val author = vr.optJSONObject("ownerText")
                        ?.optJSONArray("runs")
                        ?.optJSONObject(0)
                        ?.optString("text", "") ?: ""
                    val durText = vr.optJSONObject("lengthText")?.optString("simpleText", "") ?: ""
                    val durSec = parseDurationText(durText)
                    // Skip livestreams (duration == 0)
                    if (durSec <= 0) continue

                    results.add(
                        OnlineSongItem(
                            id = videoId,
                            title = title,
                            author = author,
                            durationSec = durSec,
                            streamUrl = "yt:$videoId"
                        )
                    )
                    if (results.size >= limit) return results
                }
            }
            return results
        }
    }

    fun resolveAudioStreamUrl(videoId: String): Pair<String, String> {
        val bodyJson = JSONObject().apply {
            put("videoId", videoId)
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "IOS")
                    put("clientVersion", "20.03.02")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "18.2.1.22C161")
                    put("hl", "vi")
                    put("gl", "VN")
                })
            })
        }

        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .header("User-Agent", IOS_UA)
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("YouTube player lỗi HTTP ${resp.code}")
            }
            val root = JSONObject(resp.body?.string() ?: "{}")
            val status = root.optJSONObject("playabilityStatus")?.optString("status", "")
            if (status != "OK") {
                val reason = root.optJSONObject("playabilityStatus")?.optString("reason", "Không phát được video")
                throw IllegalStateException("YouTube: $reason")
            }

            val title = root.optJSONObject("videoDetails")?.optString("title", "Bài hát YouTube") ?: "Bài hát YouTube"
            val formats: JSONArray = root.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
                ?: throw IllegalStateException("Không tìm thấy luồng âm thanh")

            var bestUrl: String? = null
            var bestBitrate = -1
            for (i in 0 until formats.length()) {
                val f = formats.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType", "")
                val url = f.optString("url", "")
                if (url.isEmpty()) continue
                if (mime.startsWith("audio/mp4")) {
                    val br = f.optInt("bitrate", 0)
                    if (br > bestBitrate) {
                        bestBitrate = br
                        bestUrl = url
                    }
                }
            }
            val finalUrl = bestUrl ?: throw IllegalStateException("Không có định dạng âm thanh M4A")
            return Pair(title, finalUrl)
        }
    }

    fun downloadYouTubeAudioToCache(ctx: Context, videoId: String): Pair<String, File> {
        val (title, streamUrl) = resolveAudioStreamUrl(videoId)
        val outFile = File(ctx.cacheDir, "yt_${videoId}.m4a")
        val req = Request.Builder()
            .url(streamUrl)
            .header("User-Agent", IOS_UA)
            .build()

        client.newCall(req).execute().use { resp ->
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

    private fun parseDurationText(text: String): Int {
        if (text.isBlank()) return 0
        val parts = text.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> 0
        }
    }
}
