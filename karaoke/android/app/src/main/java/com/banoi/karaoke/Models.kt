// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\Models.kt
package com.banoi.karaoke

import android.net.Uri

data class LyricLine(
    val startMs: Long,
    val endMs: Long,
    val text: String
)

enum class SlideEffect {
    AUTO,
    KEN_BURNS,
    ROMANTIC,
    SLIDE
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
