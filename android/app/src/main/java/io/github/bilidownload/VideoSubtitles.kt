package io.github.bilidownload

import org.json.JSONObject
import java.net.URI
import java.util.Locale
import kotlin.math.roundToLong

internal object VideoSubtitles {
    private data class Cue(val start: Long, val end: Long, val text: String)

    fun toSrt(document: JSONObject): String? {
        val body = document.optJSONArray("body") ?: return null
        val cues = (0 until body.length()).mapNotNull { index ->
            val row = body.optJSONObject(index) ?: return@mapNotNull null
            val start = milliseconds(row.opt("from")) ?: return@mapNotNull null
            val end = milliseconds(row.opt("to")) ?: return@mapNotNull null
            val text = (row.opt("content") as? String).orEmpty().lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            if (end <= start || text.isEmpty()) null else Cue(start, end, text)
        }.sortedBy { it.start }

        return cues.takeIf { it.isNotEmpty() }?.let {
            buildString {
                it.forEachIndexed { index, cue ->
                    append(index + 1).append('\n')
                    append(timecode(cue.start)).append(" --> ").append(timecode(cue.end)).append('\n')
                    append(cue.text).append("\n\n")
                }
            }
        }
    }

    fun languageRank(language: String, original: String, automatic: Boolean): Int {
        fun base(tag: String) = tag.lowercase(Locale.ROOT).replace('_', '-').substringBefore('-')
        val normalized = language.lowercase(Locale.ROOT).removePrefix("ai-")
        val code = base(normalized)
        val group = when {
            code in setOf("zh", "cmn", "yue") -> 0
            code == "en" -> 1
            code.isNotEmpty() && code == base(original) -> 2
            else -> 3
        }
        return group * 2 + if (automatic) 1 else 0
    }

    fun biliCaptionUri(url: String): URI? {
        val absolute = if (url.startsWith("//")) "https:$url" else url
        val uri = try { URI(absolute) } catch (_: java.net.URISyntaxException) { return null }
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.userInfo != null || uri.port !in setOf(-1, 443)) return null
        return uri.takeIf {
            listOf("hdslb.com", "bilibili.com", "bilivideo.com").any { domain ->
                host == domain || host.endsWith(".$domain")
            }
        }
    }

    private fun milliseconds(value: Any?): Long? {
        val seconds = (value as? Number)?.toDouble() ?: return null
        if (!seconds.isFinite() || seconds < 0 || seconds > 922_337_203_685.4775) return null
        return (seconds * 1000).roundToLong()
    }

    private fun timecode(ms: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
        ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
