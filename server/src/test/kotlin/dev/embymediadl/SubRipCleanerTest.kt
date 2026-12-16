package dev.embymediadl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SubRipCleanerTest {
    @Test
    fun `normalizes vtt dot timestamps, bom, missing numbers, blank lines, and trailing settings`() {
        val raw = "\uFEFFWEBVTT\r\n\r\n" +
            "00:01.5 --> 00:03.25 align:middle position:50%\r\n" +
            "Line one\r\n\r\n" +
            "Line two\r\n\r\n" +
            "42\r\n" +
            "01:02:03.456 --> 01:02:05.789\r\n" +
            "مرحبا بالعالم\r\n"

        val cleaned = SubRipCleaner.clean(raw)
        val expected = "1\n00:00:01,500 --> 00:00:03,250\nLine one\nLine two\n\n" +
            "2\n01:02:03,456 --> 01:02:05,789\nمرحبا بالعالم\n\n"
        assertEquals(expected, cleaned)
    }

    @Test
    fun `drops invalid or empty cues and optionally strips html and ass tags`() {
        val raw = """
            1
            00:00:05,000 --> 00:00:02,000
            Backwards timing should drop

            2
            00:00:06,000 --> 00:00:08,000
            {\an8}<i>Tagged line</i>
        """.trimIndent()

        val keptTags = SubRipCleaner.clean(raw, stripFormattingTags = false)
        assertTrue(keptTags.contains("{\\an8}<i>Tagged line</i>"))

        val stripped = SubRipCleaner.clean(raw, stripFormattingTags = true)
        assertEquals("1\n00:00:06,000 --> 00:00:08,000\nTagged line\n\n", stripped)
    }

    @Test
    fun `safe naming handles episodes, movies, unicode, traversal, and windows reserved names`() {
        assertEquals(
            "Sample Show - S01E04 - Episode Name.mkv",
            FileNaming.safeVideoFileName(
                FileNaming.formatTitle("Episode Name", "Episode", "Sample Show", 1, 4),
                "mkv,webm",
            ),
        )
        assertEquals("_CON.mp4", FileNaming.safeVideoFileName("CON", "mp4"))
        assertEquals("فيلم تجريبي.mkv", FileNaming.safeVideoFileName("../../فيلم تجريبي?", "mkv"))
    }
}
