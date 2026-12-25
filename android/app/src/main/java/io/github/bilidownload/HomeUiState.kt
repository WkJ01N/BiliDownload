package io.github.bilidownload

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_SAVED_PARSE_ITEMS = 200
internal const val MAX_SAVED_TEXT_LENGTH = 64 * 1024

internal data class HomeParseOutcome(
    val token: Long,
    val request: HomeParseInput,
    val preferAudio: Boolean,
    val forceRefresh: Boolean,
    val sameInput: Boolean,
    val oldSelection: Set<String>?,
    val partial: Boolean,
    val catalogs: List<YoutubeCatalog> = emptyList(),
    val resolved: List<MediaItem> = emptyList(),
    val failureCount: Int = 0,
    val needsComponent: Boolean = false,
    val error: Throwable? = null,
)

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

    private val parseScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var parseJob: Job? = null
    private var nextParseToken: Long = 0L

    var isLinkParsing by mutableStateOf(false)
        private set
    var inFlightParseKey by mutableStateOf<String?>(null)
        private set
    var completedParse by mutableStateOf<HomeParseOutcome?>(null)
        private set
    var pendingQuickIntent by mutableStateOf(HomeQuickPendingIntent.None)
    var armedAutoDownloadKey by mutableStateOf<String?>(null)
    var pendingResumeAutoDownload by mutableStateOf(false)

    fun savedMedia(): String = pendingRestore ?: if (items === encodedFor) encoded else ""

    fun clearPendingQuickIntent() {
        pendingQuickIntent = HomeQuickPendingIntent.None
        armedAutoDownloadKey = null
        pendingResumeAutoDownload = false
    }

    fun consumeCompletedParse(): HomeParseOutcome? {
        val current = completedParse
        completedParse = null
        return current
    }

    fun cancelLinkParse() {
        parseJob?.cancel()
        parseJob = null
        isLinkParsing = false
        inFlightParseKey = null
        completedParse = null
        clearPendingQuickIntent()
    }

    fun startBackgroundLinkParse(
        request: HomeParseInput,
        preferAudio: Boolean,
        forceRefresh: Boolean,
        sameInput: Boolean,
        oldSelection: Set<String>?,
        previousItems: List<MediaItem>,
        previousPages: List<PlaylistPage>,
        partial: Boolean,
    ) {
        parseJob?.cancel()
        completedParse = null
        val token = ++nextParseToken
        inFlightParseKey = request.key
        isLinkParsing = true
        if (pendingQuickIntent == HomeQuickPendingIntent.AutoDownload && armedAutoDownloadKey == null) {
            armedAutoDownloadKey = request.key
        }
        val currentJob = parseScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (request.needsComponent && !BiliApplication.components.state.first { !it.checking }.ready) {
                    if (parseJob === coroutineContext[Job]) {
                        completedParse = HomeParseOutcome(
                            token = token,
                            request = request,
                            preferAudio = preferAudio,
                            forceRefresh = forceRefresh,
                            sameInput = sameInput,
                            oldSelection = oldSelection,
                            partial = partial,
                            needsComponent = true,
                        )
                    }
                    return@launch
                }
                val youtube = BiliApplication.youtube
                suspend fun resolveLink(url: String): YoutubeCatalog {
                    BridgeLink.parse(url)?.let { return youtube.resolve(it) }
                    return if (NeteaseLink.isAllowed(url)) {
                        val catalog = BiliApplication.netease.resolve(url)
                        YoutubeCatalog(catalog.items, catalog.target, variants = catalog.variants, audio = catalog.audio)
                    } else if (XLink.short(url) || XLink.parse(url) != null) {
                        youtube.xPost(XLink.parse(url) ?: XLink.expand(url))
                    } else YoutubeLink.parse(url)?.let { link ->
                        val catalog = youtube.resolve(link, request.expand)
                        val listId = link.playlist
                        if (listId == null || link.video != null && !request.expand) catalog
                        else {
                            val retained = previousItems.filter { it.playlistId == listId && it.music == link.music }
                            val indexedIds = retained.mapTo(mutableSetOf()) { it.id }
                            catalog.copy(
                                items = (catalog.items.filterNot { it.playlistId == null && it.id in indexedIds } + retained).distinctBy { it.id },
                                more = previousPages.firstOrNull { it.id == listId && it.music == link.music } ?: catalog.more,
                            )
                        }
                    } ?: run {
                        var target: String? = null
                        var more: PlaylistPage? = null
                        val items = BiliApplication.api.resolve(url, target = { target = it }, more = { more = it })
                        val listId = more?.id ?: items.firstOrNull()?.playlistId
                        val retained = if (listId == null) emptyList() else previousItems.filter { it.playlistId == listId }
                        val cursor = previousPages.firstOrNull { it.bili != null && it.id == listId } ?: more
                        YoutubeCatalog((items + retained).distinctBy { it.id }, target, cursor)
                    }
                }
                val results = withContext(Dispatchers.Default) {
                    request.links.mapMetadata { url ->
                        try {
                            val catalog = resolveLink(url)
                            if (partial && catalog.items.isEmpty() && catalog.more == null) {
                                throw BiliException("链接指定的条目已不可用。")
                            }
                            Result.success(catalog)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (!partial) throw e
                            Result.failure(e)
                        }
                    }
                }
                val catalogs = results.mapNotNull { it.getOrNull() }
                if (catalogs.isEmpty()) results.firstOrNull()?.getOrThrow()
                val resolved = withContext(Dispatchers.Default) {
                    val (music, other) = catalogs.flatMap { it.items }.distinctBy { it.id }.partition { it.music }
                    other + music
                }
                if (resolved.isEmpty() && catalogs.none { it.more != null }) {
                    throw BiliException("没有找到可下载的内容。")
                }
                if (parseJob === coroutineContext[Job]) {
                    completedParse = HomeParseOutcome(
                        token = token,
                        request = request,
                        preferAudio = preferAudio,
                        forceRefresh = forceRefresh,
                        sameInput = sameInput,
                        oldSelection = oldSelection,
                        partial = partial,
                        catalogs = catalogs,
                        resolved = resolved,
                        failureCount = results.size - catalogs.size,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (parseJob === coroutineContext[Job]) {
                    completedParse = HomeParseOutcome(
                        token = token,
                        request = request,
                        preferAudio = preferAudio,
                        forceRefresh = forceRefresh,
                        sameInput = sameInput,
                        oldSelection = oldSelection,
                        partial = partial,
                        error = e,
                    )
                }
            } finally {
                if (parseJob === coroutineContext[Job]) {
                    parseJob = null
                    inFlightParseKey = null
                    isLinkParsing = false
                }
            }
        }
        parseJob = currentJob
        currentJob.start()
    }

    override fun onCleared() {
        parseScope.cancel()
        super.onCleared()
    }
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
