package dev.embymediadl

import java.util.Locale

/**
 * Normalizes SubRip (.srt) and WebVTT (.vtt) text into strict SubRip format so hardware and
 * mobile players do not crash on BOMs, dot decimal timestamps, cue-less blocks, blank lines
 * inside cues, or trailing WebVTT positioning tags.
 */
object SubRipCleaner {
    private const val PART = """(?:(\d+):)?(\d{1,2}):(\d{1,2})[,.](\d{1,3})"""
    private val TIMING = Regex("""^\s*$PART\s*-->\s*$PART""")
    private val NUMBER = Regex("""\s*\d+\s*""")
    private val HTML_TAGS = Regex("""<[^>]+>""")
    private val ASS_TAGS = Regex("""\{\\[^}]+\}""")

    fun clean(text: String, stripFormattingTags: Boolean = false): String {
        val lines = text.removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')

        val out = StringBuilder()
        var count = 0
        var i = 0
        while (i < lines.size) {
            val timing = TIMING.find(lines[i])
            if (timing == null) {
                i++
                continue
            }
            val start = millis(timing.groupValues, 1)
            val end = millis(timing.groupValues, 5)
            i++
            val body = ArrayList<String>()
            while (i < lines.size && TIMING.find(lines[i]) == null) {
                body += lines[i]
                i++
            }
            // Drop the trailing numeric cue index that belongs to the next cue.
            if (i < lines.size && body.isNotEmpty() && NUMBER.matches(body.last())) {
                body.removeAt(body.size - 1)
            }
            val cleanedLines = body.map { line ->
                var value = line.trimEnd()
                if (stripFormattingTags) {
                    value = value.replace(HTML_TAGS, "").replace(ASS_TAGS, "").trimEnd()
                }
                value
            }.filter { it.isNotBlank() }

            if (cleanedLines.isEmpty() || end <= start) continue
            count++
            out.append(count).append('\n')
                .append(stamp(start)).append(" --> ").append(stamp(end)).append('\n')
            cleanedLines.forEach { out.append(it).append('\n') }
            out.append('\n')
        }
        return out.toString()
    }

    private fun millis(groups: List<String>, at: Int): Long {
        val hours = groups[at].toLongOrNull() ?: 0L
        val minutes = groups[at + 1].toLong()
        val seconds = groups[at + 2].toLong()
        val fraction = groups[at + 3].padEnd(3, '0').take(3).toLong()
        return ((hours * 60 + minutes) * 60 + seconds) * 1000 + fraction
    }

    private fun stamp(ms: Long): String =
        String.format(
            Locale.ROOT,
            "%02d:%02d:%02d,%03d",
            ms / 3_600_000,
            (ms / 60_000) % 60,
            (ms / 1_000) % 60,
            ms % 1_000,
        )
}
