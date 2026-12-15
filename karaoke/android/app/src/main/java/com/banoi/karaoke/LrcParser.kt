// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\LrcParser.kt
package com.banoi.karaoke

object LrcParser {

    private val TIME_TAG_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")

    fun parseLrc(rawLrc: String, totalDurationMs: Long): List<LyricLine> {
        val rawEntries = mutableListOf<Pair<Long, String>>()
        for (line in rawLrc.lines()) {
            val matches = TIME_TAG_REGEX.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(TIME_TAG_REGEX, "").trim()
            if (text.isEmpty()) continue

            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val fracStr = m.groupValues[3]
                val ms = when (fracStr.length) {
                    0 -> 0L
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    else -> (fracStr.take(3).toLongOrNull() ?: 0L)
                }
                val startMs = min * 60_000L + sec * 1000L + ms
                rawEntries.add(Pair(startMs, text))
            }
        }

        if (rawEntries.isEmpty()) {
            return parsePlainText(rawLrc, totalDurationMs)
        }

        val sorted = rawEntries.sortedBy { it.first }
        val result = mutableListOf<LyricLine>()
        for (i in sorted.indices) {
            val start = sorted[i].first
            val nextStart = if (i + 1 < sorted.size) sorted[i + 1].first else totalDurationMs
            val end = nextStart.coerceAtLeast(start + 1500L).coerceAtMost(start + 9000L)
            result.add(LyricLine(start, end, sorted[i].second))
        }
        return result
    }

    fun parsePlainText(plain: String, totalDurationMs: Long): List<LyricLine> {
        val lines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        // Leave 4s intro and 3s outro
        val usableStart = 4000L.coerceAtMost(totalDurationMs / 8)
        val usableEnd = (totalDurationMs - 3000L).coerceAtLeast(usableStart + 1000L)
        val step = ((usableEnd - usableStart) / lines.size).coerceAtLeast(1500L)

        return lines.mapIndexed { idx, text ->
            val start = usableStart + idx * step
            val end = (start + step - 120L).coerceAtLeast(start + 1000L)
            LyricLine(start, end, text)
        }
    }
}
