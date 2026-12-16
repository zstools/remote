// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\GroqWhisperClient.kt
package com.banoi.karaoke

import android.content.Context
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

object GroqWhisperClient {

    private const val PREFS = "karaoke_banoi_prefs"
    private const val KEY_GROQ_API = "groq_api_key"
    private const val ENDPOINT = "https://api.groq.com/openai/v1/audio/transcriptions"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    fun getApiKey(ctx: Context): String {
        val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_GROQ_API, "") ?: ""
        return saved.ifBlank { BuildConfig.GROQ_API_KEY }
    }

    fun setApiKey(ctx: Context, key: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_GROQ_API, key.trim())
            .apply()
    }

    /**
     * Sends audio to Groq Whisper-large-v3 and returns word-by-word timestamped LyricLines
     * (exact startMs & endMs for every syllable — captures fast phrases & long melismas accurately).
     */
    fun transcribeWordLevel(
        ctx: Context,
        audioUri: Uri,
        apiKey: String,
        hintLyrics: String = ""
    ): List<LyricLine> {
        val tempFile = File(ctx.cacheDir, "groq_upload_${System.currentTimeMillis()}.m4a")
        try {
            ctx.contentResolver.openInputStream(audioUri)?.use { inp ->
                tempFile.outputStream().use { out -> inp.copyTo(out) }
            } ?: throw IllegalStateException("Không đọc được file âm thanh")

            if (tempFile.length() > 24L * 1024L * 1024L) {
                throw IllegalStateException("File nhạc lớn hơn 24MB (giới hạn Groq miễn phí)")
            }

            val bodyBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    "song.m4a",
                    tempFile.asRequestBody("audio/mp4".toMediaType())
                )
                .addFormDataPart("model", "whisper-large-v3")
                .addFormDataPart("language", "vi")
                .addFormDataPart("response_format", "verbose_json")
                .addFormDataPart("temperature", "0")
                .addFormDataPart("timestamp_granularities[]", "word")
                .addFormDataPart("timestamp_granularities[]", "segment")

            if (hintLyrics.isNotBlank()) {
                // Guide Whisper Vietnamese spelling using known lyrics (first ~220 chars)
                val cleanHint = hintLyrics
                    .replace(Regex("\\[[^]]*]"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
                    .take(220)
                if (cleanHint.isNotEmpty()) {
                    bodyBuilder.addFormDataPart("prompt", cleanHint)
                }
            }

            val req = Request.Builder()
                .url(ENDPOINT)
                .header("Authorization", "Bearer ${apiKey.trim()}")
                .post(bodyBuilder.build())
                .build()

            client.newCall(req).execute().use { resp ->
                val respBody = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    val errMsg = try {
                        JSONObject(respBody).optJSONObject("error")?.optString("message")
                            ?: "HTTP ${resp.code}"
                    } catch (_: Exception) {
                        "HTTP ${resp.code}"
                    }
                    throw IllegalStateException("Groq AI lỗi: $errMsg")
                }

                val root = JSONObject(respBody)
                val wordsArr = root.optJSONArray("words")
                if (wordsArr != null && wordsArr.length() > 0) {
                    return groupWordsIntoKaraokeLines(wordsArr)
                }

                // Fallback to segments if words array is absent
                val segArr = root.optJSONArray("segments") ?: return emptyList()
                return parseSegmentsFallback(segArr)
            }
        } finally {
            tempFile.delete()
        }
    }

    private fun groupWordsIntoKaraokeLines(wordsArr: JSONArray): List<LyricLine> {
        val rawWords = mutableListOf<WordSpan>()
        for (i in 0 until wordsArr.length()) {
            val w = wordsArr.optJSONObject(i) ?: continue
            val text = w.optString("word", "").trim()
            if (text.isEmpty()) continue
            val startMs = (w.optDouble("start", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
            val endMs = (w.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(startMs + 60L)
            rawWords.add(WordSpan(text, startMs, endMs))
        }
        if (rawWords.isEmpty()) return emptyList()

        val lines = mutableListOf<LyricLine>()
        val bucket = mutableListOf<WordSpan>()

        fun flushBucket() {
            if (bucket.isEmpty()) return
            val lineText = bucket.joinToString(" ") { it.text }
            val lineStart = bucket.first().startMs
            val lineEnd = bucket.last().endMs
            lines.add(LyricLine(lineStart, lineEnd, lineText, bucket.toList()))
            bucket.clear()
        }

        for (i in rawWords.indices) {
            val cur = rawWords[i]
            if (bucket.isNotEmpty()) {
                val prev = bucket.last()
                val gapMs = cur.startMs - prev.endMs
                val prevHasPunct = prev.text.endsWith(".") || prev.text.endsWith(",") ||
                    prev.text.endsWith("!") || prev.text.endsWith("?") || prev.text.endsWith(";")

                // Natural karaoke phrase break: musical pause >= 650ms, punctuation after >= 4 words, or max 9 words
                if (gapMs >= 650L || (prevHasPunct && bucket.size >= 4) || bucket.size >= 9) {
                    flushBucket()
                }
            }
            bucket.add(cur)
        }
        flushBucket()
        return lines
    }

    private fun parseSegmentsFallback(segArr: JSONArray): List<LyricLine> {
        val lines = mutableListOf<LyricLine>()
        for (i in 0 until segArr.length()) {
            val s = segArr.optJSONObject(i) ?: continue
            val text = s.optString("text", "").trim()
            if (text.isEmpty()) continue
            val startMs = (s.optDouble("start", 0.0) * 1000.0).toLong().coerceAtLeast(0L)
            val endMs = (s.optDouble("end", 0.0) * 1000.0).toLong().coerceAtLeast(startMs + 500L)
            val words = LrcParser.buildVietnameseProsodyWords(text, startMs, endMs - startMs)
            lines.add(LyricLine(startMs, endMs, text, words))
        }
        return lines
    }
}
