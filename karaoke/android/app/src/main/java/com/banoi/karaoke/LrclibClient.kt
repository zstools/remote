// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\LrclibClient.kt
package com.banoi.karaoke

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object LrclibClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    fun searchLyrics(query: String): List<LrcCandidate> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "https://lrclib.net/api/search?q=$q"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "KaraokeCuaBa/1.0 (Android)")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string() ?: return emptyList()
            val arr = JSONArray(body)
            val list = mutableListOf<LrcCandidate>()
            for (i in 0 until arr.length().coerceAtMost(15)) {
                val obj = arr.optJSONObject(i) ?: continue
                val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
                val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
                if (synced == null && plain == null) continue

                list.add(
                    LrcCandidate(
                        id = obj.optInt("id"),
                        trackName = obj.optString("trackName", query),
                        artistName = obj.optString("artistName", ""),
                        durationSec = obj.optDouble("duration", 0.0).toInt(),
                        syncedLyrics = synced,
                        plainLyrics = plain
                    )
                )
            }
            // Prefer entries that have synced timestamps first
            return list.sortedByDescending { it.syncedLyrics != null }
        }
    }
}
