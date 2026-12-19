package io.github.bilidownload

import android.Manifest
import android.content.*
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.viewModels
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.bilidownload.ui.components.SaltAnimatedAlertBanner
import io.github.bilidownload.ui.components.LocalFloatingBarHeight
import io.github.bilidownload.ui.components.SaltBatchActionBar
import io.github.bilidownload.ui.components.SaltCheckbox
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltFloatingNavBar
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.SaltTextField
import io.github.bilidownload.ui.screens.HomeSearchContent
import io.github.bilidownload.ui.screens.HomeScreen
import io.github.bilidownload.ui.screens.PortableImportDialog
import io.github.bilidownload.ui.screens.QueueScreen
import io.github.bilidownload.ui.screens.RedownloadSheetHost
import io.github.bilidownload.ui.screens.SettingsScreen
import io.github.bilidownload.ui.screens.rememberAudioToolbox
import io.github.bilidownload.ui.screens.ToolboxState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import kotlin.math.roundToInt

private const val LINKS_PER_IMPORT_BATCH = 100
private const val DEFAULT_NAV_REALTIME_BLUR = true
private val QUICK_FAB_POSITIONS = setOf("Left", "Center", "Right")

internal object SubPageAnimationSettings {
    const val SLIDE = "Slide"
    const val SCALE_FADE = "ScaleFade"
    const val FADE = "Fade"

    const val DEFAULT_STYLE = SLIDE
    const val DEFAULT_DURATION_MS = 300
    const val DEFAULT_DAMPING = 0.92f
    const val DEFAULT_INTENSITY = 1.0f

    val DURATION_RANGE = 180..520
    val DAMPING_RANGE = 0.72f..1.00f
    val INTENSITY_RANGE = 0.5f..1.6f
    const val DURATION_STEP_MS = 20
    const val DAMPING_STEP = 0.01f
    const val INTENSITY_STEP = 0.1f

    fun normalizeStyle(value: String?): String = when (value) {
        SLIDE, SCALE_FADE, FADE -> value
        else -> DEFAULT_STYLE
    }

    fun normalizeDurationMs(value: Int): Int =
        (value.coerceIn(DURATION_RANGE).toFloat() / DURATION_STEP_MS).roundToInt() * DURATION_STEP_MS

    fun normalizeDamping(value: Float): Float =
        if (value.isNaN()) DEFAULT_DAMPING else (value.coerceIn(DAMPING_RANGE) * 100f).roundToInt() / 100f

    fun normalizeIntensity(value: Float): Float =
        if (value.isNaN()) DEFAULT_INTENSITY else (value.coerceIn(INTENSITY_RANGE) * 10f).roundToInt() / 10f

    fun backDurationMs(durationMs: Int): Int = (durationMs * 0.88f).roundToInt().coerceIn(150, 480)
}

private val savedText = Saver<String?, String>(
    save = { text -> text?.takeIf { it.length <= MAX_SAVED_TEXT_LENGTH } },
    restore = { it },
)

private val savedDraft = Saver<String, String>(
    save = { value -> value.takeIf { it.length <= 4096 } },
    restore = { it },
)

private val pendingComponentSaver = Saver<Bundle?, Bundle>(
    save = { request -> request?.takeIf {
        it.getString("input").orEmpty().length <= MAX_SAVED_TEXT_LENGTH &&
            (it.getStringArrayList("tasks")?.size ?: 0) <= MAX_SAVED_PARSE_ITEMS
    } },
    restore = { it },
)

// Refreshing the same link also starts a new batch. An older enqueue may still be in flight.
internal data class HomeResultBatch(val key: String, val revision: Int) {
    fun acceptedKey(current: HomeResultBatch?, result: DownloadActions.BatchResult): String? =
        key.takeIf { current == this && result.failed == 0 }
}

private val queueFilterSaver = listSaver<QueueFilterState, String>(
    save = { filter ->
        val platforms = if (filter.hasPlatformFilter) filter.platforms.map { it.name } else emptyList()
        listOf(filter.mediaType.name, filter.taskState.name, filter.fileFilter.name, filter.sortOrder.name) + platforms
    },
    restore = { saved ->
        val platforms = saved.drop(4).toSet()
        QueueFilterState(
            platforms = QueuePlatform.entries.filter { it != QueuePlatform.All && it.name in platforms }.toSet(),
            mediaType = QueueMediaType.entries.firstOrNull { it.name == saved.getOrNull(0) } ?: QueueMediaType.All,
            taskState = QueueTaskStateFilter.entries.firstOrNull { it.name == saved.getOrNull(1) } ?: QueueTaskStateFilter.All,
            fileFilter = CompletedFileFilter.entries.firstOrNull { it.name == saved.getOrNull(2) } ?: CompletedFileFilter.All,
            sortOrder = QueueSortOrder.entries.firstOrNull { it.name == saved.getOrNull(3) } ?: QueueSortOrder.Newest,
        )
    },
)

private data class FilteredQueue(val rows: List<DownloadEntry>, val ready: Boolean = true)

@Composable
private fun rememberFilteredQueue(
    entries: List<DownloadEntry>, query: String, filter: QueueFilterState,
    states: Map<out String?, CompletedFileState> = emptyMap(),
): FilteredQueue {
    if (filter.isDefault && query.isBlank()) return FilteredQueue(entries)
    if (entries.size < 200) {
        val search = remember { QueueSearch() }
        return remember(entries, query, filter, states) { FilteredQueue(search.filter(entries, query, filter, states)) }
    }

    // A cancelled search may still be normalizing a document. Serialize access to its mutable cache.
    val search = remember { QueueSearch() }
    val gate = remember { Mutex() }
    val request = remember(entries, query, filter, states) { Any() }
    var result by remember(entries) { mutableStateOf<Pair<Any, List<DownloadEntry>>?>(null) }
    LaunchedEffect(request) {
        val rows = withContext(Dispatchers.Default) {
            gate.withLock {
                ensureActive()
                search.filter(entries, query, filter, states)
            }
        }
        result = request to rows
    }
    // Retain the current viewport while typing, but never prune selections against an older query.
    return FilteredQueue(result?.second.orEmpty(), result?.first === request)
}

// Keep each tab's Compose code in a separate method instead of inlining it into the shared surface.
@Composable
private fun MainTabPage(barHeightPx: Int, content: @Composable () -> Unit) {
    val height = with(LocalDensity.current) { barHeightPx.toDp() }
    CompositionLocalProvider(LocalFloatingBarHeight provides height, content = content)
}

internal val DownloadEntry.reparseAsAudio: Boolean
    get() = audioOutput != null || (item.x == null && item.externalPlatform == null)

private data class ParsedCacheEntry(
    val items: List<MediaItem>,
    val defaultSelected: Set<String>,
    val pages: List<PlaylistPage>,
    val variants: Map<String, List<Variant>>,
    val audio: Map<String, List<AudioTrack>>,
    val cachedAtMs: Long,
    val sessionRevision: Int,
)

class MainActivity : ComponentActivity() {
    private var input by mutableStateOf("")
    private var incoming by mutableIntStateOf(0)
    private var clipboardIncoming by mutableIntStateOf(0)
    private var detectRequested = false
    private val homeState by viewModels<HomeUiState>()
    private val toolboxState by viewModels<ToolboxState>()
    private var clipboardJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestHighRefreshRate()
        if (savedInstanceState != null) {
            input = savedInstanceState.getString("input").orEmpty()
            if (homeState.items == null) homeState.pendingRestore = savedInstanceState.getString("parsedMedia")
        } else acceptIntent(intent)
        setContent { BiliScreen() }
    }

    override fun onResume() {
        super.onResume()
        requestHighRefreshRate()
    }

    private fun requestHighRefreshRate() {
        runCatching {
            val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else null
            val currentMode = activeDisplay?.mode ?: return
            val bestMode = activeDisplay.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate } ?: return
            val attrs = window.attributes
            if (attrs.preferredDisplayModeId != bestMode.modeId || attrs.preferredRefreshRate != bestMode.refreshRate) {
                attrs.preferredDisplayModeId = bestMode.modeId
                attrs.preferredRefreshRate = bestMode.refreshRate
                window.attributes = attrs
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("input", input.takeIf { it.length <= MAX_SAVED_TEXT_LENGTH })
        outState.putString("parsedMedia", homeState.savedMedia())
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptIntent(intent)
    }

    private fun acceptIntent(intent: Intent) {
        clipboardJob?.cancel()
        if (intent.action == Intent.ACTION_SEND) {
            homeState.lastSuggestion = null
            input = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
            incoming++
        }
        if (intent.action == "io.github.bilidownload.PASTE") detectRequested = true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        clipboardJob?.cancel()
        if (!hasFocus) return
        requestHighRefreshRate()
        val explicit = detectRequested
        detectRequested = false
        val settings = getSharedPreferences("settings", MODE_PRIVATE)
        if (!explicit && (!settings.getBoolean("detect", false) || input.isNotBlank() && input != homeState.lastSuggestion)) return
        val before = input
        val text = clipboardText().firstOrNull().orEmpty()
        clipboardJob = lifecycleScope.launch {
            val links = if (!explicit && text.length > MAX_SAVED_TEXT_LENGTH) emptyList()
                else withContext(Dispatchers.Default) { Links.clipboardLinks(text) }
            if (!hasWindowFocus() || input != before || !explicit && !settings.getBoolean("detect", false)) return@launch
            if (!explicit && links == homeState.clipboardSignature) return@launch
            homeState.clipboardSignature = links
            if (links.isEmpty()) return@launch
            input = links.joinToString("\n")
            homeState.lastSuggestion = input
            clipboardIncoming++
        }
    }

    // coerceToText may synchronously open a document through a remote content provider.
    private fun clipboardText(): List<String> = runCatching {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip ?: return emptyList()
        (0 until clip.itemCount).mapNotNull { index ->
            val item = clip.getItemAt(index)
            item.text?.toString() ?: item.uri?.takeIf { it.scheme == "https" || it.scheme == "http" }?.toString()
        }
    }.getOrDefault(emptyList())

    @Composable
    private fun BiliScreen() {
        val prefs = remember { getSharedPreferences("settings", MODE_PRIVATE) }
        var theme by rememberSaveable { mutableStateOf(prefs.getString("theme", "Default")!!) }
        var accent by rememberSaveable { mutableStateOf(prefs.getString("accent", "Pink") ?: "Pink") }
        var listDensity by rememberSaveable { mutableStateOf(prefs.getString("listDensity", "Standard") ?: "Standard") }
        var showSettingsDescriptions by rememberSaveable { mutableStateOf(prefs.getBoolean("showSettingsDescriptions", false)) }
        var pageAnimStyle by rememberSaveable { mutableStateOf(prefs.getString("pageAnimStyle", "SharedAxis") ?: "SharedAxis") }
        var pageAnimDurationMs by rememberSaveable { mutableIntStateOf(prefs.getInt("pageAnimDurationMs", 340).coerceIn(200, 520)) }
        var pageAnimDamping by rememberSaveable { mutableFloatStateOf(prefs.getFloat("pageAnimDamping", 0.90f).coerceIn(0.72f, 1.0f)) }
        var pageAnimIntensity by rememberSaveable { mutableFloatStateOf(prefs.getFloat("pageAnimIntensity", 1.0f).coerceIn(0.5f, 1.6f)) }
        var subPageAnimStyle by rememberSaveable {
            val saved = prefs.getString("subPageAnimStyle", SubPageAnimationSettings.DEFAULT_STYLE)
            mutableStateOf(SubPageAnimationSettings.normalizeStyle(saved))
        }
        var subPageAnimDurationMs by rememberSaveable {
            val saved = prefs.getInt("subPageAnimDurationMs", SubPageAnimationSettings.DEFAULT_DURATION_MS)
            mutableIntStateOf(SubPageAnimationSettings.normalizeDurationMs(saved))
        }
        var subPageAnimDamping by rememberSaveable {
            val saved = prefs.getFloat("subPageAnimDamping", SubPageAnimationSettings.DEFAULT_DAMPING)
            mutableFloatStateOf(SubPageAnimationSettings.normalizeDamping(saved))
        }
        var subPageAnimIntensity by rememberSaveable {
            val saved = prefs.getFloat("subPageAnimIntensity", SubPageAnimationSettings.DEFAULT_INTENSITY)
            mutableFloatStateOf(SubPageAnimationSettings.normalizeIntensity(saved))
        }
        var navFollowSpeed by rememberSaveable { mutableFloatStateOf(prefs.getFloat("navFollowSpeed", 22.5f).coerceIn(14f, 34f)) }
        var navBounciness by rememberSaveable { mutableFloatStateOf(prefs.getFloat("navBounciness", 0.20f).coerceIn(0f, 1f)) }
        var navLiquidDeform by rememberSaveable { mutableFloatStateOf(prefs.getFloat("navLiquidDeform", 1.15f).coerceIn(0.3f, 2.0f)) }
        var navDockPressScale by rememberSaveable { mutableFloatStateOf(prefs.getFloat("navDockPressScale", 1.04f).coerceIn(1.00f, 1.08f)) }
        var navRealtimeBlur by rememberSaveable { mutableStateOf(prefs.getBoolean("navRealtimeBlur", DEFAULT_NAV_REALTIME_BLUR)) }
        var autoJumpQueueOnDownload by rememberSaveable { mutableStateOf(prefs.getBoolean("autoJumpQueueOnDownload", true)) }
        var autoJumpCompletedOnFinish by rememberSaveable { mutableStateOf(prefs.getBoolean("autoJumpCompletedOnFinish", false)) }
        var quickFabEnabled by rememberSaveable { mutableStateOf(prefs.getBoolean("quickFabEnabled", true)) }
        var quickFabPosition by rememberSaveable {
            mutableStateOf(prefs.getString("quickFabPosition", "Right")?.takeIf { it in QUICK_FAB_POSITIONS } ?: "Right")
        }
        val dark = theme == "Dark" || theme == "Default" && isSystemInDarkTheme()

        DisposableEffect(dark) {
            enableEdgeToEdge(
                statusBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
                navigationBarStyle = if (dark) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            )
            onDispose {}
        }

        BiliTheme(dark = dark, accent = accent) {
            val scope = rememberCoroutineScope()
            val haptic = LocalHapticFeedback.current
            var currentTab by rememberSaveable { mutableIntStateOf(0) }
            var completedFileRevision by remember { mutableIntStateOf(0) }
            var settingsSubPage by rememberSaveable { mutableStateOf("Overview") }
            var previousTab by remember { mutableIntStateOf(0) }
            val mountedTabs = remember { mutableStateMapOf<Int, Boolean>() }
            mountedTabs[currentTab] = true
            val pageTransition = remember { Animatable(1f) }
            var transitionRunning by remember { mutableStateOf(false) }
            var navJob by remember { mutableStateOf<Job?>(null) }

            fun navigateToTab(target: Int) {
                if (target == currentTab) return
                if (target == 2) completedFileRevision++
                if (target != 3) settingsSubPage = "Overview"
                mountedTabs[target] = true
                previousTab = currentTab
                currentTab = target
                navJob?.cancel()
                val norm = ((pageAnimDurationMs - 200f) / 320f).coerceIn(0f, 1f)
                val stiffness = 520f + (140f - 520f) * norm
                val animSpec = spring<Float>(
                    dampingRatio = pageAnimDamping.coerceIn(0.72f, 1.0f),
                    stiffness = stiffness,
                )
                navJob = scope.launch {
                    transitionRunning = true
                    try {
                        pageTransition.snapTo(0f)
                        pageTransition.animateTo(1f, animationSpec = animSpec)
                    } finally {
                        transitionRunning = false
                    }
                }
            }

            val youtube = BiliApplication.youtube
            val ytAccount by youtube.session.account.collectAsStateWithLifecycle()
            val xAccount by youtube.xSession.account.collectAsStateWithLifecycle()
            val netease = BiliApplication.netease
            val neteaseAccount by netease.session.account.collectAsStateWithLifecycle()
            var searchMode by rememberSaveable { mutableStateOf(false) }
            var searchInput by rememberSaveable(stateSaver = savedDraft) { mutableStateOf("") }
            var searchKind by rememberSaveable { mutableStateOf(NeteaseSearchKind.Song) }
            var searchSubmitted by remember { mutableStateOf(false) }
            var searchFinished by remember { mutableStateOf(false) }
            var searchOffset by remember { mutableStateOf<Int?>(null) }
            var searchCollections by remember { mutableStateOf(emptyList<NeteaseSearchCollection>()) }
            var expandedSearchCollection by remember { mutableStateOf<NeteaseSearchCollection?>(null) }
            var neteaseQuality by rememberSaveable { mutableIntStateOf(0) }
            var saveNeteaseLyrics by remember { mutableStateOf(prefs.getBoolean(DownloadExtraPreferences.SAVE_NETEASE_LYRICS, false)) }
            var embedNeteaseLyrics by remember { mutableStateOf(prefs.getBoolean(DownloadExtraPreferences.EMBED_NETEASE_LYRICS, false)) }
            var downloadVideoSubtitles by remember { mutableStateOf(prefs.getBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, false)) }
            var biliDanmakuFormat by remember {
                mutableStateOf(BiliDanmakuFormat.fromSetting(prefs.getString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, null)))
            }
            var xGrouped by remember { mutableStateOf(prefs.getBoolean("xGrouped", true)) }
            var autoCollectionDirectory by remember { mutableStateOf(prefs.getBoolean(FileNaming.AUTO_COLLECTION_DIRECTORY_KEY, false)) }
            var gifIds by rememberSaveable(stateSaver = listSaver<Set<String>, String>(
                save = { if (it.size <= MAX_SAVED_PARSE_ITEMS) it.toList() else emptyList() },
                restore = { it.toSet() },
            )) { mutableStateOf(emptySet<String>()) }
            val components = BiliApplication.components
            val componentState by components.state.collectAsStateWithLifecycle()
            var legacyComponents by remember { mutableStateOf(emptyList<LegacyComponent>()) }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    legacyComponents = withContext(Dispatchers.IO) {
                        LegacyComponent.entries.filter { it.installed(this@MainActivity) }
                    }
                }
            }

            var pendingComponent by rememberSaveable(stateSaver = pendingComponentSaver) { mutableStateOf<Bundle?>(null) }
            var exitingComponentDialog by remember { mutableStateOf<Pair<Bundle, ComponentState>?>(null) }
            fun requestComponent(operation: String, taskId: String? = null, preferAudio: Boolean = false) {
                pendingComponent = Bundle().apply {
                    putString("operation", operation)
                    if (operation == "parse" || operation == "details") putString("input", input)
                    putString("task", taskId)
                    putBoolean("audio", preferAudio)
                }
            }

            var expand by remember { mutableStateOf(prefs.getBoolean("expandRelated", false)) }
            val pagesSaver = listSaver<List<PlaylistPage>, String>(
                save = { list ->
                    if (list.size > MAX_SAVED_PARSE_ITEMS ||
                        list.sumOf { it.id.length + it.collectionTitle.orEmpty().length } > MAX_SAVED_TEXT_LENGTH
                    ) emptyList() else list.map {
                        val source = if (it.bili != null) "bili" else it.music.toString()
                        "${it.id}:${it.start}:$source:${it.collectionTitle.orEmpty()}"
                    }
                },
                restore = { list -> list.mapNotNull { saved ->
                    val fields = saved.split(':', limit = 4)
                    val start = fields.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
                    val source = fields.getOrNull(2)
                    val bili = if (source == "bili") BiliCollectionLink.fromSavedKey(fields[0]) ?: return@mapNotNull null else null
                    PlaylistPage(fields[0], start, source.toBoolean(), fields.getOrNull(3)?.takeIf { it.isNotBlank() }, bili)
                } },
            )
            var pages by rememberSaveable(stateSaver = pagesSaver) { mutableStateOf(emptyList<PlaylistPage>()) }
            var message by rememberSaveable { mutableStateOf("") }
            var messageIsError by rememberSaveable { mutableStateOf(false) }
            var loading by remember { mutableStateOf(false) }
            var importingFile by remember { mutableStateOf(false) }
            var backupToImport by remember { mutableStateOf<PortableBackupData?>(null) }
            var backupExportVersion by rememberSaveable { mutableIntStateOf(2) }
            var remainingImportedLinks by remember { mutableStateOf(emptyList<String>()) }
            var importedParseInput by remember { mutableStateOf<String?>(null) }
            var media by remember { mutableStateOf(homeState.items.orEmpty()) }
            var restoringMedia by remember { mutableStateOf(homeState.pendingRestore != null) }
            LaunchedEffect(media, searchMode) {
                val items = media
                if (!searchMode && items === homeState.encodedFor) return@LaunchedEffect
                homeState.encodedFor = null
                homeState.encoded = ""
                if (!searchMode && items.isNotEmpty()) {
                    val encoded = withContext(Dispatchers.Default) { HomeMediaCodec.encode(BiliApplication.gson, items) }
                    if (media === items) {
                        homeState.encoded = encoded
                        homeState.encodedFor = items
                    }
                }
            }
            var selected by rememberSaveable(stateSaver = listSaver<Set<String>, String>(
                save = { if (searchMode || it.size > MAX_SAVED_PARSE_ITEMS) emptyList() else it.toList() },
                restore = { it.toSet() },
            )) { mutableStateOf(homeState.selection) }
            SideEffect {
                homeState.items = if (searchMode) null else media
                homeState.selection = if (searchMode) emptySet() else selected
            }
            var mode by rememberSaveable { mutableIntStateOf(0) }
            var mp3 by rememberSaveable { mutableStateOf(false) }
            var bitrate by rememberSaveable { mutableIntStateOf(320) }
            val trackIdsSaver = Saver<Bundle, Bundle>(save = { it.takeIf { tracks -> tracks.size() <= MAX_SAVED_PARSE_ITEMS } }, restore = { it })
            var trackIds by rememberSaveable(stateSaver = trackIdsSaver) { mutableStateOf(Bundle()) }
            val audioCache = remember { mutableStateMapOf<String, List<AudioTrack>>() }
            val sizeCache = remember { mutableStateMapOf<String, List<Variant>>() }

            fun audioMode(item: MediaItem) = when {
                item.netease != null || item.externalPlatform?.audioOnly == true -> true
                else -> (item.x == null || item.x.audio && item.x.kind == "video") && (mode == 2 || mode == 0 && item.music)
            }
            fun videoMode(item: MediaItem) = item.netease == null && (item.x == null || item.x.video) && !audioMode(item)
            fun neteaseCode(item: MediaItem) = NeteaseQuality.selectedCode(item, neteaseQuality)
            fun output(item: MediaItem): AudioOutput? {
                if (!audioMode(item)) return null
                val mp3Kbps = if (mp3) bitrate else 0
                if (item.netease != null) return NeteaseQuality.homeOutput(item, neteaseQuality, mp3Kbps)
                val tracks = audioCache[item.id] ?: return null
                val actual = tracks.firstOrNull { it.id == trackIds.getString(item.id) } ?: tracks.firstOrNull() ?: return null
                return AudioOutput(actual, mp3Kbps)
            }
            fun ext(item: MediaItem) = when {
                audioMode(item) -> output(item)?.extension ?: if (mp3) ".mp3" else ".m4a"
                item.x?.kind == "gif" && item.id in gifIds -> ".gif"
                else -> item.x?.extension ?: ".mp4"
            }

            var preferredCap by rememberSaveable { mutableStateOf<Int?>(null) }
            val reference = media.firstOrNull { it.id in selected && videoMode(it) }
            val variants = reference?.let { sizeCache[it.id] }.orEmpty()
            val quality = preferredQuality(variants, preferredCap)
            val sizeLimit = variants.firstOrNull { it.quality == quality }
            val sizes = remember(media, selected, sizeLimit, mode, sizeCache.size) {
                if (sizeLimit == null) emptyMap() else media.asSequence()
                    .filter { it.id in selected && videoMode(it) }
                    .associate { item -> item.id to sizeCache[item.id]?.let { atMost(it, sizeLimit, item) } }
            }
            fun namingQuality(item: MediaItem): Int? = when {
                item.netease != null -> neteaseCode(item)
                videoMode(item) -> sizes[item.id]?.quality ?: sizeLimit?.quality
                else -> null
            }

            var detect by remember { mutableStateOf(prefs.getBoolean("detect", false)) }
            var directory by remember { mutableStateOf(prefs.getString("directory", null)) }
            var namingTemplate by rememberSaveable { mutableStateOf(prefs.getString("filenameTemplate", FileNaming.DEFAULT) ?: FileNaming.DEFAULT) }
            var namingDraft by rememberSaveable { mutableStateOf(namingTemplate) }
            val customNamesSaver = remember {
                listSaver<Map<String, String>, String>(save = { savedNames(it) }, restore = ::restoredNames)
            }
            var customNamesMap by rememberSaveable(stateSaver = customNamesSaver) { mutableStateOf(emptyMap()) }

            var sizeLoading by remember { mutableStateOf(false) }
            var detailRetry by remember { mutableStateOf(false) }
            var detailAttempt by remember { mutableIntStateOf(0) }
            var removeIds by rememberSaveable(stateSaver = listSaver<Set<String>, String>(
                save = { if (it.size > MAX_SAVED_PARSE_ITEMS) emptyList() else it.toList() },
                restore = { it.toSet() },
            )) { mutableStateOf(emptySet()) }
            var deleteLocalFiles by remember { mutableStateOf(false) }
            var removeRecordOnly by rememberSaveable { mutableStateOf(false) }
            var confirmClearCompleted by rememberSaveable { mutableStateOf(false) }
            var queueBatchInProgress by remember { mutableStateOf(false) }
            fun askRemove(ids: Set<String>, recordOnly: Boolean = false) {
                deleteLocalFiles = false
                removeRecordOnly = recordOnly
                removeIds = ids
            }
            var redownloadId by rememberSaveable { mutableStateOf<String?>(null) }
            var renameId by rememberSaveable { mutableStateOf<String?>(null) }
            var renameText by rememberSaveable(stateSaver = savedDraft) { mutableStateOf("") }
            var failureKind by rememberSaveable { mutableStateOf<String?>(null) }
            var retryParse by rememberSaveable { mutableStateOf(false) }
            var savedLastInput by remember { mutableStateOf(prefs.getString("lastParsedInput", null)) }
            var parsedInput by rememberSaveable(stateSaver = savedText) { mutableStateOf<String?>(null) }
            var activeParsedKey by rememberSaveable(stateSaver = savedText) { mutableStateOf<String?>(null) }
            var downloadedCurrentBatch by rememberSaveable { mutableStateOf(false) }
            var resultRevision by remember { mutableIntStateOf(0) }
            fun resetQuickClose() {
                downloadedCurrentBatch = false
                resultRevision++
            }
            fun currentLinkBatch(): HomeResultBatch? = activeParsedKey
                ?.takeIf { !searchMode && media.isNotEmpty() }
                ?.let { HomeResultBatch(it, resultRevision) }

            var sessionRevision by remember { mutableIntStateOf(0) }
            val parseCache = remember {
                object : LinkedHashMap<String, ParsedCacheEntry>(16, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedCacheEntry>?): Boolean = size > 12
                }
            }
            var prepareParseJob by remember { mutableStateOf<Job?>(null) }
            var parseJob by remember { mutableStateOf<Job?>(null) }
            var inFlightParseKey by remember { mutableStateOf<String?>(null) }
            fun invalidateParseCache() {
                sessionRevision++
                parseCache.clear()
            }
            fun syncActiveCacheSnapshot() {
                val key = activeParsedKey ?: return
                val existing = parseCache[key] ?: return
                parseCache[key] = existing.copy(
                    items = media,
                    pages = pages,
                    variants = sizeCache.toMap(),
                    audio = audioCache.toMap(),
                )
            }
            var pendingTask by rememberSaveable { mutableStateOf<String?>(null) }
            var pendingPlatform by rememberSaveable { mutableStateOf(LoginPlatform.Bilibili) }

            val s0 = rememberLazyListState()
            val s1 = rememberLazyListState()
            val s2 = rememberLazyListState()
            val s3 = rememberLazyListState()
            val listStates = remember(s0, s1, s2, s3) { listOf(s0, s1, s2, s3) }
            val entriesSize by BiliApplication.store.entriesSize.collectAsStateWithLifecycle()
            val loadedCompleted by BiliApplication.store.completedEntries.collectAsStateWithLifecycle()
            val completedRows = loadedCompleted.orEmpty()
            val account by BiliApplication.session.account.collectAsStateWithLifecycle()

            LaunchedEffect(currentTab, autoJumpCompletedOnFinish) {
                if (currentTab != 1 || !autoJumpCompletedOnFinish) return@LaunchedEffect
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    val store = BiliApplication.store
                    // Rebase after startup, background activity, and time spent on other pages.
                    var previousCompletedIds = withContext(Dispatchers.IO) {
                        store.snapshot().asSequence().filter { it.state == "Completed" }.mapTo(HashSet()) { it.id }
                    }
                    store.entries.collect { entries ->
                        // Read both signals from the same store emission so the last task cannot race its completion.
                        val finished = withContext(Dispatchers.Default) {
                            val completedNow = entries.asSequence().filter { it.state == "Completed" }.mapTo(HashSet()) { it.id }
                            val justCompleted = completedNow.any { it !in previousCompletedIds }
                            previousCompletedIds = completedNow
                            justCompleted && entries.none { QueueTaskStateFilter.Active.accepts(it.state) }
                        }
                        if (finished &&
                            autoJumpCompletedOnFinish && currentTab == 1 && lifecycle.currentState == Lifecycle.State.RESUMED
                        ) {
                            navigateToTab(2)
                        }
                    }
                }
            }

            val completedFileProbe = remember { CompletedFileProbe(contentResolver) }
            val completedFileStates = remember(completedFileRevision) { mutableStateMapOf<String?, CompletedFileState>() }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                if (currentTab == 2) completedFileRevision++
            }
            LaunchedEffect(completedRows) {
                if (completedFileStates.isNotEmpty()) {
                    val remaining = withContext(Dispatchers.Default) { completedRows.mapTo(HashSet()) { it.uri } }
                    completedFileStates.keys.retainAll(remaining)
                }
            }
            suspend fun checkCompletedFile(entry: DownloadEntry): CompletedFileState {
                val status = completedFileProbe.check(entry.uri)
                completedFileStates[entry.uri] = status
                return status
            }
            fun withCompletedFile(entry: DownloadEntry, action: () -> Unit) {
                scope.launch {
                    if (checkCompletedFile(entry) == CompletedFileState.Missing) {
                        message = MissingCompletedFileLabel
                        messageIsError = false
                    } else action()
                }
            }

            var queueQuery by rememberSaveable(stateSaver = savedDraft) { mutableStateOf("") }
            var completedQuery by rememberSaveable(stateSaver = savedDraft) { mutableStateOf("") }
            var queueFilter by rememberSaveable(stateSaver = queueFilterSaver) { mutableStateOf(QueueFilterState()) }
            var completedFilter by rememberSaveable(stateSaver = queueFilterSaver) { mutableStateOf(QueueFilterState()) }
            val completedFileFilter = completedFilter.fileFilter
            var probingFiles by remember(completedRows, completedFileFilter, completedFileRevision) {
                mutableStateOf(completedFileFilter != CompletedFileFilter.All && completedRows.isNotEmpty())
            }
            // A batch of file checks should not relaunch a full-history search after every 12 files.
            val fileFilterStates = when {
                completedFileFilter == CompletedFileFilter.All -> emptyMap()
                probingFiles -> remember(completedRows, completedFileRevision) { completedFileStates.toMap() }
                else -> completedFileStates.toMap()
            }
            val completedMatches = rememberFilteredQueue(completedRows, completedQuery, completedFilter, fileFilterStates)
            val visibleCompleted = completedMatches.rows
            val selectionReady = loadedCompleted != null && completedMatches.ready && !probingFiles
            LaunchedEffect(currentTab, completedRows, completedFileFilter, completedFileRevision) {
                if (currentTab != 2 || !probingFiles) return@LaunchedEffect

                // Filter results need statuses for items outside the lazy list's viewport as well.
                val unchecked = completedRows.asSequence()
                    .filter { !it.uri.isNullOrBlank() && it.uri !in completedFileStates }
                    .distinctBy { it.uri }
                unchecked.chunked(12).forEach { batch ->
                    val statuses = coroutineScope {
                        batch.map { entry -> async { entry.uri to completedFileProbe.check(entry.uri) } }.awaitAll()
                    }
                    completedFileStates.putAll(statuses.toMap())
                }
                probingFiles = false
            }

            var completedSelectionMode by rememberSaveable { mutableStateOf(false) }
            var selectedCompleted by rememberSaveable(stateSaver = listSaver<Set<String>, String>(
                save = { if (it.size > MAX_SAVED_PARSE_ITEMS) emptyList() else it.toList() },
                restore = { it.toSet() },
            )) { mutableStateOf(homeState.completedSelection) }
            SideEffect { homeState.completedSelection = selectedCompleted }

            fun exitCompletedSelection() {
                completedSelectionMode = false
                selectedCompleted = emptySet()
            }

            LaunchedEffect(currentTab, completedRows, visibleCompleted, selectionReady) {
                if (currentTab != 2) completedSelectionMode = false
                if (!selectionReady) return@LaunchedEffect
                if (completedRows.isEmpty()) exitCompletedSelection()
                else if (selectedCompleted.isNotEmpty()) {
                    selectedCompleted = retainVisibleSelection(selectedCompleted, visibleCompleted)
                }
            }

            LaunchedEffect(account.state) {
                if (account.state == SessionState.Saved) {
                    delay(450L)
                    try { BiliApplication.api.api("https://api.bilibili.com/x/web-interface/nav") }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { }
                }
            }

            var importingX by rememberSaveable { mutableStateOf(false) }
            val cookiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) scope.launch {
                    try {
                        youtube.import(uri, importingX)
                        invalidateParseCache()
                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                        message = "会话已导入，可返回重试。"
                        messageIsError = false
                    } catch (e: Exception) {
                        message = if (e is BiliException) e.message.orEmpty() else "无法导入会话文件。"
                        messageIsError = true
                    }
                }
            }

            fun importCookieFile(isX: Boolean) {
                importingX = isX
                cookiePicker.launch(arrayOf("text/*", "application/octet-stream"))
            }

            val neteaseCookiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) scope.launch {
                    try {
                        val header = withContext(Dispatchers.IO) {
                            val text = contentResolver.openInputStream(uri)?.use(::readCookieText).orEmpty()
                            if (text.isBlank()) throw BiliException("会话文件内容为空。")
                            val value = if (text.contains('\t')) NeteaseCookies.fromNetscape(text) else NeteaseCookies.header(text)
                            if (!NeteaseCookies.hasAuth(value))
                                throw BiliException("没有找到 MUSIC_U，请确认导入的是网易云音乐 cookies.txt。", BiliErrorKind.NeteaseSession)
                            value
                        }
                        val info = BiliApplication.netease.validateAndSave(header)
                        invalidateParseCache()
                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                        message = "网易云音乐登录成功" + (info.username?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "") + "，可返回重试。"
                        messageIsError = false
                    } catch (e: Exception) {
                        message = if (e is BiliException) e.message.orEmpty() else "无法导入会话文件。"
                        messageIsError = true
                    }
                }
            }
            fun importNeteaseCookies() {
                neteaseCookiePicker.launch(arrayOf("text/*", "application/octet-stream"))
            }

            val localAudio = rememberAudioToolbox(toolboxState) {
                message = "音频标签已保存。"
                messageIsError = false
            }

            fun onAddedToDownloadQueue() {
                message = "已加入下载队列"
                messageIsError = false
                if (autoJumpQueueOnDownload) navigateToTab(1)
            }

            fun downloadCommand(action: suspend () -> Unit) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try { action() }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        failureKind = (e as? BiliException)?.kind?.name
                        messageIsError = true
                        message = if (e is BiliException) e.message.orEmpty() else "系统暂时无法开始下载，请保持应用可见后重试。"
                    }
                }
            }

            fun enqueueDownloads(homeBatch: HomeResultBatch? = null, build: () -> List<DownloadEntry>) = downloadCommand {
                // Freeze the selection and naming preferences before moving the work off the UI thread.
                val snapshot = androidx.compose.runtime.snapshots.Snapshot.takeSnapshot()
                val requests = try {
                    withContext(Dispatchers.IO) { snapshot.enter(build) }
                } finally { snapshot.dispose() }
                if (requests.isEmpty()) return@downloadCommand
                val result = DownloadActions.enqueue(this@MainActivity, requests)
                if (homeBatch?.acceptedKey(currentLinkBatch(), result) != null) downloadedCurrentBatch = true
                if (result.added > 0) onAddedToDownloadQueue()
                if (result.failed > 0) {
                    message = "有 ${result.failed} 个任务未能启动，请重试。"
                    messageIsError = true
                } else if (result.added == 0) {
                    message = "所选任务已在下载队列中。"
                    messageIsError = false
                }
            }

            fun retryTask(entry: DownloadEntry) {
                if (queueBatchInProgress) return
                if (entry.item.requiresMediaComponent && !components.state.value.ready) requestComponent("task", entry.id)
                else downloadCommand { DownloadActions.schedule(this@MainActivity, entry) }
            }

            fun redownloadCompleted(entry: DownloadEntry) {
                if (entry.item.requiresMediaComponent && !components.state.value.ready) {
                    requestComponent("redownload", entry.id)
                    return
                }
                downloadCommand {
                    val request = entry.copy(progress = 0f, uri = null, finalFileName = null,
                        outputFileName = entry.finalFileName ?: entry.outputFileName,
                        outputFileNameTemplate = entry.outputFileNameTemplate.takeIf { entry.finalFileName == null })
                    if (DownloadActions.schedule(this@MainActivity, request, expected = entry)) onAddedToDownloadQueue()
                }
            }

            fun applyQueueBatch(action: QueueBatchAction, ids: Set<String>? = null) {
                if (queueBatchInProgress) return
                val rows = BiliApplication.store.entries.value
                queueBatchInProgress = true
                scope.launch {
                    try {
                        val (targetIds, needsComponent) = withContext(Dispatchers.Default) {
                            val targets = action.targets(rows, ids)
                            val restarts = action == QueueBatchAction.Continue || action == QueueBatchAction.Retry
                            targets.mapTo(HashSet()) { it.id } to (restarts && targets.any { it.item.requiresMediaComponent })
                        }
                        if (targetIds.isEmpty()) return@launch
                        if (needsComponent && !components.state.value.ready) {
                            pendingComponent = Bundle().apply {
                                putString("operation", "queue_batch")
                                putString("action", action.name)
                                putStringArrayList("tasks", ArrayList(targetIds))
                            }
                            return@launch
                        }
                        val unscheduled = DownloadActions.applyBatch(this@MainActivity, action, targetIds)
                        if (unscheduled > 0) {
                            message = "有 $unscheduled 个任务未能启动，请重试。"
                            messageIsError = true
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        message = "批量操作未能完成，请重试。"
                        messageIsError = true
                    } finally {
                        queueBatchInProgress = false
                    }
                }
            }

            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            val login = rememberLauncherForActivityResult(LoginActivity.Contract()) { result ->
                if (result.outcome == LoginOutcome.Success) {
                    invalidateParseCache()
                    failureKind = null; sizeCache.clear(); audioCache.clear(); detailAttempt++
                }
                when (pendingPlatform) {
                    LoginPlatform.YouTube -> when (result.outcome) {
                        LoginOutcome.Success -> { message = "YouTube 登录成功，可返回重试。"; messageIsError = false }
                        LoginOutcome.Failed -> { message = result.message ?: "YouTube 登录失败，请重试。"; messageIsError = true }
                        LoginOutcome.Canceled -> Unit
                    }
                    LoginPlatform.X -> when (result.outcome) {
                        LoginOutcome.Success -> { message = "X 登录成功，可返回重试。"; messageIsError = false }
                        LoginOutcome.Failed -> { message = result.message ?: "X 登录失败，请重试。"; messageIsError = true }
                        LoginOutcome.Canceled -> Unit
                    }
                    LoginPlatform.Netease -> when (result.outcome) {
                        LoginOutcome.Success -> { message = "网易云音乐登录成功，可返回重试。"; messageIsError = false }
                        LoginOutcome.Failed -> { message = result.message ?: "网易云音乐登录失败，请重试。"; messageIsError = true }
                        LoginOutcome.Canceled -> Unit
                    }
                    LoginPlatform.Bilibili -> {
                        if (currentTab == 3 && result.outcome == LoginOutcome.Success) {
                            message = "B 站账号登录成功"
                            messageIsError = false
                        } else {
                            AuthRecovery.loginMessage(result, pendingTask != null)?.let {
                                message = it
                                messageIsError = result.outcome == LoginOutcome.Failed
                            }
                        }
                    }
                }
                pendingTask = null
            }

            fun launchLogin(platform: LoginPlatform = LoginPlatform.Bilibili, taskId: String? = null) {
                pendingPlatform = platform
                pendingTask = taskId
                login.launch(platform)
            }

            fun resetHomeResults() {
                resetQuickClose()
                prepareParseJob?.cancel()
                parseJob?.cancel()
                parseJob = null
                inFlightParseKey = null
                loading = false
                message = ""; messageIsError = false; failureKind = null; retryParse = false; detailRetry = false
                media = emptyList(); selected = emptySet(); pages = emptyList()
                parsedInput = null; activeParsedKey = null
                gifIds = emptySet(); customNamesMap = emptyMap(); preferredCap = null; trackIds = Bundle()
                audioCache.clear(); sizeCache.clear()
                searchSubmitted = false
                searchFinished = false
                searchCollections = emptyList()
                searchOffset = null
                expandedSearchCollection = null
            }

            fun switchSearchMode(active: Boolean) {
                if (searchMode == active) return
                resetHomeResults()
                if (active && pendingComponent?.getString("operation") in listOf("parse", "details"))
                    pendingComponent = null
                searchMode = active
            }

            LaunchedEffect(Unit) {
                val pending = homeState.pendingRestore ?: return@LaunchedEffect
                val restored = withContext(Dispatchers.Default) { HomeMediaCodec.decode(BiliApplication.gson, pending) }
                homeState.pendingRestore = null
                restoringMedia = false
                if (searchMode || loading || resultRevision != 0 || media.isNotEmpty() || incoming > 0) return@LaunchedEffect
                if (restored != null) {
                    homeState.encodedFor = restored
                    homeState.encoded = pending
                    media = restored
                } else {
                    resetQuickClose()
                    pages = emptyList()
                    selected = emptySet()
                    gifIds = emptySet()
                    customNamesMap = emptyMap()
                    trackIds = Bundle()
                    activeParsedKey = null
                }
            }

            LaunchedEffect(incoming) {
                if (incoming > 0) {
                    switchSearchMode(false)
                    navigateToTab(0)
                }
            }
            LaunchedEffect(clipboardIncoming) {
                if (clipboardIncoming > 0) switchSearchMode(false)
            }

            fun runHomeRequest(failureMessage: String, request: suspend CoroutineScope.() -> Unit) {
                parseJob?.cancel()
                loading = true
                message = ""; messageIsError = false; failureKind = null; detailRetry = false
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        request()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ensureActive()
                        if (searchMode && (e as? BiliException)?.kind == BiliErrorKind.NeteaseSession)
                            failureKind = BiliErrorKind.NeteaseSession.name
                        message = (e as? BiliException)?.message ?: failureMessage
                        messageIsError = true
                    } finally {
                        if (parseJob === coroutineContext[Job]) {
                            parseJob = null
                            loading = false
                        }
                    }
                }
                parseJob = job
                job.start()
            }

            fun showSearchSongs(songs: List<MediaItem>, append: Boolean = false) {
                media = ((if (append) media else emptyList()) + songs).distinctBy { it.id }
                selected = selected.intersect(media.mapTo(HashSet()) { it.id })
                mode = 2
                if (neteaseQuality == 0)
                    neteaseQuality = media.firstOrNull()?.let(NeteaseQuality::defaultCode) ?: 0
            }

            fun searchNetease(loadMore: Boolean = false) {
                val keyword = searchInput.trim()
                if (keyword.isEmpty()) return
                val offset = if (loadMore) searchOffset ?: return else 0
                if (loadMore && (loading || expandedSearchCollection != null)) return
                if (!loadMore) resetHomeResults()
                searchSubmitted = true
                val kind = searchKind
                runHomeRequest("搜索失败，请检查网络后重试。") {
                    val page = netease.search(keyword, kind, offset)
                    ensureActive()
                    if (kind == NeteaseSearchKind.Song) showSearchSongs(page.songs, append = loadMore)
                    else searchCollections = (searchCollections + page.collections).distinctBy { it.id }
                    searchOffset = page.nextOffset
                    searchFinished = true
                }
            }

            fun openSearchCollection(collection: NeteaseSearchCollection) {
                if (loading) return
                runHomeRequest("无法加载歌曲，请重试。") {
                    val catalog = netease.resolve(collection.url)
                    ensureActive()
                    if (expandedSearchCollection == null) s0.requestScrollToItem(0)
                    expandedSearchCollection = collection
                    showSearchSongs(catalog.items)
                }
            }

            fun backToSearchResults() {
                parseJob?.cancel()
                parseJob = null
                loading = false
                expandedSearchCollection = null
                showSearchSongs(emptyList())
                audioCache.clear()
                trackIds = Bundle()
                customNamesMap = emptyMap()
                message = ""; messageIsError = false; failureKind = null; detailRetry = false
            }

            fun closeHomeResults() {
                if (searchMode && expandedSearchCollection != null) {
                    backToSearchResults()
                    return
                }
                resetHomeResults()
                if (searchMode) searchInput = "" else input = ""
                if (pendingComponent?.getString("operation") in listOf("parse", "details")) pendingComponent = null
                scope.launch { s0.animateScrollToItem(0) }
            }

            fun startParse(request: HomeParseInput, preferAudio: Boolean, forceRefresh: Boolean) {
                val requestInput = request.text
                val links = request.links
                val requestKey = request.key
                if (loading && !forceRefresh && inFlightParseKey == requestKey) return

                suspend fun stillCurrent(): Boolean {
                    if (expand != request.expand) return false
                    val edited = input
                    if (edited == requestInput) return true
                    val key = withContext(Dispatchers.Default) { HomeParseInput(edited, request.expand).key }
                    return input == edited && expand == request.expand && key == requestKey
                }

                val nowMs = System.currentTimeMillis()
                val ttlMs = 10 * 60_000L
                val sameActive = activeParsedKey == requestKey && media.isNotEmpty()
                if (!forceRefresh && !retryParse && !detailRetry && links.isNotEmpty()) {
                    if (sameActive) {
                        parseJob?.cancel(); parseJob = null; inFlightParseKey = null; loading = false
                        if (preferAudio) mode = 2
                        if (selected.isEmpty()) {
                            val availableIds = media.filter { it.x?.available != false }.map { it.id }.toSet()
                            selected = parseCache[requestKey]?.defaultSelected?.intersect(availableIds)?.takeIf { it.isNotEmpty() }
                                ?: availableIds
                        }
                        parsedInput = requestInput
                        savedLastInput = requestInput
                        message = "当前链接已解析，如需重新拉取可点「刷新」"
                        messageIsError = false
                        return
                    }
                    val cached = parseCache[requestKey]
                    if (cached != null && nowMs - cached.cachedAtMs <= ttlMs && cached.sessionRevision == sessionRevision) {
                        resetQuickClose()
                        parseJob?.cancel(); parseJob = null; inFlightParseKey = null; loading = false
                        message = ""; messageIsError = false; failureKind = null; retryParse = false; detailRetry = false
                        gifIds = emptySet(); customNamesMap = emptyMap(); preferredCap = null
                        sizeCache.clear(); sizeCache.putAll(cached.variants)
                        audioCache.clear(); audioCache.putAll(cached.audio)
                        mode = if (preferAudio) 2 else if (cached.items.all { it.music }) 2 else if (cached.items.none { it.music }) 1 else 0
                        mp3 = false; bitrate = 320; trackIds = Bundle()
                        if (neteaseQuality == 0) {
                            neteaseQuality = cached.items.firstOrNull { it.netease != null }
                                ?.let { NeteaseQuality.defaultCode(it) } ?: 0
                        }
                        pages = cached.pages
                        media = cached.items
                        parsedInput = requestInput
                        activeParsedKey = requestKey
                        savedLastInput = requestInput
                        prefs.edit { putString("lastParsedInput", requestInput) }
                        selected = cached.defaultSelected
                        return
                    }
                }

                resetQuickClose()
                parseJob?.cancel()
                if (forceRefresh) {
                    parseCache.remove(requestKey)
                    BiliApplication.api.clearCaches()
                    youtube.clearCaches()
                    BiliApplication.netease.clearCaches()
                }
                val sameInput = activeParsedKey == requestKey
                val oldSelection = selected.takeIf { sameInput }
                val previousItems = media.filter { sameInput && it.playlistId != null }
                val previousPages = pages.takeIf { sameInput }.orEmpty()
                inFlightParseKey = requestKey
                loading = true
                val currentJob = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        if (request.needsComponent && !components.state.first { !it.checking }.ready) {
                            if (stillCurrent()) requestComponent("parse", preferAudio = preferAudio)
                            return@launch
                        }
                        message = ""; messageIsError = false; failureKind = null; retryParse = false
                        if (!sameInput) {
                            pages = emptyList(); media = emptyList(); selected = emptySet()
                            gifIds = emptySet(); customNamesMap = emptyMap(); preferredCap = null
                            sizeCache.clear(); audioCache.clear()
                        }
                        suspend fun resolveLink(url: String): YoutubeCatalog {
                            BridgeLink.parse(url)?.let { return youtube.resolve(it) }
                            return if (NeteaseLink.isAllowed(url)) {
                                val catalog = BiliApplication.netease.resolve(url)
                                YoutubeCatalog(catalog.items, catalog.target, variants = catalog.variants, audio = catalog.audio)
                            } else if (XLink.short(url) || XLink.parse(url) != null) youtube.xPost(XLink.parse(url) ?: XLink.expand(url))
                            else YoutubeLink.parse(url)?.let { link ->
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
                        val partial = requestInput == importedParseInput
                        val results = withContext(Dispatchers.Default) {
                            links.mapMetadata { url ->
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
                        if (!forceRefresh && input.isNotBlank() && !stillCurrent()) return@launch
                        if (resolved.isEmpty() && catalogs.none { it.more != null }) throw BiliException("没有找到可下载的内容。")
                        if (forceRefresh || !sameInput) {
                            sizeCache.clear(); audioCache.clear()
                        }
                        catalogs.forEach { catalog ->
                            catalog.target?.let { id ->
                                catalog.variants?.let { sizeCache[id] = it }
                                catalog.audio?.let { audioCache[id] = it }
                            }
                        }
                        if (!sameInput) {
                            mode = if (resolved.isNotEmpty() && resolved.all { it.music }) 2 else if (resolved.none { it.music }) 1 else 0
                            mp3 = false; bitrate = 320; trackIds = Bundle()
                        }
                        if (preferAudio) mode = 2
                        if (neteaseQuality == 0) {
                            neteaseQuality = resolved.firstOrNull { it.netease != null }
                                ?.let { NeteaseQuality.defaultCode(it) } ?: 0
                        }
                        val resolvedPages = catalogs.mapNotNull { it.more }.distinct()
                        val defaultSelected = catalogs.flatMap { it.defaults }.toSet()
                        pages = resolvedPages
                        media = resolved
                        parsedInput = requestInput
                        activeParsedKey = requestKey
                        savedLastInput = requestInput
                        prefs.edit { putString("lastParsedInput", requestInput) }
                        val availableIds = resolved.filter { it.x?.available != false }.map { it.id }.toSet()
                        selected = oldSelection?.takeIf { it.isNotEmpty() }?.intersect(availableIds)?.takeIf { it.isNotEmpty() }
                            ?: defaultSelected
                        val failureCount = results.size - catalogs.size
                        if (failureCount == 0) {
                            parseCache[requestKey] = ParsedCacheEntry(
                                items = resolved,
                                defaultSelected = defaultSelected,
                                pages = resolvedPages,
                                variants = sizeCache.toMap(),
                                audio = audioCache.toMap(),
                                cachedAtMs = System.currentTimeMillis(),
                                sessionRevision = sessionRevision,
                            )
                        } else {
                            message = "已解析 ${catalogs.size} 条链接，$failureCount 条解析失败。"
                            messageIsError = true
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (!forceRefresh && input.isNotBlank() && !stillCurrent()) return@launch
                        failureKind = (e as? BiliException)?.kind?.name
                        if (!components.state.value.ready && failureKind in listOf("YoutubeComponent", "XComponent")) {
                            requestComponent("parse", preferAudio = preferAudio)
                        } else {
                            retryParse = true
                            messageIsError = true
                            message = if (e is BiliException) e.message.orEmpty() else "解析失败，请检查网络后重试。"
                        }
                    } finally {
                        if (parseJob === coroutineContext[Job]) {
                            parseJob = null
                            inFlightParseKey = null
                            loading = false
                        }
                    }
                }
                parseJob = currentJob
                currentJob.start()
            }

            fun parseLinks(preferAudio: Boolean = false, forceRefresh: Boolean = false) {
                switchSearchMode(false)
                val before = input
                val text = if (forceRefresh && before.isBlank()) (parsedInput ?: savedLastInput).orEmpty() else before
                val expandPlaylist = expand
                prepareParseJob?.cancel()
                prepareParseJob = scope.launch {
                    val request = withContext(Dispatchers.Default) { HomeParseInput(text, expandPlaylist) }
                    if (!searchMode && input == before && expand == expandPlaylist) startParse(request, preferAudio, forceRefresh)
                }
            }

            fun parseImportedBatch(links: List<String>) {
                if (links.isEmpty()) return
                remainingImportedLinks = links.drop(LINKS_PER_IMPORT_BATCH)
                switchSearchMode(false)
                input = links.take(LINKS_PER_IMPORT_BATCH).joinToString("\n")
                importedParseInput = input
                navigateToTab(0)
                scope.launch { s0.scrollToItem(0) }
                parseLinks(forceRefresh = true)
            }

            fun createPortableSettings(): PortableSettings {
                val downloadSettings = BiliApplication.engine.performanceSettings.value
                return PortableSettings(
                    theme = theme,
                    accentColor = accent,
                    listDensity = listDensity,
                    fileNameTemplate = namingTemplate,
                    network = BiliApplication.networkSettings.current,
                    expandRelatedItems = expand,
                    autoCollectionDirectory = autoCollectionDirectory,
                    xSortByType = !xGrouped,
                    saveNeteaseLyrics = saveNeteaseLyrics,
                    embedNeteaseLyrics = embedNeteaseLyrics,
                    downloadVideoSubtitles = downloadVideoSubtitles,
                    biliDanmaku = biliDanmakuFormat,
                    concurrentDownloads = downloadSettings.concurrentDownloads,
                    taskSpeedLimitKbPerSecond = downloadSettings.taskSpeedLimitKbPerSecond,
                    ui = PortableUiSettings(
                        autoJumpToQueueOnDownload = autoJumpQueueOnDownload,
                        autoJumpToCompletedOnFinish = autoJumpCompletedOnFinish,
                        showSettingDescriptions = showSettingsDescriptions,
                        showHomeQuickFab = quickFabEnabled,
                    ),
                )
            }

            fun saveNetworkSettings(settings: NetworkSettings) {
                BiliApplication.networkSettings.save(settings)
                BiliApplication.netease.clearNetworkCache()
                invalidateParseCache()
                sizeCache.clear(); audioCache.clear(); detailAttempt++
            }

            fun applyPortableSettings(settings: PortableSettings) {
                prefs.edit {
                    putString("theme", settings.theme)
                    putString("accent", settings.accentColor)
                    putString("listDensity", settings.listDensity)
                    putString("filenameTemplate", settings.fileNameTemplate)
                    putBoolean("expandRelated", settings.expandRelatedItems)
                    putBoolean("xGrouped", !settings.xSortByType)
                    putBoolean(FileNaming.AUTO_COLLECTION_DIRECTORY_KEY, settings.autoCollectionDirectory)
                    putBoolean(DownloadExtraPreferences.SAVE_NETEASE_LYRICS, settings.saveNeteaseLyrics)
                    putBoolean(DownloadExtraPreferences.EMBED_NETEASE_LYRICS, settings.embedNeteaseLyrics)
                    putBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, settings.downloadVideoSubtitles)
                    putString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, settings.biliDanmaku.setting)
                    settings.ui?.let { ui ->
                        putBoolean("autoJumpQueueOnDownload", ui.autoJumpToQueueOnDownload)
                        putBoolean("autoJumpCompletedOnFinish", ui.autoJumpToCompletedOnFinish)
                        putBoolean("showSettingsDescriptions", ui.showSettingDescriptions)
                        putBoolean("quickFabEnabled", ui.showHomeQuickFab)
                    }
                }
                theme = settings.theme
                accent = settings.accentColor
                listDensity = settings.listDensity
                namingTemplate = settings.fileNameTemplate
                namingDraft = namingTemplate
                expand = settings.expandRelatedItems
                xGrouped = !settings.xSortByType
                autoCollectionDirectory = settings.autoCollectionDirectory
                saveNeteaseLyrics = settings.saveNeteaseLyrics
                embedNeteaseLyrics = settings.embedNeteaseLyrics
                downloadVideoSubtitles = settings.downloadVideoSubtitles
                biliDanmakuFormat = settings.biliDanmaku
                settings.ui?.let { ui ->
                    autoJumpQueueOnDownload = ui.autoJumpToQueueOnDownload
                    autoJumpCompletedOnFinish = ui.autoJumpToCompletedOnFinish
                    showSettingsDescriptions = ui.showSettingDescriptions
                    quickFabEnabled = ui.showHomeQuickFab
                }
                BiliApplication.engine.configureDownloads {
                    it.copy(
                        concurrentDownloads = settings.concurrentDownloads,
                        taskSpeedLimitKbPerSecond = settings.taskSpeedLimitKbPerSecond,
                    )
                }
                saveNetworkSettings(settings.network)
            }

            fun transferFile(failure: String, action: suspend () -> Unit) {
                if (importingFile) return
                importingFile = true
                failureKind = null
                scope.launch {
                    try {
                        action()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalArgumentException) {
                        message = e.message ?: failure
                        messageIsError = true
                    } catch (_: IOException) {
                        message = failure
                        messageIsError = true
                    } catch (_: SecurityException) {
                        message = failure
                        messageIsError = true
                    } finally {
                        importingFile = false
                    }
                }
            }

            val linkFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) transferFile("无法读取链接文件。") {
                    val links = withContext(Dispatchers.IO) {
                        (contentResolver.openInputStream(uri) ?: throw IOException()).use(PortableBackup::readText)
                    }
                    if (links.isEmpty()) {
                        message = "文件中没有可解析的链接。"
                        messageIsError = true
                    } else parseImportedBatch(links)
                }
            }
            val importBackupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) transferFile("无法读取配置与清单文件。") {
                    backupToImport = withContext(Dispatchers.IO) {
                        (contentResolver.openInputStream(uri) ?: throw IOException()).use(PortableBackup::read)
                    }
                }
            }
            val exportBackupPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                if (uri != null) transferFile("无法保存配置与清单。") {
                    val settings = createPortableSettings()
                    val version = backupExportVersion
                    withContext(Dispatchers.IO) {
                        val backup = PortableBackup.create(settings, BiliApplication.store.snapshot())
                        (contentResolver.openOutputStream(uri, "wt") ?: throw IOException()).use {
                            PortableBackup.write(it, backup, schemaVersion = version)
                        }
                    }
                    message = "已导出配置与清单。"
                    messageIsError = false
                }
            }

            backupToImport?.let { backup ->
                PortableImportDialog(
                    pendingCount = backup.pending.size,
                    completedCount = backup.completed.size,
                    network = backup.settings.network,
                    currentNetwork = BiliApplication.networkSettings.current,
                    onDismiss = { backupToImport = null },
                    onImport = { parse, includeCompleted ->
                        backupToImport = null
                        applyPortableSettings(backup.settings)
                        val links = if (includeCompleted) (backup.pending + backup.completed).distinct() else backup.pending
                        if (parse && links.isNotEmpty()) {
                            parseImportedBatch(links)
                        } else {
                            message = "已导入配置。"
                            messageIsError = false
                        }
                    },
                )
            }

            LaunchedEffect(componentState.ready, pendingComponent, restoringMedia, loadedCompleted != null) {
                val pending = pendingComponent ?: return@LaunchedEffect
                if (!componentState.ready) return@LaunchedEffect
                if (pending.getString("operation") == "details" && restoringMedia) return@LaunchedEffect
                if (pending.getString("operation") == "queue_batch" && loadedCompleted == null) return@LaunchedEffect
                val pendingEntry = pending.getString("task")?.let { id ->
                    withContext(Dispatchers.IO) { BiliApplication.store.get(id) }
                }
                if (pending !== pendingComponent) return@LaunchedEffect
                pendingComponent = null
                when (pending.getString("operation")) {
                    "task" -> pendingEntry
                        ?.takeIf { it.state == "Failed" || it.state == "Paused" }?.let(::retryTask)
                    "redownload" -> pendingEntry?.takeIf { it.state == "Completed" }?.let(::redownloadCompleted)
                    "queue_batch" -> {
                        val action = QueueBatchAction.entries.firstOrNull { it.name == pending.getString("action") }
                        val ids = pending.getStringArrayList("tasks")?.toSet()
                        if (action != null && !ids.isNullOrEmpty()) applyQueueBatch(action, ids)
                    }
                    "parse" -> if (input == pending.getString("input")) parseLinks(pending.getBoolean("audio"))
                    "details" -> if (parsedInput == pending.getString("input") && media.isNotEmpty()) {
                        failureKind = null; message = ""; messageIsError = false; detailAttempt++
                    }
                }
            }

            val componentDialogRequest = exitingComponentDialog?.first ?: pendingComponent
            val componentDialogState = exitingComponentDialog?.second
                ?: componentState.takeUnless { it.ready || it.checking }
            if (componentDialogRequest != null && componentDialogState != null) {
                key(componentDialogRequest) {
                    MediaComponentDialog(
                        componentDialogState,
                        components.downloadBytes,
                        onInstall = { components.startInstall() },
                        onDismissStarted = {
                            exitingComponentDialog = componentDialogRequest to componentDialogState
                            if (pendingComponent === componentDialogRequest) pendingComponent = null
                            if (components.state.value.downloading) components.cancelInstall()
                        },
                        onDismiss = {
                            if (pendingComponent === componentDialogRequest) {
                                pendingComponent = null
                                if (components.state.value.downloading) components.cancelInstall()
                            }
                            exitingComponentDialog = null
                        },
                    )
                }
            }

            val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
                if (uri != null) {
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        directory = uri.toString()
                        prefs.edit { putString("directory", directory) }
                    } catch (_: SecurityException) {
                        message = "无法保留此目录的读写权限，请选择其他目录。"
                        messageIsError = true
                    }
                }
            }

            LaunchedEffect(Unit) {
                if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                // Stagger background composition of remaining tabs only when the active list is idle
                for (idx in 0..3) {
                    if (mountedTabs[idx] != true) {
                        delay(350L)
                        snapshotFlow { !listStates[currentTab].isScrollInProgress }.first { it }
                        mountedTabs[idx] = true
                    }
                }
            }
            LaunchedEffect(componentState.ready) {
                if (componentState.ready) {
                    delay(500L)
                    youtube.warmUp()
                }
            }
            LaunchedEffect(media, selected, loading, detailAttempt, mode, parsedInput) {
                if (loading || retryParse || media.isEmpty()) return@LaunchedEffect
                val requested = media.filter { it.id in selected }.mapNotNull { item ->
                    when {
                        item.netease != null -> null // NetEase source tracks are derived locally from the song.
                        audioMode(item) && item.id !in audioCache -> item to true
                        videoMode(item) && item.id !in sizeCache -> item to false
                        else -> null
                    }
                }
                detailRetry = false
                if (requested.isEmpty()) return@LaunchedEffect
                sizeLoading = true
                try {
                    val failures = requested.mapMetadata { (item, audio) ->
                        try {
                            if (audio) {
                                val tracks = youtube.audio(item)
                                if (tracks.isEmpty()) throw BiliException("当前没有可用音轨。")
                                audioCache[item.id] = tracks
                            } else {
                                sizeCache[item.id] = youtube.variants(item)
                            }
                            null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            item to e
                        }
                    }
                    failures.filterNotNull().firstOrNull()?.let { (item, e) ->
                        detailRetry = true
                        failureKind = (e as? BiliException)?.kind?.name
                        messageIsError = true
                        message = item.title + "：" + (if (e is BiliException) e.message.orEmpty() else "无法获取格式，请重试。")
                    }
                    syncActiveCacheSnapshot()
                } finally {
                    sizeLoading = false
                }
            }

            if (confirmClearCompleted && loadedCompleted != null) {
                val recordIds = remember(completedRows) { completedRows.mapTo(HashSet()) { it.id } }
                var reviewedIds by remember { mutableStateOf<Set<String>?>(null) }
                val clearStep = updateTransition(reviewedIds?.takeIf { it == recordIds }, label = "clearCompletedStep")
                val isFinalStep = clearStep.targetState != null
                SaltDialog(
                    onDismissRequest = { confirmClearCompleted = false },
                    title = { Text("清空全部记录") },
                    text = {
                        clearStep.AnimatedContent { reviewed ->
                            if (reviewed == null) {
                                Text("将清空全部 ${recordIds.size} 条已完成记录，已下载的本地文件会保留。")
                            } else {
                                Text(
                                    "再次确认：清空后无法恢复全部已完成记录，确定继续吗？",
                                    color = saltColors().error,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            enabled = recordIds.isNotEmpty() && clearStep.currentState == clearStep.targetState,
                            onClick = {
                                if (clearStep.currentState != clearStep.targetState) return@SaltTextButton
                                if (isFinalStep) {
                                    val confirmed = reviewedIds?.takeIf { it == recordIds } ?: return@SaltTextButton
                                    val latestIds = QueueBatchAction.ClearCompleted.targets(BiliApplication.store.entries.value)
                                        .mapTo(HashSet()) { it.id }
                                    if (confirmed != latestIds) {
                                        reviewedIds = null
                                        return@SaltTextButton
                                    }
                                    dismissWithAnimation {
                                        confirmClearCompleted = false
                                        applyQueueBatch(QueueBatchAction.ClearCompleted, confirmed)
                                    }
                                } else {
                                    reviewedIds = recordIds.takeIf { it.isNotEmpty() }
                                }
                            },
                        ) {
                            if (isFinalStep) Text("确认全部清空", color = saltColors().error)
                            else Text("继续清空")
                        }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { confirmClearCompleted = false } }) { Text("取消") }
                        if (isFinalStep) SaltTextButton(onClick = { reviewedIds = null }) { Text("返回") }
                    },
                )
            }

            if (removeIds.isNotEmpty() && loadedCompleted != null) {
                data class RemovalReview(val completedIds: Set<String>, val localFiles: Map<String, String>)

                val targetIds = removeIds
                val completedTargets = remember(targetIds, completedRows) {
                    completedRows.filter { it.id in targetIds }
                }
                fun deletableFiles(entries: List<DownloadEntry>): Map<String, String> = if (removeRecordOnly) emptyMap() else buildMap {
                    for (entry in entries) {
                        val uri = entry.uri ?: continue
                        if (uri.isNotBlank() && completedFileStates[uri] != CompletedFileState.Missing) put(entry.id, uri)
                    }
                }
                val deletableTargets = deletableFiles(completedTargets)
                val filesToDelete = if (deleteLocalFiles) deletableTargets else emptyMap()
                val requiresReview = completedRows.isNotEmpty() && completedTargets.size == completedRows.size
                val completedTargetIds = remember(completedTargets) { completedTargets.mapTo(HashSet()) { it.id } }
                val review = if (requiresReview) RemovalReview(completedTargetIds, filesToDelete) else null
                var reviewedRemoval by remember(targetIds) { mutableStateOf<RemovalReview?>(null) }
                val removalStep = updateTransition(reviewedRemoval?.takeIf { it == review }, label = "removeCompletedStep")
                val isFinalStep = removalStep.targetState != null
                fun changeDeleteLocalFiles(checked: Boolean) {
                    if (review == null || reviewedRemoval != review) deleteLocalFiles = checked
                }
                SaltDialog(
                    onDismissRequest = { removeIds = emptySet() },
                    title = { Text(if (targetIds.size > 1) "移除 ${targetIds.size} 条记录？" else "移除任务记录？") },
                    text = {
                        removalStep.AnimatedContent { confirmed ->
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (confirmed != null) {
                                    Text("即将移除全部 ${confirmed.completedIds.size} 条已完成记录，无法恢复。")
                                    if (confirmed.localFiles.isNotEmpty()) {
                                        val fileCount = confirmed.localFiles.values.toSet().size
                                        Text(
                                            "且将永久删除 $fileCount 个本地文件，无法恢复！",
                                            color = saltColors().error,
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                    }
                                } else {
                                    Text(
                                        if (completedTargets.isNotEmpty()) "将移除选中的下载记录。"
                                        else "进行中的下载会停止，并清理临时缓存。已下载的文件会保留。",
                                    )
                                    if (deletableTargets.isNotEmpty()) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { changeDeleteLocalFiles(!deleteLocalFiles) }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            SaltCheckbox(checked = deleteLocalFiles, onCheckedChange = ::changeDeleteLocalFiles)
                                            val fileCount = deletableTargets.values.toSet().size
                                            Text(if (fileCount > 1) "同时删除已下载的本地文件（$fileCount 个）" else "同时删除已下载的本地文件")
                                        }
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            enabled = removalStep.currentState == removalStep.targetState,
                            onClick = {
                                if (removalStep.currentState != removalStep.targetState) return@SaltTextButton
                                val currentEntries = BiliApplication.store.entries.value
                                val latestCompleted = QueueBatchAction.ClearCompleted.targets(currentEntries)
                                val latestTargets = latestCompleted.filter { it.id in targetIds }
                                val latestRequiresReview = latestCompleted.isNotEmpty() && latestTargets.size == latestCompleted.size
                                val latestFiles = if (deleteLocalFiles) deletableFiles(latestTargets) else emptyMap()
                                if (requiresReview != latestRequiresReview || latestFiles != filesToDelete ||
                                    latestTargets.mapTo(HashSet()) { it.id } != completedTargetIds
                                ) {
                                    reviewedRemoval = null
                                    return@SaltTextButton
                                }
                                if (review != null && !isFinalStep) {
                                    reviewedRemoval = review
                                    return@SaltTextButton
                                }
                                if (isFinalStep && (review == null || reviewedRemoval != review)) return@SaltTextButton
                                dismissWithAnimation {
                                    removeIds = emptySet()
                                    scope.launch {
                                        try {
                                            val (changed, failedDeletes) = withContext(Dispatchers.IO) {
                                                var changed = 0
                                                var missed = 0
                                                val targets = currentEntries.filter { it.id in targetIds }
                                                val lastForUri = targets.associateBy { it.uri }
                                                for (entry in targets) {
                                                    val uri = filesToDelete[entry.id]?.takeIf { lastForUri[it]?.id == entry.id }
                                                    when (DownloadActions.remove(this@MainActivity, entry, uri)) {
                                                        DownloadActions.Removal.Changed -> changed++
                                                        DownloadActions.Removal.FileRetained -> missed++
                                                        DownloadActions.Removal.Removed -> Unit
                                                    }
                                                }
                                                changed to missed
                                            }
                                            if (targetIds.size > 1 || completedSelectionMode) {
                                                selectedCompleted = selectedCompleted - targetIds
                                                if (selectedCompleted.isEmpty()) completedSelectionMode = false
                                            }
                                            if (changed > 0 || failedDeletes > 0) {
                                                message = buildString {
                                                    if (changed > 0) append("有 $changed 个任务状态已变化，已跳过。")
                                                    if (failedDeletes > 0) append("有 $failedDeletes 个本地文件未能删除或已不存在。")
                                                }
                                                messageIsError = true
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            message = "移除失败，请重试。"
                                            messageIsError = true
                                        }
                                    }
                                }
                            },
                        ) {
                            when {
                                isFinalStep -> Text("确认删除", color = saltColors().error)
                                requiresReview -> Text("继续")
                                else -> Text("移除")
                            }
                        }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { removeIds = emptySet() } }) { Text("取消") }
                        if (isFinalStep) SaltTextButton(onClick = { reviewedRemoval = null }) { Text("返回") }
                    },
                )
            }

            renameId?.takeUnless { restoringMedia }?.let { id ->
                val targetItem = media.firstOrNull { it.id == id }
                if (targetItem == null) {
                    LaunchedEffect(id) { renameId = null }
                } else {
                    val targetExt = ext(targetItem)
                    fun finish(custom: String?) {
                        val updated = customNamesMap.toMutableMap()
                        if (custom == null) updated.remove(id)
                        else updated[id] = FileNaming.normalize(custom, targetExt).substringBeforeLast('.')
                        customNamesMap = updated
                        renameId = null
                    }
                    SaltDialog(
                        onDismissRequest = { renameId = null },
                        title = { Text("修改文件名") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                SaltTextField(
                                    value = renameText,
                                    onValueChange = { renameText = it },
                                    label = "文件名（自动添加 $targetExt）",
                                    placeholder = "输入文件名",
                                )
                                Text(
                                    text = "实际文件名：" + FileNaming.normalize(renameText, targetExt),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        confirmButton = {
                            SaltTextButton(onClick = {
                                val customName = renameText
                                dismissWithAnimation { finish(customName) }
                            }) { Text("保存") }
                        },
                        dismissButton = {
                            SaltTextButton(onClick = { dismissWithAnimation { finish(null) } }) { Text("恢复默认") }
                            SaltTextButton(onClick = { dismissWithAnimation { renameId = null } }) { Text("取消") }
                        },
                    )
                }
            }

            val redownloadTarget = remember(redownloadId, completedRows) {
                redownloadId?.let { id -> completedRows.firstOrNull { it.id == id } }
            }
            LaunchedEffect(redownloadId, loadedCompleted) {
                if (loadedCompleted != null && redownloadTarget == null) redownloadId = null
            }
            RedownloadSheetHost(
                targetEntry = redownloadTarget,
                onDismiss = { redownloadId = null },
                onLoadVariants = { item ->
                    if (item.netease != null) {
                        NeteaseQuality.variants(item)
                    } else {
                        if (item.usesBridge) {
                            if (!components.state.value.ready) throw BiliException("请先在设置中下载媒体解析组件。", BiliErrorKind.YoutubeComponent)
                        }
                        youtube.variants(item)
                    }
                },
                onLoadAudio = { item ->
                    if (item.netease != null) {
                        BiliApplication.netease.audio(item)
                    } else {
                        if (item.usesBridge) {
                            if (!components.state.value.ready) throw BiliException("请先在设置中下载媒体解析组件。", BiliErrorKind.YoutubeComponent)
                        }
                        youtube.audio(item)
                    }
                },
                onOpenInParse = { targetEntry, preferAudio ->
                    input = targetEntry.item.externalSourceUrl ?: targetEntry.item.canonicalUrl()
                    navigateToTab(0)
                    parseLinks(preferAudio = preferAudio)
                },
                onEnqueue = { item, cap, formatId, audio, extension ->
                    enqueueDownloads {
                        listOf(DownloadEntry(
                            id = UUID.randomUUID().toString(), item = item, quality = cap, formatId = formatId,
                            outputFileName = FileNaming.render(item, namingTemplate, extension = extension, quality = cap, audio = audio),
                            outputFileNameTemplate = namingTemplate.takeIf { item.netease != null },
                            audioOutput = audio,
                            xDestination = item.x?.let { XDestination(xGrouped, directory) },
                        ))
                    }
                },
            )

            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.background,
            ) {
                val canvasBackground = MaterialTheme.colorScheme.background
                val contentBackdropLayer = rememberGraphicsLayer()
                var contentCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                val bottomBarMode = when {
                    completedSelectionMode && currentTab == 2 -> "Batch"
                    currentTab == 3 && settingsSubPage != "Overview" -> "Hidden"
                    else -> "Nav"
                }
                var barHeightPx by remember { mutableIntStateOf(0) }
                val recordBackdrop = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && navRealtimeBlur && bottomBarMode != "Hidden"
                val latestTab by rememberUpdatedState(currentTab)
                val latestMediaSize by rememberUpdatedState(media.size)
                val latestEntriesSize by rememberUpdatedState(entriesSize)
                val latestQueueFilter by rememberUpdatedState(when (currentTab) {
                    1 -> queueQuery to queueFilter
                    2 -> completedQuery to completedFilter
                    else -> null
                })
                val latestFileFilterStates by rememberUpdatedState(fileFilterStates)
                val latestSettingsSubPage by rememberUpdatedState(settingsSubPage)
                val latestRecordBackdrop by rememberUpdatedState(recordBackdrop)
                val observeBackdrop = remember(listStates, pageTransition) {
                    {
                        val activeListState = listStates[latestTab]
                        activeListState.firstVisibleItemIndex
                        activeListState.firstVisibleItemScrollOffset
                        pageTransition.value
                        CoverBackdropSignal.version
                        latestMediaSize
                        latestEntriesSize
                        latestQueueFilter
                        latestFileFilterStates
                        latestSettingsSubPage
                        Unit
                    }
                }
                Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(
                    WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)
                )) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .onGloballyPositioned { contentCoords = it }
                            .drawWithContent {
                                if (latestRecordBackdrop) {
                                    latestTab
                                    latestMediaSize
                                    latestEntriesSize
                                    latestQueueFilter
                                    latestFileFilterStates
                                    latestSettingsSubPage
                                    CoverBackdropSignal.version
                                    contentBackdropLayer.record {
                                        drawRect(canvasBackground)
                                        this@drawWithContent.drawContent()
                                    }
                                    drawLayer(contentBackdropLayer)
                                } else {
                                    drawContent()
                                }
                            }
                            .statusBarsPadding(),
                    ) {
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            fun smoothStep(x: Float): Float {
                                val t = x.coerceIn(0f, 1f)
                                return t * t * (3f - 2f * t)
                            }
                            for (activeTab in 0..3) {
                                key(activeTab) {
                                    val isActive = activeTab == currentTab
                                    val isLeaving = activeTab == previousTab && activeTab != currentTab
                                    val isMounted = mountedTabs[activeTab] == true || isActive || isLeaving
                                    if (isMounted) {
                                        Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .zIndex(if (isActive) 1f else 0f)
                                            .drawWithContent {
                                                if (isActive || (isLeaving && transitionRunning)) {
                                                    drawContent()
                                                }
                                            }
                                            .graphicsLayer {
                                                val p = pageTransition.value
                                                val pClamped = p.coerceIn(0f, 1f)
                                                val dir = if (currentTab >= previousTab) 1f else -1f
                                                when (pageAnimStyle) {
                                                    "Parallax" -> {
                                                        val inShift = size.width * 0.38f * pageAnimIntensity
                                                        val outShift = size.width * 0.14f * pageAnimIntensity
                                                        when {
                                                            isActive -> {
                                                                alpha = smoothStep(p / 0.35f)
                                                                translationX = dir * inShift * (1f - p)
                                                                scaleX = 1f
                                                                scaleY = 1f
                                                            }
                                                            isLeaving -> {
                                                                alpha = 1f - smoothStep(p / 0.85f) * 0.85f
                                                                translationX = -dir * outShift * pClamped
                                                                val s = 1f - 0.035f * pageAnimIntensity * pClamped
                                                                scaleX = s
                                                                scaleY = s
                                                            }
                                                            else -> {
                                                                alpha = 0f
                                                            }
                                                        }
                                                    }
                                                    "BreathFade" -> {
                                                        val depth = 0.032f * pageAnimIntensity
                                                        when {
                                                            isActive -> {
                                                                alpha = smoothStep((p - 0.10f) / 0.82f)
                                                                translationX = 0f
                                                                val s = 1f - depth * (1f - p)
                                                                scaleX = s
                                                                scaleY = s
                                                            }
                                                            isLeaving -> {
                                                                alpha = 1f - smoothStep(p / 0.55f)
                                                                translationX = 0f
                                                                val s = 1f - depth * pClamped
                                                                scaleX = s
                                                                scaleY = s
                                                            }
                                                            else -> {
                                                                alpha = 0f
                                                            }
                                                        }
                                                    }
                                                    else -> {
                                                        // SharedAxis (default): Material 3 Shared Axis X spring transition
                                                        val shift = size.width * 0.20f * pageAnimIntensity
                                                        when {
                                                            isActive -> {
                                                                alpha = smoothStep((p - 0.12f) / 0.78f)
                                                                translationX = dir * shift * (1f - p)
                                                                val s = 1f - 0.025f * pageAnimIntensity * (1f - p)
                                                                scaleX = s
                                                                scaleY = s
                                                            }
                                                            isLeaving -> {
                                                                alpha = 1f - smoothStep(p / 0.55f)
                                                                translationX = -dir * shift * pClamped
                                                                val s = 1f - 0.030f * pageAnimIntensity * pClamped
                                                                scaleX = s
                                                                scaleY = s
                                                            }
                                                            else -> {
                                                                alpha = 0f
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            .then(
                                                if (pageAnimStyle == "Parallax") {
                                                    Modifier.background(MaterialTheme.colorScheme.background)
                                                } else {
                                                    Modifier
                                                },
                                            ),
                                    ) {
                                        when (activeTab) {
                                0 -> MainTabPage(barHeightPx) {
                                    val chosen = remember(media, selected) { media.filter { it.id in selected } }
                                    val neteaseReference = chosen.firstOrNull { it.netease != null }
                                        ?: media.firstOrNull { it.netease != null }
                                    val neteaseOptions = remember(neteaseReference) {
                                        neteaseReference?.let(NeteaseQuality::variants).orEmpty()
                                    }
                                    val canDownload = chosen.isNotEmpty() &&
                                        chosen.all {
                                            when {
                                                it.netease != null -> true
                                                audioMode(it) -> output(it) != null
                                                else -> !videoMode(it) || sizes[it.id] != null
                                            }
                                        } &&
                                        !sizeLoading && !loading && !retryParse
                                    val effectiveCachedInput = parsedInput ?: savedLastInput
                                    HomeScreen(
                                        isActive = isActive,
                                        listState = listStates[0],
                                        input = if (searchMode) searchInput else input,
                                        parsedInput = parsedInput,
                                        quickFabEnabled = quickFabEnabled,
                                        quickFabPosition = quickFabPosition,
                                        showQuickClose = !searchMode && media.isNotEmpty() && activeParsedKey != null &&
                                            downloadedCurrentBatch,
                                        onInputChange = { text ->
                                            if (searchMode) {
                                                if (searchInput != text && searchSubmitted) resetHomeResults()
                                                searchInput = text
                                            } else input = text
                                        },
                                        search = HomeSearchContent(
                                            active = searchMode,
                                            kind = searchKind,
                                            collections = searchCollections,
                                            expandedTitle = expandedSearchCollection?.let {
                                                if (searchKind == NeteaseSearchKind.Artist) "${it.title} · 热门歌曲" else it.title
                                            },
                                            noResults = searchFinished && searchOffset == null && searchCollections.isEmpty() && media.isEmpty(),
                                        ),
                                        onToggleSearch = ::switchSearchMode,
                                        onSelectSearchKind = { kind ->
                                            if (kind != searchKind) {
                                                searchKind = kind
                                                if (searchSubmitted) searchNetease()
                                            }
                                        },
                                        onOpenSearchCollection = ::openSearchCollection,
                                        onBackToSearchResults = ::backToSearchResults,
                                        loading = loading,
                                        media = media,
                                        selected = selected,
                                        mode = mode,
                                        onModeChange = { mode = it },
                                        mp3 = mp3,
                                        onMp3Change = { mp3 = it },
                                        bitrate = bitrate,
                                        onBitrateChange = { bitrate = it },
                                        variants = variants,
                                        sizeLimit = sizeLimit,
                                        onQualityCapSelect = { preferredCap = it },
                                        neteaseQualityOptions = neteaseOptions,
                                        neteaseQuality = neteaseReference?.let(::neteaseCode) ?: neteaseQuality,
                                        neteaseLoggedIn = neteaseAccount.loggedIn,
                                        onNeteaseQualitySelect = { code ->
                                            neteaseQuality = code
                                        },
                                        localAudio = localAudio,
                                        sizes = sizes,
                                        sizeLoading = sizeLoading,
                                        gifIds = gifIds,
                                        onToggleGif = { id, isGif -> gifIds = if (isGif) gifIds + id else gifIds - id },
                                        audioCache = audioCache,
                                        trackIds = trackIds,
                                        onSelectTrack = { id, trackId ->
                                            trackIds = Bundle(trackIds).apply {
                                                if (trackId == null) remove(id) else putString(id, trackId)
                                            }
                                        },
                                        audioMode = ::audioMode,
                                        videoMode = ::videoMode,
                                        outputFor = ::output,
                                        extFor = ::ext,
                                        namingTemplate = namingTemplate,
                                        namingQualityFor = ::namingQuality,
                                        customNames = customNamesMap,
                                        canDownload = canDownload,
                                        hasMorePages = if (searchMode) searchOffset != null && expandedSearchCollection == null else pages.isNotEmpty(),
                                        cachedInput = effectiveCachedInput,
                                        onRestoreCachedInput = { effectiveCachedInput?.let { input = it } },
                                        onRefreshParse = {
                                            when {
                                                !searchMode -> parseLinks(forceRefresh = true)
                                                else -> expandedSearchCollection?.let(::openSearchCollection) ?: searchNetease()
                                            }
                                        },
                                        onLoadMore = {
                                            if (searchMode) searchNetease(loadMore = true)
                                            else pages.firstOrNull()?.let { next ->
                                                val original = parsedInput
                                                runHomeRequest("无法加载播放列表，请重试。") {
                                                    val page = if (next.bili != null) BiliApplication.api.page(next) else youtube.page(next)
                                                    ensureActive()
                                                    if (parsedInput == original) {
                                                        val pageIds = page.items.mapTo(mutableSetOf()) { it.id }
                                                        media = (media.filterNot { it.playlistId == null && it.id in pageIds } + page.items).distinctBy { it.id }
                                                        pages = pages.drop(1) + listOfNotNull(page.more)
                                                        syncActiveCacheSnapshot()
                                                    }
                                                }
                                            }
                                        },
                                        onParse = { if (searchMode) searchNetease() else parseLinks() },
                                        onImportLinkFile = { linkFilePicker.launch(arrayOf("text/plain", "application/octet-stream")) },
                                        importingLinkFile = importingFile,
                                        remainingImportedLinks = remainingImportedLinks.size,
                                        onParseImportedBatch = { parseImportedBatch(remainingImportedLinks) },
                                        onPaste = { clipboardText().firstOrNull()?.let { input = it } },
                                        onQuickPaste = {
                                            val before = input
                                            val texts = clipboardText()
                                            clipboardJob?.cancel()
                                            clipboardJob = scope.launch {
                                                val link = withContext(Dispatchers.Default) {
                                                    texts.asReversed().firstNotNullOfOrNull { Links.clipboardLinks(it).lastOrNull() }
                                                }
                                                if (input != before || currentTab != 0 || searchMode || loading) return@launch
                                                message = if (link == null) "剪贴板中没有可解析的链接。" else ""
                                                messageIsError = false
                                                if (link == null) return@launch
                                                input = link
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        },
                                        onSelectAll = { selected = media.filter { it.x?.available != false }.map { it.id }.toSet() },
                                        onSelectNone = { selected = emptySet() },
                                        onCloseResults = ::closeHomeResults,
                                        onToggleItem = { id, checked -> selected = if (checked) selected + id else selected - id },
                                        onRenameItem = { item, initial -> renameId = item.id; renameText = initial },
                                        onDownloadSelected = {
                                            enqueueDownloads(homeBatch = currentLinkBatch()) {
                                                chosen.map { item ->
                                                    val audio = output(item)
                                                    val actual = sizes[item.id]
                                                    val cap = when {
                                                        item.netease != null -> neteaseCode(item)
                                                        audio != null || !videoMode(item) -> 0
                                                        !item.usesBridge && variants.firstOrNull()?.formatId == null -> quality
                                                        else -> requireNotNull(actual).quality
                                                    }
                                                    val customName = customNamesMap[item.id]
                                                    DownloadEntry(
                                                        UUID.randomUUID().toString(), item, cap,
                                                        formatId = audio?.track?.id ?: actual?.formatId,
                                                        outputFileName = FileNaming.render(item, namingTemplate, customName, audio?.extension ?: ext(item),
                                                            namingQuality(item), audio),
                                                        outputFileNameTemplate = namingTemplate.takeIf { item.netease != null && customName == null },
                                                        audioOutput = audio,
                                                        xDestination = item.x?.let { XDestination(xGrouped, directory) },
                                                    )
                                                }
                                            }
                                        },
                                    )
                                }

                                1, 2 -> MainTabPage(barHeightPx) {
                                    val isCompletedTab = activeTab == 2
                                    val scopedEntries = if (isCompletedTab) completedRows
                                        else BiliApplication.store.queueEntries.collectAsStateWithLifecycle().value
                                    val visible = if (isCompletedTab) visibleCompleted
                                        else rememberFilteredQueue(scopedEntries, queueQuery, queueFilter).rows
                                    val observeProgress = isActive || (isLeaving && transitionRunning)
                                    val downloadMetrics = if (isCompletedTab || !observeProgress) null else
                                        BiliApplication.engine.downloadMetrics.collectAsStateWithLifecycle()
                                    QueueScreen(
                                        isActive = isActive,
                                        completedOnly = isCompletedTab,
                                        quickFabPosition = quickFabPosition,
                                        listState = listStates[activeTab],
                                        entries = scopedEntries,
                                        visible = visible,
                                        progressFor = remember { BiliApplication.store::progressFor },
                                        observeProgress = observeProgress,
                                        query = if (isCompletedTab) completedQuery else queueQuery,
                                        filter = if (isCompletedTab) completedFilter else queueFilter,
                                        onQueryChange = { if (isCompletedTab) completedQuery = it else queueQuery = it },
                                        onFilterChange = { if (isCompletedTab) completedFilter = it else queueFilter = it },
                                        batchInProgress = queueBatchInProgress,
                                        onBatchAction = { action ->
                                            if (action == QueueBatchAction.ClearCompleted) confirmClearCompleted = true
                                            else applyQueueBatch(action)
                                        },
                                        downloadMetrics = downloadMetrics,
                                        completedFileStates = completedFileStates,
                                        completedFileRevision = completedFileRevision,
                                        onCheckCompletedFile = { checkCompletedFile(it) },
                                        listDensity = listDensity,
                                        selectionMode = isCompletedTab && completedSelectionMode,
                                        selectedIds = selectedCompleted,
                                        sessionState = account.state,
                                        componentReady = componentState.ready,
                                        onEnterSelection = { initialId ->
                                            completedSelectionMode = true
                                            if (initialId != null) selectedCompleted = selectedCompleted + initialId
                                        },
                                        onToggleSelect = { id ->
                                            selectedCompleted = if (id in selectedCompleted) selectedCompleted - id else selectedCompleted + id
                                        },
                                        onExitSelection = ::exitCompletedSelection,
                                        onOpenFile = { entry ->
                                            withCompletedFile(entry) {
                                                val uri = entry.uri?.toUri() ?: return@withCompletedFile
                                                runCatching {
                                                    startActivity(
                                                        Intent(Intent.ACTION_VIEW)
                                                            .setDataAndType(uri, entry.mime)
                                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                                                    )
                                                }.onFailure { message = "没有可打开该文件的应用，或文件已被移除。"; messageIsError = true }
                                            }
                                        },
                                        onShare = { entry ->
                                            withCompletedFile(entry) {
                                                val uri = entry.uri?.toUri() ?: return@withCompletedFile
                                                try {
                                                    startActivity(
                                                        Intent.createChooser(
                                                            Intent(Intent.ACTION_SEND)
                                                                .setType(entry.mime)
                                                                .putExtra(Intent.EXTRA_STREAM, uri)
                                                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                                .apply { clipData = ClipData.newRawUri("file", uri) },
                                                            if (entry.item.x != null) "分享文件" else if (entry.audioOutput == null) "分享视频" else "分享音频",
                                                        ),
                                                    )
                                                } catch (_: Exception) {
                                                    message = "文件无法分享，请确认文件仍然存在。"
                                                    messageIsError = true
                                                }
                                            }
                                        },
                                        onReparseTrackChanged = { entry ->
                                            input = entry.item.externalSourceUrl ?: entry.item.canonicalUrl()
                                            navigateToTab(0)
                                            if (!entry.reparseAsAudio && entry.item.externalPlatform != null) mode = 1
                                            parseLinks(preferAudio = entry.reparseAsAudio, forceRefresh = true)
                                        },
                                        onRedownloadOther = { entry -> redownloadId = entry.id },
                                        onRedownload = { redownloadCompleted(it) },
                                        onManageSession = { kind ->
                                            launchLogin(
                                                when (kind) {
                                                    BiliErrorKind.XSession.name -> LoginPlatform.X
                                                    BiliErrorKind.NeteaseSession.name -> LoginPlatform.Netease
                                                    else -> LoginPlatform.YouTube
                                                },
                                            )
                                        },
                                        onLogin = { launchLogin(LoginPlatform.Bilibili, it) },
                                        onRetryTask = { retryTask(it) },
                                        onPause = { id -> downloadCommand { withContext(Dispatchers.IO) { DownloadActions.pause(this@MainActivity, id) } } },
                                        onCancel = { id -> downloadCommand { withContext(Dispatchers.IO) { DownloadActions.pause(this@MainActivity, id, true) } } },
                                        onRemove = { id, recordOnly -> askRemove(setOf(id), recordOnly) },
                                        onGoHome = { navigateToTab(0) },
                                    )
                                }

                                else -> MainTabPage(barHeightPx) { SettingsScreen(
                                    listState = listStates[3],
                                    subPage = settingsSubPage,
                                    onSubPageChange = { settingsSubPage = it },
                                    account = account,
                                    ytAccount = ytAccount,
                                    xAccount = xAccount,
                                    componentState = componentState,
                                    legacyComponents = legacyComponents,
                                    theme = theme,
                                    accent = accent,
                                    listDensity = listDensity,
                                    showSettingsDescriptions = showSettingsDescriptions,
                                    pageAnimStyle = pageAnimStyle,
                                    pageAnimDurationMs = pageAnimDurationMs,
                                    pageAnimDamping = pageAnimDamping,
                                    pageAnimIntensity = pageAnimIntensity,
                                    subPageAnimStyle = subPageAnimStyle,
                                    subPageAnimDurationMs = subPageAnimDurationMs,
                                    subPageAnimDamping = subPageAnimDamping,
                                    subPageAnimIntensity = subPageAnimIntensity,
                                    navFollowSpeed = navFollowSpeed,
                                    navBounciness = navBounciness,
                                    navLiquidDeform = navLiquidDeform,
                                    navDockPressScale = navDockPressScale,
                                    navRealtimeBlur = navRealtimeBlur,
                                    autoJumpQueueOnDownload = autoJumpQueueOnDownload,
                                    autoJumpCompletedOnFinish = autoJumpCompletedOnFinish,
                                    quickFabEnabled = quickFabEnabled,
                                    quickFabPosition = quickFabPosition,
                                    expandRelated = expand,
                                    detectClipboard = detect,
                                    xGrouped = xGrouped,
                                    autoCollectionDirectory = autoCollectionDirectory,
                                    saveNeteaseLyrics = saveNeteaseLyrics,
                                    embedNeteaseLyrics = embedNeteaseLyrics,
                                    downloadVideoSubtitles = downloadVideoSubtitles,
                                    biliDanmakuFormat = biliDanmakuFormat,
                                    downloadPerformance = BiliApplication.engine.performanceSettings.collectAsStateWithLifecycle().value,
                                    networkSettings = BiliApplication.networkSettings.values.collectAsStateWithLifecycle().value,
                                    directory = directory,
                                    namingDraft = namingDraft,
                                    onLogin = { launchLogin(LoginPlatform.Bilibili) },
                                    onLogout = {
                                        BiliApplication.session.clear()
                                        android.webkit.CookieManager.getInstance().removeAllCookies(null)
                                        invalidateParseCache()
                                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                                        message = "已退出登录"; messageIsError = false
                                    },
                                    onLoginYoutube = { launchLogin(LoginPlatform.YouTube) },
                                    onImportYoutubeCookies = { importCookieFile(isX = false) },
                                    onClearYoutubeSession = {
                                        youtube.session.clear()
                                        invalidateParseCache()
                                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                                        message = "YouTube 账号已退出"; messageIsError = false
                                    },
                                    onLoginX = { launchLogin(LoginPlatform.X) },
                                    onImportXCookies = { importCookieFile(isX = true) },
                                    onClearXSession = {
                                        youtube.xSession.clear()
                                        invalidateParseCache()
                                        message = "X 账号已退出"; messageIsError = false
                                    },
                                    neteaseAccount = neteaseAccount,
                                    onLoginNetease = { launchLogin(LoginPlatform.Netease) },
                                    onImportNeteaseCookies = { importNeteaseCookies() },
                                    onClearNeteaseSession = {
                                        BiliApplication.netease.logout()
                                        invalidateParseCache()
                                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                                        message = "网易云账号已退出"; messageIsError = false
                                    },
                                    onOpenComponentDialog = { requestComponent("settings") },
                                    onUninstallLegacy = { legacy ->
                                        if (legacy.installed(this@MainActivity)) {
                                            runCatching { startActivity(legacy.uninstallIntent()) }
                                                .onFailure { message = "无法打开系统卸载确认。"; messageIsError = true }
                                        }
                                    },
                                    onThemeChange = { value -> theme = value; prefs.edit { putString("theme", value) } },
                                    onAccentChange = { value -> accent = value; prefs.edit { putString("accent", value) } },
                                    onListDensityChange = { value -> listDensity = value; prefs.edit { putString("listDensity", value) } },
                                    onShowSettingsDescriptionsChange = { checked ->
                                        showSettingsDescriptions = checked
                                        prefs.edit { putBoolean("showSettingsDescriptions", checked) }
                                    },
                                    onPageAnimStyleChange = { value -> pageAnimStyle = value; prefs.edit { putString("pageAnimStyle", value) } },
                                    onPageAnimDurationChange = { value -> pageAnimDurationMs = value; prefs.edit { putInt("pageAnimDurationMs", value) } },
                                    onPageAnimDampingChange = { value -> pageAnimDamping = value; prefs.edit { putFloat("pageAnimDamping", value) } },
                                    onPageAnimIntensityChange = { value -> pageAnimIntensity = value; prefs.edit { putFloat("pageAnimIntensity", value) } },
                                    onResetPageAnim = {
                                        pageAnimStyle = "SharedAxis"
                                        pageAnimDurationMs = 340
                                        pageAnimDamping = 0.90f
                                        pageAnimIntensity = 1.0f
                                        prefs.edit {
                                            putString("pageAnimStyle", pageAnimStyle)
                                            putInt("pageAnimDurationMs", pageAnimDurationMs)
                                            putFloat("pageAnimDamping", pageAnimDamping)
                                            putFloat("pageAnimIntensity", pageAnimIntensity)
                                        }
                                    },
                                    onSubPageAnimStyle = { value ->
                                        subPageAnimStyle = SubPageAnimationSettings.normalizeStyle(value)
                                        prefs.edit { putString("subPageAnimStyle", subPageAnimStyle) }
                                    },
                                    onSubPageAnimDurationMs = { value ->
                                        subPageAnimDurationMs = SubPageAnimationSettings.normalizeDurationMs(value)
                                        prefs.edit { putInt("subPageAnimDurationMs", subPageAnimDurationMs) }
                                    },
                                    onSubPageAnimDamping = { value ->
                                        subPageAnimDamping = SubPageAnimationSettings.normalizeDamping(value)
                                        prefs.edit { putFloat("subPageAnimDamping", subPageAnimDamping) }
                                    },
                                    onSubPageAnimIntensity = { value ->
                                        subPageAnimIntensity = SubPageAnimationSettings.normalizeIntensity(value)
                                        prefs.edit { putFloat("subPageAnimIntensity", subPageAnimIntensity) }
                                    },
                                    onResetSubPageAnim = {
                                        subPageAnimStyle = SubPageAnimationSettings.DEFAULT_STYLE
                                        subPageAnimDurationMs = SubPageAnimationSettings.DEFAULT_DURATION_MS
                                        subPageAnimDamping = SubPageAnimationSettings.DEFAULT_DAMPING
                                        subPageAnimIntensity = SubPageAnimationSettings.DEFAULT_INTENSITY
                                        prefs.edit {
                                            putString("subPageAnimStyle", subPageAnimStyle)
                                            putInt("subPageAnimDurationMs", subPageAnimDurationMs)
                                            putFloat("subPageAnimDamping", subPageAnimDamping)
                                            putFloat("subPageAnimIntensity", subPageAnimIntensity)
                                        }
                                    },
                                    onNavFollowSpeedChange = { value -> navFollowSpeed = value; prefs.edit { putFloat("navFollowSpeed", value) } },
                                    onNavBouncinessChange = { value -> navBounciness = value; prefs.edit { putFloat("navBounciness", value) } },
                                    onNavLiquidDeformChange = { value -> navLiquidDeform = value; prefs.edit { putFloat("navLiquidDeform", value) } },
                                    onNavDockPressScaleChange = { value -> navDockPressScale = value; prefs.edit { putFloat("navDockPressScale", value) } },
                                    onNavRealtimeBlur = { checked ->
                                        navRealtimeBlur = checked
                                        prefs.edit { putBoolean("navRealtimeBlur", checked) }
                                    },
                                    onResetNavAnim = {
                                        navFollowSpeed = 22.5f
                                        navBounciness = 0.20f
                                        navLiquidDeform = 1.15f
                                        navDockPressScale = 1.04f
                                        navRealtimeBlur = DEFAULT_NAV_REALTIME_BLUR
                                        prefs.edit {
                                            putFloat("navFollowSpeed", navFollowSpeed)
                                            putFloat("navBounciness", navBounciness)
                                            putFloat("navLiquidDeform", navLiquidDeform)
                                            putFloat("navDockPressScale", navDockPressScale)
                                            putBoolean("navRealtimeBlur", navRealtimeBlur)
                                        }
                                    },
                                    onExpandChange = { checked -> expand = checked; prefs.edit { putBoolean("expandRelated", checked) } },
                                    onDetectChange = { checked -> detect = checked; prefs.edit { putBoolean("detect", checked) } },
                                    onAutoJumpQueueOnDownloadChange = { checked ->
                                        autoJumpQueueOnDownload = checked
                                        prefs.edit { putBoolean("autoJumpQueueOnDownload", checked) }
                                    },
                                    onAutoJumpCompletedOnFinishChange = { checked ->
                                        autoJumpCompletedOnFinish = checked
                                        prefs.edit { putBoolean("autoJumpCompletedOnFinish", checked) }
                                    },
                                    onQuickFabEnabledChange = { checked ->
                                        quickFabEnabled = checked
                                        prefs.edit { putBoolean("quickFabEnabled", checked) }
                                    },
                                    onQuickFabPositionChange = { value ->
                                        quickFabPosition = value.takeIf { it in QUICK_FAB_POSITIONS } ?: "Right"
                                        prefs.edit { putString("quickFabPosition", quickFabPosition) }
                                    },
                                    onXGroupedChange = { checked -> xGrouped = checked; prefs.edit { putBoolean("xGrouped", checked) } },
                                    onAutoCollectionDirectoryChange = { checked ->
                                        autoCollectionDirectory = checked
                                        prefs.edit { putBoolean(FileNaming.AUTO_COLLECTION_DIRECTORY_KEY, checked) }
                                    },
                                    onSaveNeteaseLyricsChange = { enabled ->
                                        saveNeteaseLyrics = enabled
                                        prefs.edit { putBoolean(DownloadExtraPreferences.SAVE_NETEASE_LYRICS, enabled) }
                                    },
                                    onEmbedNeteaseLyricsChange = { enabled ->
                                        embedNeteaseLyrics = enabled
                                        prefs.edit { putBoolean(DownloadExtraPreferences.EMBED_NETEASE_LYRICS, enabled) }
                                    },
                                    onDownloadVideoSubtitlesChange = { enabled ->
                                        downloadVideoSubtitles = enabled
                                        prefs.edit { putBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, enabled) }
                                    },
                                    onBiliDanmakuFormatChange = { format ->
                                        biliDanmakuFormat = format
                                        prefs.edit { putString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, format.setting) }
                                    },
                                    onConcurrentDownloadsChange = { count ->
                                        BiliApplication.engine.configureDownloads { it.copy(concurrentDownloads = count) }
                                    },
                                    onTaskSpeedLimitChange = { limit ->
                                        BiliApplication.engine.configureDownloads { it.copy(taskSpeedLimitKbPerSecond = limit) }
                                    },
                                    onSaveNetworkSettings = { settings ->
                                        saveNetworkSettings(settings)
                                        message = "网络设置已保存"; messageIsError = false
                                    },
                                    transferringFiles = importingFile,
                                    onExportBackup = { version ->
                                        backupExportVersion = version
                                        exportBackupPicker.launch("BiliDownload-backup-v$version.json")
                                    },
                                    onImportBackup = { importBackupPicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                                    onPickDirectory = { picker.launch(null) },
                                    onResetDirectory = {
                                        directory = null
                                        prefs.edit { remove("directory") }
                                    },
                                    onNamingDraftChange = { namingDraft = it },
                                    onSaveNaming = {
                                        namingTemplate = namingDraft
                                        prefs.edit { putString("filenameTemplate", namingTemplate) }
                                        message = "文件名模板已保存"; messageIsError = false
                                    },
                                    onResetNaming = { namingDraft = FileNaming.DEFAULT },
                                    onOpenGithub = {
                                        runCatching {
                                            startActivity(Intent(Intent.ACTION_VIEW, "https://github.com/WkJ01N/BiliDownload".toUri()))
                                        }.onFailure {
                                            message = "无法打开浏览器，请访问 github.com/WkJ01N/BiliDownload。"
                                            messageIsError = true
                                        }
                                    },
                                ) }
                            }
                                        if (!isActive) {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .pointerInput(Unit) {
                                                        awaitPointerEventScope {
                                                            while (true) {
                                                                awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                                                            }
                                                        }
                                                    },
                                            )
                                        }
                                    }
                                    }
                                }
                            }
                        }
                    }

                    val showNeteaseLoginAction = failureKind == BiliErrorKind.NeteaseSession.name
                    val showBiliLoginAction = !showNeteaseLoginAction && AuthRecovery.needsLogin(failureKind, BiliApplication.session.state)
                    val showDetailRetryAction = currentTab == 0 && detailRetry && !retryParse
                    val showReparseAction = currentTab == 0 && retryParse
                    val hasBannerActions = failureKind == "XSession" ||
                        failureKind == "YoutubeSession" ||
                        showNeteaseLoginAction ||
                        showBiliLoginAction ||
                        showDetailRetryAction ||
                        showReparseAction
                    SaltAnimatedAlertBanner(
                        visible = message.isNotBlank(),
                        message = message,
                        isError = messageIsError,
                        onDismiss = { message = ""; messageIsError = false },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .zIndex(4f),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        autoDismissMs = if (!messageIsError && !hasBannerActions) 3500L else null,
                        floating = true,
                        actions = if (hasBannerActions) {
                            {
                                if (failureKind == "XSession") {
                                    SaltTextButton(onClick = { launchLogin(LoginPlatform.X) }) { Text("登录 X") }
                                } else if (failureKind == "YoutubeSession") {
                                    SaltTextButton(onClick = { launchLogin(LoginPlatform.YouTube) }) { Text("登录 YouTube") }
                                }
                                if (showNeteaseLoginAction) {
                                    SaltTextButton(onClick = { launchLogin(LoginPlatform.Netease) }) { Text("登录网易云音乐") }
                                }
                                if (showBiliLoginAction) {
                                    SaltTextButton(onClick = { launchLogin(LoginPlatform.Bilibili) }) { Text("登录 B 站") }
                                }
                                if (showDetailRetryAction) {
                                    SaltTextButton(enabled = !sizeLoading, onClick = {
                                        if (!componentState.ready && failureKind in listOf("XComponent", "YoutubeComponent", "YoutubeConnect")) {
                                            requestComponent("details")
                                        } else {
                                            detailAttempt++; message = ""; messageIsError = false
                                        }
                                    }) { Text("重新获取画质") }
                                }
                                if (showReparseAction) {
                                    SaltTextButton(enabled = !loading, onClick = { parseLinks() }) { Text("重新解析") }
                                }
                            }
                        } else {
                            null
                        },
                    )

                    AnimatedContent(
                        targetState = bottomBarMode,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                            // Measure the dock and its margins inside the system inset, including the batch bar.
                            .onSizeChanged { if (it.height > 0) barHeightPx = it.height },
                        contentAlignment = Alignment.BottomCenter,
                        transitionSpec = {
                            val motion = when {
                                targetState == "Hidden" -> {
                                    val duration = (subPageAnimDurationMs * 0.72f).roundToInt().coerceIn(160, 280)
                                    val exit = slideOutVertically(tween(duration, easing = FastOutSlowInEasing)) { it } +
                                        scaleOut(tween(duration, easing = FastOutSlowInEasing), targetScale = 0.95f) +
                                        fadeOut(tween(duration, easing = FastOutSlowInEasing))
                                    EnterTransition.None togetherWith exit
                                }
                                initialState == "Hidden" -> {
                                    val duration = SubPageAnimationSettings.backDurationMs(subPageAnimDurationMs).coerceIn(190, 360)
                                    val enter = slideInVertically(tween(duration, easing = FastOutSlowInEasing)) { it } +
                                        scaleIn(tween(duration, easing = FastOutSlowInEasing), initialScale = 0.95f) +
                                        fadeIn(tween(duration, easing = FastOutSlowInEasing))
                                    enter togetherWith ExitTransition.None
                                }
                                else -> {
                                    val exit = slideOutVertically(tween(170, easing = FastOutSlowInEasing)) { it * 2 / 3 } +
                                        scaleOut(tween(170, easing = FastOutSlowInEasing), targetScale = 0.95f) +
                                        fadeOut(tween(150, easing = FastOutSlowInEasing))
                                    val enter = slideInVertically(tween(240, delayMillis = 70, easing = FastOutSlowInEasing)) { it * 2 / 3 } +
                                        scaleIn(tween(240, delayMillis = 70, easing = FastOutSlowInEasing), initialScale = 0.95f) +
                                        fadeIn(tween(200, delayMillis = 70, easing = FastOutSlowInEasing))
                                    enter togetherWith exit
                                }
                            }
                            motion.using(null)
                        },
                        label = "bottomBarMode",
                    ) { modeState ->
                        when (modeState) {
                            "Batch" -> {
                                val allIds = remember(visibleCompleted, selectionReady) {
                                    if (selectionReady) visibleCompleted.mapTo(HashSet()) { it.id } else emptySet()
                                }
                                val selectedVisible = remember(selectedCompleted, allIds) { selectedCompleted.intersect(allIds) }
                                val allSelected = allIds.isNotEmpty() && selectedVisible.size == allIds.size
                                SaltBatchActionBar(
                                    selectedCount = selectedVisible.size,
                                    allSelected = allSelected,
                                    selectAllEnabled = allIds.isNotEmpty(),
                                    onToggleSelectAll = {
                                        selectedCompleted = if (allSelected) selectedCompleted - allIds else selectedCompleted + allIds
                                    },
                                    onBatchShare = { scope.launch {
                                        try {
                                            val selectedRows = visibleCompleted.filter { it.id in selectedVisible }
                                            val chosen = selectedRows.filter { checkCompletedFile(it) != CompletedFileState.Missing }
                                            val uris = ArrayList(chosen.mapNotNull { it.uri?.toUri() })
                                            if (uris.size == 1) {
                                                val single = chosen.first()
                                                startActivity(
                                                    Intent.createChooser(
                                                        Intent(Intent.ACTION_SEND)
                                                            .setType(single.mime)
                                                            .putExtra(Intent.EXTRA_STREAM, uris[0])
                                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                            .apply { clipData = ClipData.newRawUri("file", uris[0]) },
                                                        "分享文件",
                                                    ),
                                                )
                                            } else if (uris.isNotEmpty()) {
                                                val mimeType = when {
                                                    chosen.all { it.mime.startsWith("video/") } -> "video/*"
                                                    chosen.all { it.mime.startsWith("audio/") } -> "audio/*"
                                                    chosen.all { it.mime.startsWith("image/") } -> "image/*"
                                                    else -> "*/*"
                                                }
                                                val shareIntent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                                                    type = mimeType
                                                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    clipData = ClipData.newRawUri("files", uris[0]).apply {
                                                        for (i in 1 until uris.size) addItem(ClipData.Item(uris[i]))
                                                    }
                                                }
                                                startActivity(Intent.createChooser(shareIntent, "批量分享 (${uris.size})"))
                                            }
                                            if (chosen.size < selectedRows.size) {
                                                message = if (chosen.isEmpty()) MissingCompletedFileLabel
                                                else "已跳过移动或删除的文件。"
                                                messageIsError = false
                                            }
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            message = "部分文件无法分享，请确认文件仍然存在。"
                                            messageIsError = true
                                        }
                                    } },
                                    onBatchDelete = {
                                        if (selectedVisible.isNotEmpty()) askRemove(selectedVisible)
                                    },
                                    onExit = ::exitCompletedSelection,
                                    backdropLayer = if (navRealtimeBlur) contentBackdropLayer else null,
                                    backdropCoords = contentCoords,
                                    observeBackdrop = observeBackdrop,
                                )
                            }
                            "Nav" -> {
                                val navActiveDownloadCount by BiliApplication.store.activeDownloadCount.collectAsStateWithLifecycle()
                                SaltFloatingNavBar(
                                    currentPage = currentTab,
                                    activeDownloadCount = navActiveDownloadCount,
                                    onSelect = ::navigateToTab,
                                    onReselect = { idx ->
                                        if (idx == 3 && settingsSubPage != "Overview") {
                                            settingsSubPage = "Overview"
                                        } else {
                                            scope.launch { listStates[idx].animateScrollToItem(0) }
                                        }
                                    },
                                    followSpeed = navFollowSpeed,
                                    bounciness = navBounciness,
                                    liquidDeform = navLiquidDeform,
                                    dockPressScale = navDockPressScale,
                                    backdropLayer = if (navRealtimeBlur) contentBackdropLayer else null,
                                    backdropCoords = contentCoords,
                                    observeBackdrop = observeBackdrop,
                                )
                            }
                            else -> Box(Modifier.size(0.dp))
                        }
                    }
                }
            }
        }
    }
}
