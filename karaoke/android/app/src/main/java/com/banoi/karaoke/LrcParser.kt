// z:\ba-noi\karaoke\android\app\src\main\java\com\banoi\karaoke\LrcParser.kt
package com.banoi.karaoke

object LrcParser {

    private val LINE_TAG_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val WORD_TAG_REGEX = Regex("<(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?>")

    fun parseLrc(rawLrc: String, totalDurationMs: Long): List<LyricLine> {
        val rawEntries = mutableListOf<Pair<Long, String>>()
        for (line in rawLrc.lines()) {
            val matches = LINE_TAG_REGEX.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(LINE_TAG_REGEX, "").trim()
            if (text.isEmpty()) continue

            for (m in matches) {
                val startMs = toMillis(m.groupValues[1], m.groupValues[2], m.groupValues[3])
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
            val rawText = sorted[i].second
            val nextStart = if (i + 1 < sorted.size) sorted[i + 1].first else totalDurationMs
            val availableMs = (nextStart - start).coerceAtLeast(1200L)

            // Check if this line has Enhanced LRC word-level timestamps (<mm:ss.xx>word)
            val wordMatches = WORD_TAG_REGEX.findAll(rawText).toList()
            if (wordMatches.isNotEmpty()) {
                val cleanText = rawText.replace(WORD_TAG_REGEX, "").replace(Regex("\\s+"), " ").trim()
                val words = parseEnhancedWordSpans(rawText, start, nextStart)
                val lineEnd = words.lastOrNull()?.endMs ?: (start + availableMs.coerceAtMost(7500L))
                result.add(LyricLine(start, lineEnd, cleanText, words))
            } else {
                // Apply Vietnamese singing prosody weighting (cap singing duration + comma pauses + luyến dài)
                val words = buildVietnameseProsodyWords(rawText, start, availableMs)
                val lineEnd = words.lastOrNull()?.endMs ?: (start + availableMs.coerceAtMost(7000L))
                result.add(LyricLine(start, lineEnd, rawText, words))
            }
        }
        return result
    }

    fun parsePlainText(plain: String, totalDurationMs: Long): List<LyricLine> {
        val lines = plain.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val usableStart = 4000L.coerceAtMost(totalDurationMs / 8)
        val usableEnd = (totalDurationMs - 3000L).coerceAtLeast(usableStart + 1000L)
        val step = ((usableEnd - usableStart) / lines.size).coerceAtLeast(1500L)

        return lines.mapIndexed { idx, text ->
            val start = usableStart + idx * step
            val words = buildVietnameseProsodyWords(text, start, step)
            val end = words.lastOrNull()?.endMs ?: (start + step - 120L)
            LyricLine(start, end, text, words)
        }
    }

    /**
     * Builds realistic Vietnamese karaoke syllable timing:
     * - Caps active singing window so lyrics don't crawl slowly across 3s instrumental gaps between lines
     * - Adds natural musical breath pauses after commas/semicolons/dashes
     * - Shorter duration on checked syllables (-p, -t, -c, -ch)
     * - Longer melisma ("luyến dài") on open vowels & clause-ending / line-ending syllables
     */
    fun buildVietnameseProsodyWords(text: String, lineStartMs: Long, availableMs: Long): List<WordSpan> {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()

        // Realistic singing time for Vietnamese Bolero/Pop: ~440ms/syllable average, capped inside availableMs
        val estimatedSingMs = (tokens.size * 440L + 450L).coerceIn(1200L, 6800L)
        val singWindowMs = minOf(availableMs - 180L, estimatedSingMs).coerceAtLeast(1000L)

        // Compute prosody weight + trailing pause weight for each syllable
        val wordWeights = FloatArray(tokens.size)
        val pauseAfterWeights = FloatArray(tokens.size)
        var totalWeight = 0f

        for (i in tokens.indices) {
            val raw = tokens[i]
            val lower = raw.lowercase()
            val clean = lower.replace(Regex("[.,;:!?…\"'()\\-]"), "")

            var w = 1.0f
            // Checked coda (-p, -t, -c, -ch) -> short crisp syllable
            if (clean.endsWith("p") || clean.endsWith("t") || clean.endsWith("c") || clean.endsWith("ch")) {
                w *= 0.68f
            }
            // Clause boundary punctuation -> singer sustains slightly before breathing
            val hasCommaPause = raw.endsWith(",") || raw.endsWith(";") || raw.endsWith("-") || raw.endsWith("…")
            if (hasCommaPause && i < tokens.lastIndex) {
                w *= 1.35f
                pauseAfterWeights[i] = 0.85f // musical breath pause at comma
            }
            // Final syllable of the line -> classic Vietnamese "luyến / ngân dài"
            if (i == tokens.lastIndex) {
                w *= 1.85f
            }

            wordWeights[i] = w
            totalWeight += w + pauseAfterWeights[i]
        }

        if (totalWeight <= 0f) totalWeight = tokens.size.toFloat()

        val spans = mutableListOf<WordSpan>()
        var cursorMs = lineStartMs.toDouble()
        for (i in tokens.indices) {
            val wDur = (wordWeights[i] / totalWeight) * singWindowMs
            val start = cursorMs.toLong()
            val end = (cursorMs + wDur).toLong().coerceAtLeast(start + 80L)
            spans.add(WordSpan(tokens[i], start, end))
            cursorMs += wDur + (pauseAfterWeights[i] / totalWeight) * singWindowMs
        }
        return spans
    }

    private fun parseEnhancedWordSpans(rawText: String, lineStartMs: Long, nextLineStartMs: Long): List<WordSpan> {
        val matches = WORD_TAG_REGEX.findAll(rawText).toList()
        val rawWords = mutableListOf<Pair<Long, String>>()
        for (i in matches.indices) {
            val m = matches[i]
            val t = toMillis(m.groupValues[1], m.groupValues[2], m.groupValues[3])
            val textStart = m.range.last + 1
            val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else rawText.length
            val w = rawText.substring(textStart, textEnd).trim()
            if (w.isNotEmpty()) rawWords.add(Pair(t, w))
        }
        if (rawWords.isEmpty()) {
            return buildVietnameseProsodyWords(
                rawText.replace(WORD_TAG_REGEX, "").trim(),
                lineStartMs,
                (nextLineStartMs - lineStartMs).coerceAtLeast(1500L)
            )
        }
        return rawWords.mapIndexed { i, (t, w) ->
            val end = if (i + 1 < rawWords.size) {
                rawWords[i + 1].first.coerceAtLeast(t + 80L)
            } else {
                (t + 900L).coerceAtMost(nextLineStartMs)
            }
            WordSpan(w, t, end)
        }
    }

    private fun toMillis(minStr: String, secStr: String, fracStr: String): Long {
        val min = minStr.toLongOrNull() ?: 0L
        val sec = secStr.toLongOrNull() ?: 0L
        val ms = when (fracStr.length) {
            0 -> 0L
            1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
            2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
            else -> (fracStr.take(3).toLongOrNull() ?: 0L)
        }
        return min * 60_000L + sec * 1000L + ms
    }
}
