package dev.embymediadl

import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer

object FileNaming {
    val allowedVideoContainers = setOf(
        "mp4", "mkv", "m4v", "webm", "avi", "mov", "wmv", "mpeg", "mpg",
        "ts", "m2ts", "mts", "flv", "ogv", "vob", "3gp", "asf", "wtv",
    )

    private val reservedWindowsNames = Regex("^(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\\.|$)", RegexOption.IGNORE_CASE)
    private val unsafeChars = Regex("""[\u0000-\u001f\u007f<>:"/\\|?*]""")
    private val bidiControls = Regex("""[\u202a-\u202e\u2066-\u2069]""")
    private val multiSpace = Regex("""\s+""")

    fun formatTitle(
        name: String,
        type: String? = null,
        seriesName: String? = null,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        year: Int? = null,
    ): String {
        if (type.equals("Episode", ignoreCase = true)) {
            val epCode = buildString {
                if (seasonNumber != null) append("S%02d".format(seasonNumber))
                if (episodeNumber != null) append("E%02d".format(episodeNumber))
            }.ifEmpty { null }
            return listOfNotNull(seriesName?.takeIf { it.isNotBlank() }, epCode, name.takeIf { it.isNotBlank() })
                .joinToString(" - ")
                .ifBlank { "Emby video" }
        }
        val cleanName = name.ifBlank { "Emby video" }
        return if (year != null && year in 1880..2150 && !cleanName.contains("($year)")) {
            "$cleanName ($year)"
        } else {
            cleanName
        }
    }

    fun safeBaseName(rawTitle: String, maxCodePoints: Int = 150): String {
        val normalized = Normalizer.normalize(rawTitle, Normalizer.Form.NFC)
            .replace(unsafeChars, " ")
            .replace(bidiControls, "")
            .replace(multiSpace, " ")
            .trim('.', ' ')
        val bounded = normalized.take(maxCodePoints).trim().ifEmpty { "Emby video" }
        return if (reservedWindowsNames.containsMatchIn(bounded)) "_$bounded" else bounded
    }

    fun safeVideoFileName(title: String, container: String?): String {
        val ext = container
            ?.split(',')
            ?.firstOrNull()
            ?.trim()
            ?.lowercase()
            ?.takeIf { it in allowedVideoContainers }
        val base = safeBaseName(title)
        return if (ext != null) "$base.$ext" else base
    }

    fun safeSubtitleFileName(videoBaseName: String, language: String?, index: Int, forced: Boolean, format: String = "srt"): String {
        val lang = language?.lowercase()?.filter { it in 'a'..'z' || it == '-' }?.take(12)?.ifEmpty { "und" } ?: "und"
        val forcedTag = if (forced) ".forced" else ""
        val ext = if (format.equals("vtt", ignoreCase = true)) "vtt" else "srt"
        return "${safeBaseName(videoBaseName)}.$lang$forcedTag.$index.$ext"
    }

    fun uniquePath(directory: Path, fileName: String): Path {
        val dot = fileName.lastIndexOf('.')
        val stem = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var candidate = directory.resolve(fileName)
        var counter = 2
        while (Files.exists(candidate)) {
            candidate = directory.resolve("$stem ($counter)$ext")
            counter++
        }
        return candidate
    }

    fun contentDisposition(fileName: String): String {
        val ascii = fileName.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        return "attachment; filename=\"$ascii\"; filename*=UTF-8''${rfc5987(fileName)}"
    }

    private fun rfc5987(value: String): String = buildString {
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val code = byte.toInt() and 0xff
            val unreserved = code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code ||
                code in '0'.code..'9'.code || code == '-'.code || code == '.'.code ||
                code == '_'.code || code == '~'.code
            if (unreserved) append(code.toChar()) else append('%').append("%02X".format(code))
        }
    }
}
