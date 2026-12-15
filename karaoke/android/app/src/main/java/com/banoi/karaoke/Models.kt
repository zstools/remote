// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\Models.kt
package com.banoi.karaoke

import android.net.Uri

data class WordSpan(
    val text: String,
    val startMs: Long,
    val endMs: Long
)

data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val words: List<WordSpan> = emptyList()
)

enum class SlideEffect {
    AUTO,
    KEN_BURNS,
    ROMANTIC,
    SLIDE
}

enum class KaraokeColorStyle {
    BLUE_WHITE, // Chuẩn Karaoke Việt Nam / Trọng Hiếu: chữ trắng viền xanh đen -> tô xanh dương viền trắng
    GOLD_RED,   // Chuẩn Bolero: chữ trắng viền đen -> tô vàng rực viền đỏ đậm
    PINK_WHITE  // Tone nữ nhẹ nhàng: chữ trắng viền tím đậm -> tô hồng sen viền trắng
}

data class MediaItem(
    val uri: Uri,
    val isVideo: Boolean,
    val durationMs: Long = 0L
)

data class LrcCandidate(
    val id: Int,
    val trackName: String,
    val artistName: String,
    val durationSec: Int,
    val syncedLyrics: String?,
    val plainLyrics: String?
)

data class OnlineSongItem(
    val id: String,
    val title: String,
    val author: String,
    val durationSec: Int,
    val streamUrl: String
)
