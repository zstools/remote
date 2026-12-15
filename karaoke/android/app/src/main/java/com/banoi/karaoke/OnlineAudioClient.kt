// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\OnlineAudioClient.kt
package com.banoi.karaoke

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object OnlineAudioClient {

    private const val PREFS = "karaoke_banoi_prefs"
    private const val KEY_SERVER = "music_server_url"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun getMusicServerUrl(ctx: Context): String {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_SERVER, "") ?: ""
    }

    fun setMusicServerUrl(ctx: Context, url: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER, url.trim().trimEnd('/'))
            .apply()
    }

    fun searchOnlineSongs(serverUrl: String, query: String): List<OnlineSongItem> {
        val base = serverUrl.trimEnd('/')
        if (base.isEmpty()) return emptyList()

        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val req = Request.Builder().url("$base/search?q=$q").build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string() ?: return emptyList()
            val json = JSONObject(body)
            val arr: JSONArray = json.optJSONArray("items") ?: return emptyList()
            val result = mutableListOf<OnlineSongItem>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val id = it.optString("id")
                result.add(
                    OnlineSongItem(
                        id = id,
                        title = it.optString("title"),
                        author = it.optString("author"),
                        durationSec = it.optInt("durationSec", 0),
                        streamUrl = "$base/audio?id=$id"
                    )
                )
            }
            return result
        }
    }

    fun downloadAudioToCache(ctx: Context, url: String, fileName: String): File {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "KaraokeCuaBa/1.0")
            .build()
        val outFile = File(ctx.cacheDir, fileName)
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Không tải được nhạc (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Dữ liệu nhạc trống")
            outFile.outputStream().use { out ->
                body.byteStream().copyTo(out)
            }
        }
        return outFile
    }
}
