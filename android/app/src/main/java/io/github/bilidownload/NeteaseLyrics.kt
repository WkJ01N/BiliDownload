package io.github.bilidownload

internal object NeteaseLyrics {
    private val timestamp = Regex("""\[([0-9]+):([0-5][0-9])(?:[.:]([0-9]{1,3}))?\]""")

    /** Combine simultaneous original and translated lines so LRC players display both. */
    fun merge(original: String, translation: String?): String {
        if (original.isBlank() || translation.isNullOrBlank()) return original

        val translatedCues = readCues(translation)
        if (translatedCues.values.none { lines -> lines.any { it.isNotEmpty() } }) return original
        val header = mutableListOf<String>()
        val originalCues = readCues(original, header)
        if (originalCues.isEmpty()) return original

        return buildString {
            header.forEach { appendLine(it) }
            for (time in (originalCues.keys + translatedCues.keys).sorted()) {
                val minutes = (time / 60000).toString().padStart(2, '0')
                val seconds = (time / 1000 % 60).toString().padStart(2, '0')
                val milliseconds = (time % 1000).toString().padStart(3, '0')
                append("[$minutes:$seconds.$milliseconds]")
                val lines = originalCues[time].orEmpty() + translatedCues[time].orEmpty()
                appendLine(lines.filter { it.isNotEmpty() }.distinct().joinToString(" / "))
            }
        }
    }

    private fun readCues(lrc: String, header: MutableList<String>? = null): Map<Long, List<String>> {
        val cues = mutableMapOf<Long, MutableList<String>>()
        for (line in lrc.lineSequence()) {
            val text = line.trim().trimStart('\uFEFF')
            val times = mutableListOf<Long>()
            var position = 0
            for (tag in timestamp.findAll(text)) {
                if (tag.range.first != position) break
                val minutes = tag.groupValues[1].toIntOrNull() ?: break
                val seconds = tag.groupValues[2].toInt()
                val milliseconds = tag.groupValues[3].padEnd(3, '0').toInt()
                times += minutes * 60000L + seconds * 1000 + milliseconds
                position = tag.range.last + 1
            }

            if (times.isEmpty()) {
                if (text.isNotEmpty()) header?.add(text)
                continue
            }

            val lyric = text.substring(position).trim()
            for (time in times) cues.getOrPut(time) { mutableListOf() }.add(lyric)
        }
        return cues
    }
}
