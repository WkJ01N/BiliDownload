package io.github.bilidownload

object FileNaming {
    const val DEFAULT = "{name}"
    val variables = listOf("name", "title", "part", "index", "bvid", "id")
    private val token = Regex("\\{([^{}]+)\\}")
    fun validate(template: String) {
        require(template.isNotBlank()) { "文件名模板不能为空。" }
        val rest = token.replace(template) { require(it.groupValues[1] in variables) { "未知的文件名变量：${it.value}" }; "" }
        require('{' !in rest && '}' !in rest) { "文件名模板的花括号不完整。" }
    }
    fun render(item: MediaItem, template: String = DEFAULT, custom: String? = null, extension: String = ".mp4"): String {
        if(custom != null) return normalize(custom, extension)
        validate(template)
        val part = item.partTitle.trim()
        val name = if (item.x != null) "${item.x.handle}-${item.x.postId}" + if(item.x.document == null) "-${item.index}" else "" else if (item.playlistId != null) item.index.toString().padStart(2, '0') + " " + item.title else if(item.partCount > 1 || item.kind != "video") "${item.title} P${item.index}" + if(part.isBlank() || part == item.title.trim()) "" else " $part" else item.title
        val values = mapOf("name" to name, "title" to item.title, "part" to item.partTitle, "index" to item.index.toString(), "bvid" to item.bvid, "id" to (item.youtubeId ?: item.id))
        return normalize(token.replace(template) { values.getValue(it.groupValues[1]) }, extension)
    }
    /**
     * NetEase display name: "歌手 - 曲名" (design §3.4). Album/playlist/artist items get the
     * 1-based track-index prefix, matching the existing `{index} {title}` convention.
     */
    fun renderNetease(item: MediaItem, template: String = DEFAULT, custom: String? = null, extension: String = ".mp3"): String {
        if(custom != null) return normalize(custom, extension)
        validate(template)
        val artist = item.netease?.artist?.takeIf { it.isNotBlank() } ?: item.partTitle.trim()
        val base = if (artist.isBlank() || artist == item.title.trim()) item.title else "$artist - ${item.title}"
        val name = if (item.playlistId != null) item.index.toString().padStart(2, '0') + " " + base else base
        val values = mapOf("name" to name, "title" to item.title, "part" to artist, "index" to item.index.toString(), "bvid" to item.bvid, "id" to item.id)
        return normalize(token.replace(template) { values.getValue(it.groupValues[1]) }, extension)
    }
    fun normalize(input: String, extension: String = ".mp4"): String {
        var value = input.trim().let { if(it.endsWith(extension, ignoreCase = true)) it.dropLast(extension.length) else it }
        value = value.replace(Regex("[\\p{Cc}<>:\"/\\\\|?*]"), "_").trim().trimEnd('.', ' ')
        value = String(value.codePoints().limit(100).toArray(), 0, value.codePointCount(0, value.length).coerceAtMost(100)).trimEnd('.', ' ')
        if(value.isBlank()) value = "video"
        if(Regex("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$").matches(value.substringBefore('.'))) value = "_$value"
        return value + extension
    }
    fun candidate(name: String, n: Int) = if(n == 0) name else "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}"
}
