package io.github.bilidownload

object FileNaming {
    const val DEFAULT = "{name}"
    const val AUTO_COLLECTION_DIRECTORY_KEY = "autoCollectionDirectory"
    val variables = listOf("name", "title", "part", "index", "bvid", "id", "artist", "album", "platform", "quality", "collection")
    private val token = Regex("\\{([^{}]+)\\}")
    private val unsafeCharacter = Regex("[\\p{Cc}<>:\"/\\\\|?*]")
    private val deviceName = Regex("(?i)^(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³])$")

    fun validate(template: String) {
        require(template.isNotBlank()) { "文件名模板不能为空。" }
        val rest = token.replace(template) { require(it.groupValues[1] in variables) { "未知的文件名变量：${it.value}" }; "" }
        require('{' !in rest && '}' !in rest) { "文件名模板的花括号不完整。" }
    }

    fun render(item: MediaItem, template: String = DEFAULT, custom: String? = null, extension: String = ".mp4",
               quality: Int? = null, audio: AudioOutput? = null): String {
        if (item.netease != null) return renderNetease(item, template, custom, extension, quality, audio)
        if(custom != null) return normalize(custom, extension)
        val part = item.partTitle.trim()
        val artist = item.sourceTags?.artist.orEmpty()
        val name = when {
            item.x != null -> "${item.x.handle}-${item.x.postId}" + if (item.x.document == null) "-${item.index}" else ""
            item.isExternalAudioItem && artist.isNotBlank() ->
                if (item.partCount > 1) item.index.toString().padStart(2, '0') + " $artist - ${item.title}" else "$artist - ${item.title}"
            item.playlistId != null && item.youtubeId != null -> item.index.toString().padStart(2, '0') + " " + item.title
            item.partCount > 1 || item.kind != "video" -> {
                val suffix = if (part.isBlank() || part == item.title.trim()) "" else " $part"
                "${item.title} P${item.index}$suffix"
            }
            else -> item.title
        }
        return renderTemplate(item, template, extension, name, item.partTitle, quality, audio)
    }

    /**
     * NetEase display name: "歌手 - 曲名" (design §3.4). Album/playlist/artist items get the
     * 1-based track-index prefix, matching the existing `{index} {title}` convention.
     */
    fun renderNetease(item: MediaItem, template: String = DEFAULT, custom: String? = null, extension: String = ".mp3",
                      quality: Int? = null, audio: AudioOutput? = null): String {
        if(custom != null) return normalize(custom, extension)
        val artist = item.netease?.artist?.takeIf { it.isNotBlank() } ?: item.partTitle.trim()
        val base = if (artist.isBlank() || artist == item.title.trim()) item.title else "$artist - ${item.title}"
        val name = if (item.playlistId != null) item.index.toString().padStart(2, '0') + " " + base else base
        return renderTemplate(item, template, extension, name, artist, quality, audio)
    }

    internal fun neteaseDownloadName(entry: DownloadEntry, extension: String, actualQuality: Int, audio: AudioOutput): String {
        val template = entry.outputFileNameTemplate
        val savedName = entry.outputFileName
        if (template != null || savedName == null) {
            return renderNetease(entry.item, template ?: DEFAULT, extension = extension, quality = actualQuality, audio = audio)
        }
        return if (savedName.endsWith(extension, ignoreCase = true)) savedName
        else savedName.substringBeforeLast('.', savedName) + extension
    }

    private fun renderTemplate(item: MediaItem, template: String, extension: String, name: String, part: String,
                               quality: Int?, audio: AudioOutput?): String {
        validate(template)
        val tags = audio?.track?.tags
        val values = mapOf(
            "name" to name, "title" to item.title, "part" to part, "index" to item.index.toString(),
            "bvid" to item.bvid, "id" to (item.youtubeId ?: item.id),
            "artist" to firstNonBlank(tags?.artist, item.netease?.artist, item.sourceTags?.artist),
            "album" to firstNonBlank(tags?.album, item.netease?.album, item.sourceTags?.album),
            "platform" to QueuePlatform.of(item).label, "quality" to qualityLabel(item, quality, audio),
            "collection" to item.collectionTitle.orEmpty(),
        )
        return normalize(token.replace(template) { values.getValue(it.groupValues[1]) }, extension)
    }

    private fun firstNonBlank(vararg values: String?): String = values.firstOrNull { !it.isNullOrBlank() }.orEmpty()

    private fun qualityLabel(item: MediaItem, quality: Int?, audio: AudioOutput?): String {
        val mp3 = audio?.mp3Kbps ?: 0
        if (mp3 > 0) return "MP3 ${mp3}k"
        val cap = quality?.takeIf { it > 0 }
        if (item.netease != null && cap != null) return NeteaseQuality.label(cap)
        if (audio != null) {
            val codec = audio.track.codec
            return listOfNotNull(codec.takeIf { it.isNotBlank() }, audio.track.bitrate.takeIf { it > 0 }?.let { "${it}k" })
                .joinToString(" ")
        }
        if (cap == null) return ""
        return if (item.usesBridge || item.music) "${cap}p" else BiliApi.label(cap)
    }

    fun collectionDirectoryName(item: MediaItem): String? {
        if (item.x != null || item.playlistId?.startsWith("ne:artist:") == true) return null
        val title = item.collectionTitle?.takeIf { it.isNotBlank() } ?: when {
            item.netease != null && item.playlistId?.startsWith("ne:album:") == true -> item.netease.album
            item.netease == null && !item.usesBridge && !item.music && item.kind == "video" && item.partCount > 1 -> item.title
            else -> return null
        }
        return safeDirectoryName(title)
    }

    internal fun safeDirectoryName(value: String): String? {
        val visibleName = value.trimStart { it == '.' || it.isWhitespace() }
        val normalized = sanitize(visibleName).takeIf { it.isNotBlank() } ?: return null
        return takeUtf8Bytes(guardDeviceName(normalized), 240).trimEnd('.', ' ')
    }

    fun normalize(input: String, extension: String = ".mp4"): String {
        val stem = input.trim().let { if(it.endsWith(extension, ignoreCase = true)) it.dropLast(extension.length) else it }
        return guardDeviceName(sanitize(stem).ifBlank { "video" }) + extension
    }

    private fun sanitize(value: String): String {
        val codepoints = value.replace(unsafeCharacter, "_").trim().trimEnd('.', ' ').codePoints().limit(100).toArray()
        return String(codepoints, 0, codepoints.size).trimEnd('.', ' ')
    }

    private fun guardDeviceName(value: String): String =
        if (deviceName.matches(value.substringBefore('.').trimEnd(' '))) "_$value" else value

    private fun takeUtf8Bytes(value: String, limit: Int): String {
        var bytes = 0
        var end = 0
        var codePoints = 0
        while (end < value.length && codePoints < 100) {
            val cp = value.codePointAt(end)
            bytes += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes > limit) break
            end += Character.charCount(cp)
            codePoints++
        }
        return value.substring(0, end)
    }

    fun candidate(name: String, n: Int) = if(n == 0) name else "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}"
}
