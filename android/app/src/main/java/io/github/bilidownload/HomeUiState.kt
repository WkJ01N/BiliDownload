package io.github.bilidownload

import androidx.lifecycle.ViewModel
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

internal const val MAX_SAVED_PARSE_ITEMS = 200
internal const val MAX_SAVED_TEXT_LENGTH = 64 * 1024

// Only the current batch survives an Activity recreation. Never retain an Activity or a Compose callback.
internal class HomeUiState : ViewModel() {
    var items: List<MediaItem>? = null
    var selection: Set<String> = emptySet()
    var completedSelection: Set<String> = emptySet()
    var encodedFor: List<MediaItem>? = null
    var encoded = ""
    var pendingRestore: String? = null
    var clipboardSignature: List<String>? = null
    var lastSuggestion: String? = null

    fun savedMedia(): String = pendingRestore ?: if (items === encodedFor) encoded else ""
}

internal class HomeParseInput(val text: String, val expand: Boolean) {
    val links = Links.supported(text)
    val key = "$expand|" + if (links.isEmpty()) text.trim() else links.joinToString("\n")
    val needsComponent = links.any {
        YoutubeLink.parse(it) != null || XLink.parse(it) != null || XLink.short(it) || BridgeLink.parse(it) != null
    }
}

internal object HomeMediaCodec {
    private val type = object : TypeToken<List<MediaItem>>() {}.type

    fun encode(gson: Gson, items: List<MediaItem>): String {
        if (items.isEmpty() || items.size > MAX_SAVED_PARSE_ITEMS) return ""
        return gson.toJson(items, type).takeIf { it.length <= MAX_SAVED_TEXT_LENGTH }.orEmpty()
    }

    fun decode(gson: Gson, text: String): List<MediaItem>? {
        if (text.isEmpty() || text.length > MAX_SAVED_TEXT_LENGTH) return null
        return runCatching {
            val list = gson.fromJson<List<MediaItem>>(text, type)
            val ids = HashSet<String>()
            list.takeIf { it.size in 1..MAX_SAVED_PARSE_ITEMS && it.all { item ->
                item.id.isNotBlank() && ids.add(item.id) && item.title.isNotBlank()
            } }
        }.getOrNull()
    }
}

internal fun savedNames(names: Map<String, String>): List<String> {
    if (names.size > MAX_SAVED_PARSE_ITEMS || names.entries.sumOf { it.key.length + it.value.length } > MAX_SAVED_TEXT_LENGTH)
        return emptyList()
    return buildList(names.size * 2) {
        names.forEach { (id, name) -> add(id); add(name) }
    }
}

internal fun restoredNames(values: List<String>): Map<String, String> {
    if (values.size % 2 != 0 || values.size > MAX_SAVED_PARSE_ITEMS * 2) return emptyMap()
    return buildMap { for (index in values.indices step 2) put(values[index], values[index + 1]) }
}
