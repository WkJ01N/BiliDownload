package io.github.bilidownload

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

internal data class PortableUiSettings(
    val autoJumpToQueueOnDownload: Boolean,
    val autoJumpToCompletedOnFinish: Boolean,
    val showSettingDescriptions: Boolean,
    val showHomeQuickFab: Boolean,
)

internal data class PortableSettings(
    val theme: String,
    val accentColor: String,
    val listDensity: String,
    val fileNameTemplate: String,
    val network: NetworkSettings,
    val expandRelatedItems: Boolean,
    val autoCollectionDirectory: Boolean,
    val xSortByType: Boolean,
    val saveNeteaseLyrics: Boolean,
    val embedNeteaseLyrics: Boolean,
    val downloadVideoSubtitles: Boolean,
    val biliDanmaku: BiliDanmakuFormat,
    val concurrentDownloads: Int,
    val taskSpeedLimitKbPerSecond: Int,
    // v1 leaves the device's existing UI preferences untouched.
    val ui: PortableUiSettings? = null,
)

internal data class PortableBackupData(
    val settings: PortableSettings,
    val pending: List<String>,
    val completed: List<String>,
) {
    val schemaVersion: Int get() = if (settings.ui == null) 1 else 2
}

internal object PortableBackup {
    private const val versionError = "此配置与清单文件的版本不受支持。"
    private const val textBytes = 1024 * 1024
    private const val backupBytes = 5 * 1024 * 1024
    private const val textLinks = 100
    private const val backupLinks = 1000
    private const val formatError = "配置与清单文件格式无效。"
    private const val countError = "待下载清单与已完成清单各最多 1000 条链接。"
    private val themes = setOf("Default", "Light", "Dark")
    private val accents = setOf("Pink", "Blue", "Jade", "Amber", "Dynamic")
    private fun isValidAccent(value: String): Boolean =
        value in accents || AccentPreset.parseCustomRgb(value) != null
    private fun normalizeAccent(value: String): String = when {
        value in accents -> value
        AccentPreset.parseCustomRgb(value) != null -> AccentPreset.formatCustomKey(AccentPreset.parseCustomRgb(value)!!)
        else -> "Pink"
    }
    private val densities = setOf("Compact", "Standard", "Comfortable")

    fun readText(input: InputStream): List<String> {
        val bytes = readBounded(input, textBytes, "链接文件不能超过 1 MB。")
        val text = try {
            decode(bytes, allowUtf16 = true)
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("链接文件编码无效，请使用 UTF-8 或带 BOM 的 UTF-16。")
        }
        val links = linkedMapOf<String, String>()
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith('#')) continue
            val candidates = if (trimmed.contains("://")) Links.urlCandidates(trimmed)
                else Links.videoIdCandidates(trimmed)
            for (candidate in candidates) {
                val url = candidate.trimEnd('.', ',', ';', ')', ']', '!', '?')
                val bridge = BridgeLink.parse(url)
                val canonical = bridge?.url ?: PortableLinks.canonical(url) ?: continue
                if (bridge?.accessToken != null || canonical !in links) links[canonical] = bridge?.requestUrl ?: canonical
                require(links.size <= textLinks) { "链接文件最多可导入 100 条不同的链接。" }
            }
        }
        return links.values.toList()
    }

    /** [entries] are the task-store snapshot in newest-first order. */
    fun create(settings: PortableSettings, entries: List<DownloadEntry>): PortableBackupData {
        val pending = linkedSetOf<String>()
        val completed = linkedSetOf<String>()
        for (entry in entries) {
            val list = when (entry.state) {
                "Queued", "Downloading", "Merging", "Paused", "Failed" -> pending
                "Completed" -> completed
                else -> continue
            }
            if (list.size < backupLinks) PortableLinks.fromItem(entry.item)?.let(list::add)
            if (pending.size == backupLinks && completed.size == backupLinks) break
        }
        return PortableBackupData(settings.copy(
            theme = settings.theme.takeIf(themes::contains) ?: "Default",
            accentColor = normalizeAccent(settings.accentColor),
            listDensity = settings.listDensity.takeIf(densities::contains) ?: "Standard",
            fileNameTemplate = settings.fileNameTemplate.takeIf(::validTemplate) ?: FileNaming.DEFAULT,
            network = run {
                val safeProxy = NetworkSettings.stripProxyCredentials(settings.network.proxyAddress)
                val safeMode = if (settings.network.mode == ProxyMode.Custom && (safeProxy.isEmpty() || safeProxy.length > 512)) {
                    ProxyMode.System
                } else settings.network.mode
                val finalProxy = if (safeProxy.length <= 512) safeProxy else ""
                NetworkSettings.validate(safeMode, finalProxy, settings.network.neteaseRealIp)
            },
            concurrentDownloads = settings.concurrentDownloads.coerceIn(1, 4),
            taskSpeedLimitKbPerSecond = settings.taskSpeedLimitKbPerSecond.coerceAtLeast(0),
        ), pending.toList(), completed.toList())
    }

    fun write(output: OutputStream, data: PortableBackupData, schemaVersion: Int = data.schemaVersion) {
        require(schemaVersion in 1..2) { versionError }
        val preferences = data.settings
        val settings = JsonObject().apply {
            addProperty("theme", preferences.theme)
            addProperty("accentColor", preferences.accentColor)
            addProperty("listDensity", preferences.listDensity)
            addProperty("fileNameTemplate", preferences.fileNameTemplate)
            add("network", JsonObject().apply {
                addProperty("mode", preferences.network.mode.name)
                addProperty("proxyAddress", preferences.network.proxyAddress)
                addProperty("neteaseRealIp", preferences.network.neteaseRealIp)
            })
            add("downloads", JsonObject().apply {
                addProperty("expandRelatedItems", preferences.expandRelatedItems)
                addProperty("autoCollectionDirectory", preferences.autoCollectionDirectory)
                addProperty("xSortByType", preferences.xSortByType)
                addProperty("saveNeteaseLyrics", preferences.saveNeteaseLyrics)
                addProperty("embedNeteaseLyrics", preferences.embedNeteaseLyrics)
                addProperty("downloadVideoSubtitles", preferences.downloadVideoSubtitles)
                addProperty("biliDanmaku", preferences.biliDanmaku.wireName())
                addProperty("concurrentDownloads", preferences.concurrentDownloads)
                addProperty("taskSpeedLimitKbPerSecond", preferences.taskSpeedLimitKbPerSecond)
            })
            if (schemaVersion == 2) {
                val ui = requireNotNull(preferences.ui) { formatError }
                add("ui", JsonObject().apply {
                    addProperty("autoJumpToQueueOnDownload", ui.autoJumpToQueueOnDownload)
                    addProperty("autoJumpToCompletedOnFinish", ui.autoJumpToCompletedOnFinish)
                    addProperty("showSettingDescriptions", ui.showSettingDescriptions)
                    addProperty("showHomeQuickFab", ui.showHomeQuickFab)
                })
            }
        }
        // Public URLs and allowed preferences are the only data the writer receives.
        readSettings(settings, schemaVersion)
        val root = JsonObject().apply {
            addProperty("schemaVersion", schemaVersion)
            add("settings", settings)
            add("links", JsonObject().apply {
                add("pending", writeLinks(data.pending))
                add("completed", writeLinks(data.completed))
            })
        }
        output.write((root.toString() + "\n").toByteArray(Charsets.UTF_8))
    }

    fun read(input: InputStream): PortableBackupData {
        val bytes = readBounded(input, backupBytes, "配置与清单文件不能超过 5 MB。")
        val root = readJson(bytes)
        require(root.isJsonObject) { formatError }
        val manifest = root.asJsonObject
        val version = manifest.integer("schemaVersion")
        require(version in 1..2) { versionError }
        manifest.requireFields("schemaVersion", "settings", "links")
        val settings = readSettings(manifest.objectField("settings"), version)
        val links = manifest.objectField("links").requireFields("pending", "completed")
        return PortableBackupData(settings, readLinks(links, "pending"), readLinks(links, "completed"))
    }

    private fun readSettings(settings: JsonObject, version: Int): PortableSettings {
        val fields = setOf("theme", "accentColor", "listDensity", "fileNameTemplate", "network", "downloads")
        require(settings.keySet() == if (version == 2) fields + "ui" else fields) { formatError }
        val ui = if (version == 2) {
            val values = settings.objectField("ui").requireFields(
                "autoJumpToQueueOnDownload", "autoJumpToCompletedOnFinish", "showSettingDescriptions", "showHomeQuickFab",
            )
            PortableUiSettings(
                autoJumpToQueueOnDownload = values.boolean("autoJumpToQueueOnDownload"),
                autoJumpToCompletedOnFinish = values.boolean("autoJumpToCompletedOnFinish"),
                showSettingDescriptions = values.boolean("showSettingDescriptions"),
                showHomeQuickFab = values.boolean("showHomeQuickFab"),
            )
        } else null
        val theme = settings.string("theme").also { require(it in themes) { formatError } }
        val accent = settings.string("accentColor").also { require(isValidAccent(it)) { formatError } }
        val density = settings.string("listDensity").also { require(it in densities) { formatError } }
        val template = settings.string("fileNameTemplate").also { require(validTemplate(it)) { formatError } }
        val network = settings.objectField("network").requireFields("mode", "proxyAddress", "neteaseRealIp")
        val mode = ProxyMode.entries.firstOrNull { it.name == network.string("mode") } ?: invalid()
        val address = network.string("proxyAddress").also {
            require(it.length <= 512 && !NetworkSettings.hasProxyCredentials(it)) { formatError }
        }
        val realIp = network.string("neteaseRealIp").also { require(it.length <= 15) { formatError } }
        val networkSettings = try {
            NetworkSettings.validate(mode, address, realIp)
        } catch (_: IllegalArgumentException) {
            invalid()
        }

        val downloads = settings.objectField("downloads").requireFields(
            "expandRelatedItems", "autoCollectionDirectory", "xSortByType", "saveNeteaseLyrics",
            "embedNeteaseLyrics", "downloadVideoSubtitles", "biliDanmaku", "concurrentDownloads", "taskSpeedLimitKbPerSecond",
        )
        val formatName = downloads.string("biliDanmaku")
        val danmaku = BiliDanmakuFormat.entries.firstOrNull { it.wireName() == formatName } ?: invalid()
        val count = downloads.integer("concurrentDownloads").also { require(it in 1..4) { formatError } }
        val speed = downloads.integer("taskSpeedLimitKbPerSecond").also { require(it >= 0) { formatError } }
        return PortableSettings(theme, accent, density, template, networkSettings,
            downloads.boolean("expandRelatedItems"), downloads.boolean("autoCollectionDirectory"),
            downloads.boolean("xSortByType"), downloads.boolean("saveNeteaseLyrics"),
            downloads.boolean("embedNeteaseLyrics"), downloads.boolean("downloadVideoSubtitles"), danmaku, count, speed, ui)
    }

    private val privateTemplate = Regex(
        """[/\\]|=\s*[^\s{]|(?:cookies?|authorization|sessdata|music_[ua]|bili_jct|csrf|token|password|signature|(?:api|access)[_-]?key|session(?:id)?|sid)\s*[:=]|(?:^|\s)bearer\s+""",
        RegexOption.IGNORE_CASE,
    )

    private fun validTemplate(template: String): Boolean = template.length <= 256 && !privateTemplate.containsMatchIn(template) &&
        template.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(template) &&
        runCatching { FileNaming.validate(template) }.isSuccess

    private fun BiliDanmakuFormat.wireName(): String = if (this == BiliDanmakuFormat.Off) "Disabled" else name

    private fun readLinks(links: JsonObject, name: String): List<String> {
        val list = links.get(name)?.takeIf(JsonElement::isJsonArray)?.asJsonArray ?: invalid()
        return list.map { value ->
            val url = value.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive?.takeIf(JsonPrimitive::isString)
                ?.asString ?: invalid()
            PortableLinks.canonical(url) ?: invalid()
        }.distinct()
    }

    private fun writeLinks(links: List<String>): JsonArray {
        require(links.size <= backupLinks) { countError }
        return JsonArray().apply {
            links.map { url -> PortableLinks.canonical(url) ?: invalid() }.distinct().forEach(::add)
        }
    }

    private fun JsonObject.requireFields(vararg names: String): JsonObject {
        require(keySet() == names.toSet()) { formatError }
        return this
    }

    private fun JsonObject.objectField(name: String): JsonObject =
        get(name)?.takeIf(JsonElement::isJsonObject)?.asJsonObject ?: invalid()

    private fun JsonObject.primitive(name: String): JsonPrimitive =
        get(name)?.takeIf(JsonElement::isJsonPrimitive)?.asJsonPrimitive ?: invalid()

    private fun JsonObject.string(name: String): String = primitive(name).takeIf(JsonPrimitive::isString)?.asString ?: invalid()
    private fun JsonObject.integer(name: String): Int = primitive(name).takeIf(JsonPrimitive::isNumber)?.asInt ?: invalid()
    private fun JsonObject.boolean(name: String): Boolean = primitive(name).takeIf(JsonPrimitive::isBoolean)?.asBoolean ?: invalid()

    private fun invalid(): Nothing = throw IllegalArgumentException(formatError)

    private fun readJson(bytes: ByteArray): JsonElement = try {
        JsonReader(StringReader(decode(bytes, allowUtf16 = false))).use { reader ->
            reader.strictness = Strictness.STRICT
            val value = readValue(reader, 0)
            require(reader.peek() == JsonToken.END_DOCUMENT) { formatError }
            value
        }
    } catch (_: IOException) {
        invalid()
    } catch (_: IllegalStateException) {
        invalid()
    }

    private fun readValue(reader: JsonReader, depth: Int): JsonElement {
        require(depth <= 4) { formatError }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                reader.beginObject()
                while (reader.hasNext()) {
                    require(size() < 9) { formatError }
                    val key = reader.nextName()
                    require(!has(key)) { formatError }
                    add(key, readValue(reader, depth + 1))
                }
                reader.endObject()
            }
            JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                reader.beginArray()
                while (reader.hasNext()) {
                    require(size() < backupLinks) { countError }
                    add(readValue(reader, depth + 1))
                }
                reader.endArray()
            }
            JsonToken.STRING -> JsonPrimitive(reader.nextString())
            JsonToken.NUMBER -> JsonPrimitive(reader.nextString().toIntOrNull() ?: invalid())
            JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
            else -> invalid()
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int, error: String): ByteArray {
        val buffer = ByteArray(8192)
        val content = ByteArrayOutputStream()
        while (true) {
            val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - content.size() + 1))
            if (count == -1) return content.toByteArray()
            require(count > 0) { "无法读取文件。" }
            require(content.size() + count <= maxBytes) { error }
            content.write(buffer, 0, count)
        }
    }

    private fun decode(bytes: ByteArray, allowUtf16: Boolean): String {
        val (encoding, offset) = when {
            bytes.hasPrefix(0xef, 0xbb, 0xbf) -> Charsets.UTF_8 to 3
            allowUtf16 && bytes.hasPrefix(0xff, 0xfe) -> Charsets.UTF_16LE to 2
            allowUtf16 && bytes.hasPrefix(0xfe, 0xff) -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        return encoding.newDecoder().decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
    }

    private fun ByteArray.hasPrefix(vararg prefix: Int): Boolean =
        size >= prefix.size && prefix.indices.all { (this[it].toInt() and 0xff) == prefix[it] }
}
