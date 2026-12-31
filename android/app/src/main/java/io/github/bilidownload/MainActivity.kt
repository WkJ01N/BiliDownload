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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import io.github.bilidownload.ui.components.InAppAudioPlayerBar
import io.github.bilidownload.ui.components.InAppAudioPlayerController
import io.github.bilidownload.ui.components.LocalAudioPlayerHeight
import io.github.bilidownload.ui.components.LocalFloatingBarHeight
import io.github.bilidownload.ui.components.LocalScrubberOutsideTouchSignal
import io.github.bilidownload.ui.components.SaltBatchActionBar
import io.github.bilidownload.ui.components.SaltCheckbox
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltDualStageProgressBar
import io.github.bilidownload.ui.components.SaltFloatingNavBar
import io.github.bilidownload.ui.components.SaltSegmentedControl
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.SaltTextField
import io.github.bilidownload.ui.components.ScrubberOutsideTouchSignal
import io.github.bilidownload.ui.screens.HomeSearchContent
import io.github.bilidownload.ui.screens.HomeScreen
import io.github.bilidownload.ui.screens.InAppUpdateDialog
import io.github.bilidownload.ui.screens.PortableImportDialog
import io.github.bilidownload.ui.screens.QueueScreen
import io.github.bilidownload.ui.screens.RecycleBinScreen
import io.github.bilidownload.ui.screens.RedownloadSheetHost
import io.github.bilidownload.ui.screens.SettingsScreen
import io.github.bilidownload.ui.screens.rememberAudioToolbox
import io.github.bilidownload.ui.screens.rememberVideoToolbox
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

    fun normalizeDurationMs(value: Int): Int = value.coerceIn(DURATION_RANGE)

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
    sizes: Map<out String?, Long?> = emptyMap(),
): FilteredQueue {
    if (filter.isDefault && query.isBlank()) return FilteredQueue(entries)
    if (entries.size < 200) {
        val search = remember { QueueSearch() }
        return remember(entries, query, filter, states, sizes) {
            FilteredQueue(search.filter(entries, query, filter, states, sizes))
        }
    }

    // A cancelled search may still be normalizing a document. Serialize access to its mutable cache.
    val search = remember { QueueSearch() }
    val gate = remember { Mutex() }
    val request = remember(entries, query, filter, states, sizes) { Any() }
    var result by remember(entries) { mutableStateOf<Pair<Any, List<DownloadEntry>>?>(null) }
    LaunchedEffect(request) {
        val rows = withContext(Dispatchers.Default) {
            gate.withLock {
                ensureActive()
                search.filter(entries, query, filter, states, sizes)
            }
        }
        result = request to rows
    }
    // Retain the current viewport while typing, but never prune selections against an older query.
    return FilteredQueue(result?.second.orEmpty(), result?.first === request)
}

// Keep each tab's Compose code in a separate method instead of inlining it into the shared surface.
@Composable
private fun MainTabPage(barHeightPx: Int, extraBottomPx: Int = 0, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val baseHeight = with(density) { barHeightPx.toDp() }
    val animatedExtra by animateDpAsState(
        targetValue = with(density) { extraBottomPx.toDp() },
        animationSpec = spring(dampingRatio = 0.88f, stiffness = 420f),
        label = "floatingBarExtraHeight",
    )
    CompositionLocalProvider(
        LocalFloatingBarHeight provides (baseHeight + animatedExtra),
        LocalAudioPlayerHeight provides animatedExtra,
        content = content,
    )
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
        var visualPerformance by remember { mutableStateOf(VisualPerformanceSettings.load(prefs)) }
        var navRealtimeBlur by rememberSaveable { mutableStateOf(visualPerformance.navRealtimeBlur) }
        var autoJumpQueueOnDownload by rememberSaveable { mutableStateOf(prefs.getBoolean("autoJumpQueueOnDownload", true)) }
        var autoJumpCompletedOnFinish by rememberSaveable { mutableStateOf(prefs.getBoolean("autoJumpCompletedOnFinish", false)) }
        var quickFabEnabled by rememberSaveable { mutableStateOf(prefs.getBoolean("quickFabEnabled", true)) }
        var quickFabPosition by rememberSaveable {
            mutableStateOf(prefs.getString("quickFabPosition", "Right")?.takeIf { it in QUICK_FAB_POSITIONS } ?: "Right")
        }
        var quickScrubberStyle by rememberSaveable {
            mutableStateOf(QuickScrubberStyle.fromPref(prefs.getString(QuickScrubberStyle.PREF_KEY, null)))
        }
        var quickScrubberKeepOpen by rememberSaveable {
            mutableStateOf(prefs.getBoolean(QuickScrubberStyle.KEEP_OPEN_PREF_KEY, QuickScrubberStyle.DEFAULT_KEEP_OPEN))
        }
        var preciseSliderStep by rememberSaveable {
            mutableStateOf(prefs.getBoolean("preciseSliderStep", false))
        }
        var hapticFeedbackLevel by rememberSaveable {
            mutableStateOf(HapticFeedbackLevel.fromPref(prefs.getString("hapticFeedbackLevel", null)))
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
            val appHaptics = rememberAppHaptics(hapticFeedbackLevel)
            CompositionLocalProvider(
                LocalAppHaptics provides appHaptics,
                LocalVisualPerformance provides visualPerformance,
            ) {
            val scope = rememberCoroutineScope()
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
            val douyinAccount by youtube.douyinSession.account.collectAsStateWithLifecycle()
            val xhsAccount by youtube.xiaohongshuSession.account.collectAsStateWithLifecycle()
            val instagramAccount by youtube.instagramSession.account.collectAsStateWithLifecycle()
            val pixivAccount by youtube.pixivSession.account.collectAsStateWithLifecycle()
            val osuAccount by youtube.osuSession.account.collectAsStateWithLifecycle()
            val niconicoAccount by youtube.niconicoSession.account.collectAsStateWithLifecycle()
            val facebookAccount by youtube.facebookSession.account.collectAsStateWithLifecycle()
            val tiktokAccount by youtube.tiktokSession.account.collectAsStateWithLifecycle()
            val twitchAccount by youtube.twitchSession.account.collectAsStateWithLifecycle()
            val redditAccount by youtube.redditSession.account.collectAsStateWithLifecycle()
            val bandcampAccount by youtube.bandcampSession.account.collectAsStateWithLifecycle()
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
            var danmakuStyle by remember {
                mutableStateOf(DanmakuStyleSettings.load(prefs))
            }
            var homeIncludeRegularDanmaku by rememberSaveable {
                mutableStateOf(biliDanmakuFormat != BiliDanmakuFormat.Off)
            }
            var homeIncludeAdvancedDanmaku by rememberSaveable {
                mutableStateOf(biliDanmakuFormat != BiliDanmakuFormat.Off && danmakuStyle.includeAdvancedDanmaku)
            }
            var homeIncludeBvidIntro by rememberSaveable {
                mutableStateOf(danmakuStyle.showSourceBvidIntro)
            }
            var homeCompressVideo by rememberSaveable { mutableStateOf(false) }
            var homeCompressPresetName by rememberSaveable { mutableStateOf(VideoCompressionPreset.Balanced.name) }
            val homeCompressPreset = VideoCompressionPreset.fromSetting(homeCompressPresetName)
                .takeIf { it != VideoCompressionPreset.None } ?: VideoCompressionPreset.Balanced
            var postBurnConfirmEntry by remember { mutableStateOf<DownloadEntry?>(null) }
            var postBurnIncludeBvid by remember { mutableStateOf(danmakuStyle.showSourceBvidIntro) }
            var postBurnOverwrite by remember { mutableStateOf(false) }
            var postBurnEntry by remember { mutableStateOf<DownloadEntry?>(null) }
            var postBurnProgress by remember { mutableFloatStateOf(0f) }
            var postBurnStatus by remember { mutableStateOf("") }
            var postBurnJob by remember { mutableStateOf<Job?>(null) }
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
                item.isExternalDirectMedia -> false
                item.netease != null || item.isExternalAudioItem -> true
                else -> (item.x == null || item.x.audio && item.x.kind == "video") && (mode == 2 || mode == 0 && item.music)
            }
            fun videoMode(item: MediaItem) = !item.isExternalDirectMedia && item.netease == null && (item.x == null || item.x.video) && !audioMode(item)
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
                item.isExternalDirectMedia -> item.externalExtension ?: if (item.isExternalUgoira) ".gif" else ".jpg"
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
                    .filter { it.id in selected && videoMode(it) && sizeCache.containsKey(it.id) }
                    .associate { item -> item.id to atMost(sizeCache.getValue(item.id), sizeLimit, item) }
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
            var removePermanent by remember { mutableStateOf(false) }
            var removeRecordOnly by rememberSaveable { mutableStateOf(false) }
            var confirmClearCompleted by rememberSaveable { mutableStateOf(false) }
            var clearCompletedDeleteFiles by remember { mutableStateOf(false) }
            var clearCompletedPermanent by remember { mutableStateOf(false) }
            var recycleBinAutoDeleteDays by rememberSaveable {
                mutableIntStateOf(RecycleBinPolicy.normalizeDays(prefs.getInt(RecycleBinPolicy.PREF_AUTO_DELETE_DAYS, RecycleBinPolicy.DISABLED_DAYS)))
            }
            var recycleBinDeleteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
            var confirmClearRecycleBin by remember { mutableStateOf(false) }
            var recycleBinDeleteFiles by remember { mutableStateOf(false) }
            var appUpdateState by remember { mutableStateOf<AppUpdateCheckState>(AppUpdateCheckState.Idle) }
            var showAppUpdateDialog by remember { mutableStateOf(false) }
            var dismissedUpdateVersion by remember {
                mutableStateOf(prefs.getString(AppUpdatePromptPolicy.PREF_DISMISSED_UPDATE_VERSION, null))
            }
            var startupUpdatePrompt by remember { mutableStateOf<AppReleaseInfo?>(null) }
            fun markStartupUpdateDismissed(version: String) {
                val normalized = AppUpdateChecker.normalizeVersion(version)
                if (normalized.isNotEmpty() && !normalized.equals(dismissedUpdateVersion, ignoreCase = true)) {
                    dismissedUpdateVersion = normalized
                    prefs.edit { putString(AppUpdatePromptPolicy.PREF_DISMISSED_UPDATE_VERSION, normalized) }
                }
                startupUpdatePrompt = null
            }
            var queueBatchInProgress by remember { mutableStateOf(false) }
            fun askRemove(ids: Set<String>, recordOnly: Boolean = false) {
                deleteLocalFiles = false
                removePermanent = false
                removeRecordOnly = recordOnly
                removeIds = ids
            }
            fun askClearCompleted() {
                clearCompletedDeleteFiles = false
                clearCompletedPermanent = false
                confirmClearCompleted = true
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
            var pastingClipboard by remember { mutableStateOf(false) }
            var preparingLinkParse by remember { mutableStateOf(false) }
            var quickFabPulseTrigger by remember { mutableIntStateOf(0) }
            var guideExpanded by rememberSaveable { mutableStateOf(prefs.getBoolean("homeGuideExpanded", true)) }
            var isActivityForeground by remember { mutableStateOf(true) }
            val isLinkParsing = preparingLinkParse || homeState.isLinkParsing
            val effectiveLoading = loading || homeState.isLinkParsing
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
            val recycleBinListState = rememberLazyListState()
            val listStates = remember(s0, s1, s2, s3) { listOf(s0, s1, s2, s3) }
            val entriesSize by BiliApplication.store.entriesSize.collectAsStateWithLifecycle()
            val loadedCompleted by BiliApplication.store.completedEntries.collectAsStateWithLifecycle()
            val completedRows = loadedCompleted.orEmpty()
            val recycledRows by BiliApplication.store.recycledEntries.collectAsStateWithLifecycle()
            val recycledCount by BiliApplication.store.recycledCount.collectAsStateWithLifecycle()
            val account by BiliApplication.session.account.collectAsStateWithLifecycle()

            LaunchedEffect(recycleBinAutoDeleteDays, currentTab == 3 && settingsSubPage == "RecycleBin") {
                if (recycleBinAutoDeleteDays > 0) {
                    withContext(Dispatchers.IO) {
                        BiliApplication.store.purgeExpiredRecycleBin(recycleBinAutoDeleteDays)
                    }
                }
            }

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
            val completedFileSizes = remember(completedFileRevision) { mutableStateMapOf<String?, Long?>() }
            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                if (currentTab == 2 || (currentTab == 3 && settingsSubPage == "RecycleBin")) completedFileRevision++
            }
            LaunchedEffect(completedRows, recycledRows) {
                if (completedFileStates.isNotEmpty() || completedFileSizes.isNotEmpty()) {
                    val remaining = withContext(Dispatchers.Default) {
                        buildSet {
                            completedRows.forEach {
                                add(it.uri)
                                if (!it.danmakuVideoUri.isNullOrBlank()) add(it.danmakuVideoUri)
                            }
                            recycledRows.forEach {
                                add(it.entry.uri)
                                if (!it.entry.danmakuVideoUri.isNullOrBlank()) add(it.entry.danmakuVideoUri)
                            }
                        }
                    }
                    completedFileStates.keys.retainAll(remaining)
                    completedFileSizes.keys.retainAll(remaining)
                }
            }
            suspend fun checkCompletedFile(entry: DownloadEntry): CompletedFileState {
                val inspection = completedFileProbe.inspect(entry.uri)
                completedFileStates[entry.uri] = inspection.state
                if (inspection.sizeBytes != null) {
                    completedFileSizes[entry.uri] = inspection.sizeBytes
                }
                val dmUri = entry.danmakuVideoUri?.takeIf { it.isNotBlank() && it != entry.uri }
                val dmInspection = if (dmUri != null) {
                    completedFileProbe.inspect(dmUri).also { dm ->
                        completedFileStates[dmUri] = dm.state
                        if (dm.sizeBytes != null) completedFileSizes[dmUri] = dm.sizeBytes
                    }
                } else null
                val needsSizeBackfill = entry.fileSizeBytes == null && inspection.sizeBytes != null
                val needsDmSizeBackfill = dmUri != null && entry.danmakuVideoFileSizeBytes == null && dmInspection?.sizeBytes != null
                val needsTimeBackfill = entry.completedAtMs <= 0L && inspection.modifiedAtMs != null
                if (needsSizeBackfill || needsDmSizeBackfill || needsTimeBackfill) {
                    withContext(Dispatchers.IO) {
                        BiliApplication.store.backfillCompletedMetadata(
                            id = entry.id,
                            fileSizeBytes = inspection.sizeBytes,
                            completedAtMs = inspection.modifiedAtMs,
                            danmakuVideoFileSizeBytes = dmInspection?.sizeBytes,
                        )
                    }
                }
                return inspection.state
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
            val completedNeedsSizeScan = completedFilter.sortOrder == QueueSortOrder.SizeDesc ||
                completedFilter.sortOrder == QueueSortOrder.SizeAsc
            var probingFiles by remember(completedRows, completedFileFilter, completedNeedsSizeScan, completedFileRevision) {
                val needsStatusScan = completedFileFilter != CompletedFileFilter.All
                val needsAnySize = completedNeedsSizeScan && completedRows.any {
                    it.fileSizeBytes == null && !it.uri.isNullOrBlank() && it.uri !in completedFileSizes
                }
                mutableStateOf((needsStatusScan || needsAnySize) && completedRows.isNotEmpty())
            }
            // A batch of file checks should not relaunch a full-history search after every 12 files.
            val fileFilterStates = when {
                completedFileFilter == CompletedFileFilter.All -> emptyMap()
                probingFiles -> remember(completedRows, completedFileRevision) { completedFileStates.toMap() }
                else -> completedFileStates.toMap()
            }
            val fileSortSizes = when {
                !completedNeedsSizeScan -> emptyMap()
                probingFiles -> remember(completedRows, completedFileRevision) { completedFileSizes.toMap() }
                else -> completedFileSizes.toMap()
            }
            val completedMatches = rememberFilteredQueue(
                completedRows, completedQuery, completedFilter, fileFilterStates, fileSortSizes,
            )
            val visibleCompleted = completedMatches.rows
            val selectionReady = loadedCompleted != null && completedMatches.ready && !probingFiles
            LaunchedEffect(currentTab, completedRows, completedFileFilter, completedNeedsSizeScan, completedFileRevision) {
                if (currentTab != 2 || !probingFiles) return@LaunchedEffect

                // Filter or size-sort results need inspections for items outside the lazy list's viewport as well.
                val unchecked = completedRows.asSequence()
                    .filter { entry ->
                        if (entry.uri.isNullOrBlank()) return@filter false
                        val needState = completedFileFilter != CompletedFileFilter.All && entry.uri !in completedFileStates
                        val needSize = completedNeedsSizeScan && entry.fileSizeBytes == null && entry.uri !in completedFileSizes
                        needState || needSize
                    }
                    .distinctBy { it.uri }
                unchecked.chunked(12).forEach { batch ->
                    val results = coroutineScope {
                        batch.map { entry -> async { entry to completedFileProbe.inspect(entry.uri) } }.awaitAll()
                    }
                    results.forEach { (entry, inspection) ->
                        completedFileStates[entry.uri] = inspection.state
                        if (inspection.sizeBytes != null) completedFileSizes[entry.uri] = inspection.sizeBytes
                    }
                    withContext(Dispatchers.IO) {
                        results.forEach { (entry, inspection) ->
                            val needsSize = entry.fileSizeBytes == null && inspection.sizeBytes != null
                            val needsTime = entry.completedAtMs <= 0L && inspection.modifiedAtMs != null
                            if (needsSize || needsTime) {
                                BiliApplication.store.backfillCompletedMetadata(
                                    id = entry.id,
                                    fileSizeBytes = inspection.sizeBytes,
                                    completedAtMs = inspection.modifiedAtMs,
                                )
                            }
                        }
                    }
                }
                probingFiles = false
            }

            // Quietly backfill missing timestamps and file sizes for legacy completed records so
            // gallery-style date scrubbing and size badges work across the entire history.
            LaunchedEffect(currentTab == 2, completedRows.size, completedFileRevision) {
                if (currentTab != 2 || completedRows.isEmpty()) return@LaunchedEffect
                val missingMeta = completedRows.filter { entry ->
                    !entry.uri.isNullOrBlank() && (entry.completedAtMs <= 0L || entry.fileSizeBytes == null)
                }
                if (missingMeta.isEmpty()) return@LaunchedEffect
                missingMeta.chunked(12).forEach { batch ->
                    val inspected = coroutineScope {
                        batch.map { entry -> async { entry to completedFileProbe.inspect(entry.uri) } }.awaitAll()
                    }
                    inspected.forEach { (entry, info) ->
                        completedFileStates[entry.uri] = info.state
                        if (info.sizeBytes != null) completedFileSizes[entry.uri] = info.sizeBytes
                    }
                    withContext(Dispatchers.IO) {
                        inspected.forEach { (entry, info) ->
                            val needSize = entry.fileSizeBytes == null && info.sizeBytes != null
                            val needTime = entry.completedAtMs <= 0L && info.modifiedAtMs != null
                            if (needSize || needTime) {
                                BiliApplication.store.backfillCompletedMetadata(
                                    id = entry.id,
                                    fileSizeBytes = info.sizeBytes,
                                    completedAtMs = info.modifiedAtMs,
                                )
                            }
                        }
                    }
                    delay(24L)
                }
            }

            var completedSelectionMode by rememberSaveable { mutableStateOf(false) }
            var selectedCompleted by rememberSaveable(stateSaver = listSaver<Set<String>, String>(
                save = { if (it.size > MAX_SAVED_PARSE_ITEMS) emptyList() else it.toList() },
                restore = { it.toSet() },
            )) { mutableStateOf(homeState.completedSelection) }
            SideEffect { homeState.completedSelection = selectedCompleted }

            var recycleBinQuery by rememberSaveable(stateSaver = savedDraft) { mutableStateOf("") }
            var recycleBinFilter by remember { mutableStateOf(RecycleBinFilterState()) }
            val recycleBinSearch = remember { RecycleBinSearch() }
            var recycleBinSelectionMode by rememberSaveable { mutableStateOf(false) }
            var selectedRecycled by remember { mutableStateOf<Set<String>>(emptySet()) }
            val recycleBinNeedsSizeScan = recycleBinFilter.sortOrder == RecycleBinSortOrder.SizeDesc ||
                recycleBinFilter.sortOrder == RecycleBinSortOrder.SizeAsc
            val recycleBinFileStates = if (recycleBinFilter.fileFilter == CompletedFileFilter.All) emptyMap() else completedFileStates.toMap()
            val recycleBinFileSizes = if (!recycleBinNeedsSizeScan) emptyMap() else completedFileSizes.toMap()
            val visibleRecycled = remember(recycledRows, recycleBinQuery, recycleBinFilter, recycleBinFileStates, recycleBinFileSizes) {
                recycleBinSearch.filter(recycledRows, recycleBinQuery, recycleBinFilter, recycleBinFileStates, recycleBinFileSizes)
            }
            fun exitRecycleBinSelection() {
                recycleBinSelectionMode = false
                selectedRecycled = emptySet()
            }
            LaunchedEffect(currentTab, settingsSubPage, recycledRows, recycleBinFilter.fileFilter, recycleBinNeedsSizeScan, completedFileRevision) {
                if (currentTab != 3 || settingsSubPage != "RecycleBin") {
                    exitRecycleBinSelection()
                    return@LaunchedEffect
                }
                if (recycleBinFilter.fileFilter != CompletedFileFilter.All || recycleBinNeedsSizeScan) {
                    val unchecked = recycledRows.asSequence()
                        .map { it.entry }
                        .filter { entry ->
                            if (entry.uri.isNullOrBlank()) return@filter false
                            val needState = recycleBinFilter.fileFilter != CompletedFileFilter.All && entry.uri !in completedFileStates
                            val needSize = recycleBinNeedsSizeScan && entry.fileSizeBytes == null && entry.uri !in completedFileSizes
                            needState || needSize
                        }
                        .distinctBy { it.uri }
                    unchecked.chunked(12).forEach { batch ->
                        val results = coroutineScope {
                            batch.map { entry -> async { entry to completedFileProbe.inspect(entry.uri) } }.awaitAll()
                        }
                        results.forEach { (entry, inspection) ->
                            completedFileStates[entry.uri] = inspection.state
                            if (inspection.sizeBytes != null) completedFileSizes[entry.uri] = inspection.sizeBytes
                        }
                    }
                }
            }
            LaunchedEffect(recycledRows, visibleRecycled) {
                if (recycledRows.isEmpty()) exitRecycleBinSelection()
                else if (selectedRecycled.isNotEmpty()) {
                    val visibleIds = visibleRecycled.mapTo(HashSet()) { it.entry.id }
                    selectedRecycled = selectedRecycled.intersect(visibleIds)
                }
            }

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

            LaunchedEffect(ytAccount.loggedIn, ytAccount.username, currentTab, settingsSubPage) {
                if (currentTab == 3 && settingsSubPage == "Accounts" && ytAccount.loggedIn &&
                    PlatformProfileProbe.cleanUsername(ytAccount.username) == null
                ) {
                    val cookies = withContext(Dispatchers.IO) { youtube.session.get() }
                    if (cookies.isNotBlank()) {
                        val name = PlatformProfileProbe.fetchYoutubeUsername(cookies)
                        if (!name.isNullOrBlank()) youtube.session.updateProfile(name)
                    }
                }
            }

            LaunchedEffect(xAccount.loggedIn, xAccount.username, currentTab, settingsSubPage) {
                if (currentTab == 3 && settingsSubPage == "Accounts" && xAccount.loggedIn) {
                    val normalized = PlatformProfileProbe.normalizeXUsername(xAccount.username)
                    if (normalized != null && normalized != xAccount.username) {
                        youtube.xSession.updateProfile(normalized)
                    } else if (normalized == null) {
                        val cookies = withContext(Dispatchers.IO) { youtube.xSession.get() }
                        if (cookies.isNotBlank()) {
                            val name = PlatformProfileProbe.fetchXUsername(cookies)
                            if (!name.isNullOrBlank()) youtube.xSession.updateProfile(name)
                        }
                    }
                }
            }

            LaunchedEffect(
                currentTab, settingsSubPage,
                douyinAccount.loggedIn, douyinAccount.username,
                xhsAccount.loggedIn, xhsAccount.username,
                instagramAccount.loggedIn, instagramAccount.username,
                pixivAccount.loggedIn, pixivAccount.username,
                osuAccount.loggedIn, osuAccount.username,
                niconicoAccount.loggedIn, niconicoAccount.username,
                facebookAccount.loggedIn, facebookAccount.username,
                tiktokAccount.loggedIn, tiktokAccount.username,
                twitchAccount.loggedIn, twitchAccount.username,
                redditAccount.loggedIn, redditAccount.username,
                bandcampAccount.loggedIn, bandcampAccount.username,
            ) {
                if (currentTab != 3 || settingsSubPage != "Accounts") return@LaunchedEffect
                val targets = listOf(
                    Triple(BridgePlatform.Douyin, douyinAccount, youtube.douyinSession),
                    Triple(BridgePlatform.Xiaohongshu, xhsAccount, youtube.xiaohongshuSession),
                    Triple(BridgePlatform.Instagram, instagramAccount, youtube.instagramSession),
                    Triple(BridgePlatform.Pixiv, pixivAccount, youtube.pixivSession),
                    Triple(BridgePlatform.Osu, osuAccount, youtube.osuSession),
                    Triple(BridgePlatform.NicoNico, niconicoAccount, youtube.niconicoSession),
                    Triple(BridgePlatform.Facebook, facebookAccount, youtube.facebookSession),
                    Triple(BridgePlatform.TikTok, tiktokAccount, youtube.tiktokSession),
                    Triple(BridgePlatform.Twitch, twitchAccount, youtube.twitchSession),
                    Triple(BridgePlatform.Reddit, redditAccount, youtube.redditSession),
                    Triple(BridgePlatform.Bandcamp, bandcampAccount, youtube.bandcampSession),
                )
                for ((platform, acc, sess) in targets) {
                    if (acc.loggedIn && PlatformProfileProbe.cleanUsername(acc.username) == null) {
                        if (!acc.username.isNullOrBlank()) sess.updateProfile("")
                        launch {
                            val cookies = withContext(Dispatchers.IO) { sess.get() }
                            if (cookies.isNotBlank()) {
                                val name = PlatformProfileProbe.fetchExternalUsername(platform, cookies)
                                if (!name.isNullOrBlank()) sess.updateProfile(name)
                            }
                        }
                    }
                }
            }

            var importingX by rememberSaveable { mutableStateOf(false) }
            var importingExternal by rememberSaveable { mutableStateOf<String?>(null) }
            val cookiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) scope.launch {
                    val targetExternal = importingExternal?.let(BridgePlatform::fromWire)
                    val targetIsX = importingX
                    try {
                        if (targetExternal != null) {
                            youtube.importExternal(uri, targetExternal)
                            invalidateParseCache()
                            sizeCache.clear(); audioCache.clear(); detailAttempt++
                            message = "${targetExternal.label} 会话已导入，可返回重试。"
                            messageIsError = false
                            scope.launch {
                                val targetSession = youtube.externalSession(targetExternal) ?: return@launch
                                val cookies = withContext(Dispatchers.IO) { targetSession.get() }
                                if (cookies.isNotBlank()) {
                                    val name = PlatformProfileProbe.fetchExternalUsername(targetExternal, cookies)
                                    if (!name.isNullOrBlank()) targetSession.updateProfile(name)
                                }
                            }
                        } else {
                            youtube.import(uri, targetIsX)
                            invalidateParseCache()
                            sizeCache.clear(); audioCache.clear(); detailAttempt++
                            message = "会话已导入，可返回重试。"
                            messageIsError = false
                            scope.launch {
                                val targetSession = if (targetIsX) youtube.xSession else youtube.session
                                val cookies = withContext(Dispatchers.IO) { targetSession.get() }
                                if (cookies.isNotBlank()) {
                                    val name = if (targetIsX) {
                                        PlatformProfileProbe.fetchXUsername(cookies)
                                    } else {
                                        PlatformProfileProbe.fetchYoutubeUsername(cookies)
                                    }
                                    if (!name.isNullOrBlank()) targetSession.updateProfile(name)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        message = if (e is BiliException) e.message.orEmpty() else "无法导入会话文件。"
                        messageIsError = true
                    }
                }
            }

            fun importCookieFile(isX: Boolean) {
                importingExternal = null
                importingX = isX
                cookiePicker.launch(arrayOf("text/*", "application/octet-stream"))
            }

            fun importExternalCookieFile(platform: BridgePlatform) {
                importingExternal = platform.wire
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
            val onCompressVideos = rememberVideoToolbox(toolboxState, completedRows) {
                completedFileRevision++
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

            fun enqueueDownloads(
                homeBatch: HomeResultBatch? = null,
                fromAutoDownload: Boolean = false,
                build: () -> List<DownloadEntry>,
            ) = downloadCommand {
                try {
                    // Freeze the selection and naming preferences before moving the work off the UI thread.
                    val snapshot = androidx.compose.runtime.snapshots.Snapshot.takeSnapshot()
                    val requests = try {
                        withContext(Dispatchers.IO) { snapshot.enter(build) }
                    } finally { snapshot.dispose() }
                    if (requests.isEmpty()) return@downloadCommand
                    val result = try {
                        DownloadActions.enqueue(this@MainActivity, requests)
                    } catch (e: BiliException) {
                        if (fromAutoDownload && !isActivityForeground) {
                            homeState.pendingResumeAutoDownload = true
                            ParseForegroundService.notifyFinishedInBackground(
                                this@MainActivity,
                                "链接解析完成",
                                "返回应用后将自动开始下载",
                            )
                            return@downloadCommand
                        }
                        throw e
                    }
                    if (homeBatch?.acceptedKey(currentLinkBatch(), result) != null) downloadedCurrentBatch = true
                    if (result.added > 0) {
                        if (isActivityForeground) {
                            onAddedToDownloadQueue()
                        } else {
                            message = "已加入下载队列"
                            messageIsError = false
                        }
                    }
                    if (result.failed > 0) {
                        message = "有 ${result.failed} 个任务未能启动，请重试。"
                        messageIsError = true
                    } else if (result.added == 0) {
                        message = "所选任务已在下载队列中。"
                        messageIsError = false
                    }
                } finally {
                    if (fromAutoDownload) ParseForegroundService.stop(this@MainActivity)
                }
            }

            val homeChosen = remember(media, selected) { media.filter { it.id in selected } }
            val homeCanDownload = homeChosen.isNotEmpty() &&
                homeChosen.all {
                    when {
                        it.netease != null -> true
                        audioMode(it) -> output(it) != null
                        else -> !videoMode(it) || sizes[it.id] != null
                    }
                } &&
                !sizeLoading && !effectiveLoading && !retryParse

            fun downloadCurrentHomeSelection(fromAutoDownload: Boolean = false) {
                if (homeChosen.isEmpty()) return
                enqueueDownloads(homeBatch = currentLinkBatch(), fromAutoDownload = fromAutoDownload) {
                    homeChosen.map { item ->
                        val audio = output(item)
                        val actual = sizes[item.id]
                        val cap = when {
                            item.netease != null -> neteaseCode(item)
                            audio != null || !videoMode(item) -> 0
                            !item.usesBridge && variants.firstOrNull()?.formatId == null -> quality
                            else -> requireNotNull(actual).quality
                        }
                        val customName = customNamesMap[item.id]
                        val isBiliVideo = item.cid > 0 && !item.usesBridge && item.netease == null && videoMode(item)
                        val wantAnyDanmaku = homeIncludeRegularDanmaku || homeIncludeAdvancedDanmaku
                        val danmakuOverride = if (isBiliVideo) {
                            val resolved = when {
                                !wantAnyDanmaku -> BiliDanmakuFormat.Off
                                biliDanmakuFormat == BiliDanmakuFormat.Off -> BiliDanmakuFormat.BurnMp4
                                else -> biliDanmakuFormat
                            }
                            resolved.setting
                        } else null
                        DownloadEntry(
                            UUID.randomUUID().toString(), item, cap,
                            formatId = audio?.track?.id ?: actual?.formatId,
                            outputFileName = FileNaming.render(item, namingTemplate, customName, audio?.extension ?: ext(item),
                                namingQuality(item), audio),
                            outputFileNameTemplate = namingTemplate.takeIf { item.netease != null && customName == null },
                            audioOutput = audio,
                            xDestination = item.x?.let { XDestination(xGrouped, directory) },
                            danmakuFormatOverride = danmakuOverride,
                            danmakuShowBvidIntroOverride = if (isBiliVideo) homeIncludeBvidIntro else null,
                            danmakuIncludeRegularOverride = if (isBiliVideo) homeIncludeRegularDanmaku else null,
                            danmakuIncludeAdvancedOverride = if (isBiliVideo) homeIncludeAdvancedDanmaku else null,
                            videoCompression = if (homeCompressVideo && audio == null && videoMode(item)) homeCompressPreset.name else null,
                        )
                    }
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

            fun redownloadCompletedBatch(entries: List<DownloadEntry>) {
                val targets = entries.filter { it.state == "Completed" }
                if (targets.isEmpty()) return
                if (!components.state.value.ready && targets.any { it.item.requiresMediaComponent }) {
                    pendingComponent = Bundle().apply {
                        putString("operation", "redownload_batch")
                        putStringArrayList("tasks", ArrayList(targets.map { it.id }))
                    }
                    return
                }
                downloadCommand {
                    val result = DownloadActions.redownloadCompletedBatch(this@MainActivity, targets)
                    if (result.added > 0) {
                        exitCompletedSelection()
                        message = "已将 ${result.added} 项缺失内容加入下载队列"
                        messageIsError = false
                        if (autoJumpQueueOnDownload) navigateToTab(1)
                    }
                    if (result.failed > 0) {
                        message = "有 ${result.failed} 个缺失任务未能启动，请重试。"
                        messageIsError = true
                    } else if (result.added == 0) {
                        message = "所选缺失项已在队列中"
                        messageIsError = false
                    }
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

            var pendingBandcampVerify by rememberSaveable { mutableStateOf(false) }
            var pendingBandcampVerifyUrl by rememberSaveable { mutableStateOf<String?>(null) }
            var triggerBandcampReparse by remember { mutableIntStateOf(0) }
            val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
            val login = rememberLauncherForActivityResult(LoginActivity.Contract()) { result ->
                if (result.outcome == LoginOutcome.Success) {
                    invalidateParseCache()
                    failureKind = null; sizeCache.clear(); audioCache.clear(); detailAttempt++
                }
                val wasBandcampVerify = pendingBandcampVerify && pendingPlatform == LoginPlatform.Bandcamp
                pendingBandcampVerify = false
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
                    LoginPlatform.Douyin, LoginPlatform.Xiaohongshu, LoginPlatform.Instagram, LoginPlatform.Pixiv,
                    LoginPlatform.Osu, LoginPlatform.NicoNico, LoginPlatform.Facebook, LoginPlatform.TikTok,
                    LoginPlatform.Twitch, LoginPlatform.Reddit, LoginPlatform.Bandcamp -> {
                        val name = when (pendingPlatform) {
                            LoginPlatform.Douyin -> "抖音"
                            LoginPlatform.Xiaohongshu -> "小红书"
                            LoginPlatform.Instagram -> "Instagram"
                            LoginPlatform.Pixiv -> "Pixiv"
                            LoginPlatform.Osu -> "osu!"
                            LoginPlatform.NicoNico -> "NicoNico"
                            LoginPlatform.Facebook -> "Facebook"
                            LoginPlatform.TikTok -> "TikTok"
                            LoginPlatform.Twitch -> "Twitch"
                            LoginPlatform.Reddit -> "Reddit"
                            else -> "Bandcamp"
                        }
                        when (result.outcome) {
                            LoginOutcome.Success -> {
                                if (wasBandcampVerify) {
                                    message = "Bandcamp 验证完成，正在重新解析…"
                                    messageIsError = false
                                    triggerBandcampReparse++
                                } else {
                                    message = "$name 会话已保存，可返回重试。"
                                    messageIsError = false
                                }
                            }
                            LoginOutcome.Failed -> { message = result.message ?: "$name 登录失败，请重试。"; messageIsError = true }
                            LoginOutcome.Canceled -> Unit
                        }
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

            fun launchLogin(
                platform: LoginPlatform = LoginPlatform.Bilibili,
                taskId: String? = null,
                verifyMode: Boolean = false,
                targetUrl: String? = null,
            ) {
                pendingPlatform = platform
                pendingTask = taskId
                pendingBandcampVerify = platform == LoginPlatform.Bandcamp && verifyMode
                if (verifyMode) pendingBandcampVerifyUrl = targetUrl
                login.launch(LoginLaunchRequest(platform, verifyMode, targetUrl))
            }

            fun cancelActiveParse() {
                prepareParseJob?.cancel()
                prepareParseJob = null
                preparingLinkParse = false
                homeState.cancelLinkParse()
                parseJob?.cancel()
                parseJob = null
                loading = false
                ParseForegroundService.stop(this@MainActivity)
            }

            fun resetHomeResults() {
                resetQuickClose()
                prepareParseJob?.cancel()
                prepareParseJob = null
                preparingLinkParse = false
                homeState.cancelLinkParse()
                parseJob?.cancel()
                parseJob = null
                loading = false
                ParseForegroundService.stop(this@MainActivity)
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
                if (searchMode || effectiveLoading || resultRevision != 0 || media.isNotEmpty() || incoming > 0) return@LaunchedEffect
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
                if (homeState.isLinkParsing && !forceRefresh && homeState.inFlightParseKey == requestKey) return

                val nowMs = System.currentTimeMillis()
                val ttlMs = 10 * 60_000L
                val sameActive = activeParsedKey == requestKey && media.isNotEmpty()
                if (!forceRefresh && !retryParse && !detailRetry && links.isNotEmpty()) {
                    if (sameActive) {
                        homeState.cancelLinkParse()
                        parseJob?.cancel(); parseJob = null; loading = false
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
                        val preservedAutoDownload = homeState.pendingQuickIntent == HomeQuickPendingIntent.AutoDownload
                        homeState.cancelLinkParse()
                        parseJob?.cancel(); parseJob = null; loading = false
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
                        if (preservedAutoDownload) {
                            homeState.pendingQuickIntent = HomeQuickPendingIntent.AutoDownload
                            homeState.armedAutoDownloadKey = requestKey
                        }
                        return
                    }
                }

                resetQuickClose()
                parseJob?.cancel()
                parseJob = null
                loading = false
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
                message = ""; messageIsError = false; failureKind = null; retryParse = false
                if (!sameInput) {
                    pages = emptyList(); media = emptyList(); selected = emptySet()
                    gifIds = emptySet(); customNamesMap = emptyMap(); preferredCap = null
                    sizeCache.clear(); audioCache.clear()
                }
                homeState.startBackgroundLinkParse(
                    request = request,
                    preferAudio = preferAudio,
                    forceRefresh = forceRefresh,
                    sameInput = sameInput,
                    oldSelection = oldSelection,
                    previousItems = previousItems,
                    previousPages = previousPages,
                    partial = requestInput == importedParseInput,
                )
            }

            LaunchedEffect(homeState.completedParse) {
                val outcome = homeState.consumeCompletedParse() ?: return@LaunchedEffect
                suspend fun stillCurrent(): Boolean {
                    if (expand != outcome.request.expand) return false
                    val edited = input
                    if (edited == outcome.request.text) return true
                    val key = withContext(Dispatchers.Default) { HomeParseInput(edited, outcome.request.expand).key }
                    return input == edited && expand == outcome.request.expand && key == outcome.request.key
                }
                if (outcome.needsComponent) {
                    homeState.clearPendingQuickIntent()
                    ParseForegroundService.stop(this@MainActivity)
                    if (stillCurrent()) requestComponent("parse", preferAudio = outcome.preferAudio)
                    return@LaunchedEffect
                }
                val error = outcome.error
                if (error != null) {
                    homeState.clearPendingQuickIntent()
                    ParseForegroundService.stop(this@MainActivity)
                    if (!outcome.forceRefresh && input.isNotBlank() && !stillCurrent()) return@LaunchedEffect
                    failureKind = (error as? BiliException)?.kind?.name
                    if (!components.state.value.ready && failureKind in listOf("YoutubeComponent", "XComponent")) {
                        requestComponent("parse", preferAudio = outcome.preferAudio)
                    } else {
                        retryParse = true
                        messageIsError = true
                        message = if (error is BiliException) error.message.orEmpty() else "解析失败，请检查网络后重试。"
                        if (failureKind == BiliErrorKind.BandcampVerify.name) {
                            val targetUrl = outcome.request.links.firstOrNull { it.contains("bandcamp.com", ignoreCase = true) }
                            launchLogin(LoginPlatform.Bandcamp, verifyMode = true, targetUrl = targetUrl)
                        }
                    }
                    return@LaunchedEffect
                }
                if (!outcome.forceRefresh && input.isNotBlank() && !stillCurrent()) {
                    homeState.clearPendingQuickIntent()
                    ParseForegroundService.stop(this@MainActivity)
                    return@LaunchedEffect
                }
                if (outcome.forceRefresh || !outcome.sameInput) {
                    sizeCache.clear(); audioCache.clear()
                }
                outcome.catalogs.forEach { catalog ->
                    catalog.target?.let { id ->
                        catalog.variants?.let { sizeCache[id] = it }
                        catalog.audio?.let { audioCache[id] = it }
                    }
                }
                val resolved = outcome.resolved
                if (!outcome.sameInput) {
                    mode = if (resolved.isNotEmpty() && resolved.all { it.music }) 2 else if (resolved.none { it.music }) 1 else 0
                    mp3 = false; bitrate = 320; trackIds = Bundle()
                }
                if (outcome.preferAudio) mode = 2
                if (neteaseQuality == 0) {
                    neteaseQuality = resolved.firstOrNull { it.netease != null }
                        ?.let { NeteaseQuality.defaultCode(it) } ?: 0
                }
                val resolvedPages = outcome.catalogs.mapNotNull { it.more }.distinct()
                val defaultSelected = outcome.catalogs.flatMap { it.defaults }.toSet()
                pages = resolvedPages
                media = resolved
                parsedInput = outcome.request.text
                activeParsedKey = outcome.request.key
                savedLastInput = outcome.request.text
                prefs.edit { putString("lastParsedInput", outcome.request.text) }
                val availableIds = resolved.filter { it.x?.available != false }.map { it.id }.toSet()
                selected = outcome.oldSelection?.takeIf { it.isNotEmpty() }?.intersect(availableIds)?.takeIf { it.isNotEmpty() }
                    ?: defaultSelected
                if (outcome.failureCount == 0) {
                    parseCache[outcome.request.key] = ParsedCacheEntry(
                        items = resolved,
                        defaultSelected = defaultSelected,
                        pages = resolvedPages,
                        variants = sizeCache.toMap(),
                        audio = audioCache.toMap(),
                        cachedAtMs = System.currentTimeMillis(),
                        sessionRevision = sessionRevision,
                    )
                } else {
                    message = "已解析 ${outcome.catalogs.size} 条链接，${outcome.failureCount} 条解析失败。"
                    messageIsError = true
                }
                if (!isActivityForeground && homeState.pendingQuickIntent != HomeQuickPendingIntent.AutoDownload) {
                    ParseForegroundService.stop(this@MainActivity)
                    ParseForegroundService.notifyFinishedInBackground(
                        this@MainActivity,
                        "链接解析完成",
                        "找到 ${resolved.size} 个条目，点击返回查看",
                    )
                }
            }

            fun parseLinks(preferAudio: Boolean = false, forceRefresh: Boolean = false) {
                switchSearchMode(false)
                val before = input
                val text = if (forceRefresh && before.isBlank()) (parsedInput ?: savedLastInput).orEmpty() else before
                val expandPlaylist = expand
                prepareParseJob?.cancel()
                preparingLinkParse = true
                prepareParseJob = scope.launch {
                    try {
                        val request = withContext(Dispatchers.Default) { HomeParseInput(text, expandPlaylist) }
                        if (!searchMode && input == before && expand == expandPlaylist) {
                            startParse(request, preferAudio, forceRefresh)
                        }
                    } finally {
                        if (prepareParseJob === coroutineContext[Job]) {
                            prepareParseJob = null
                            preparingLinkParse = false
                        }
                    }
                }
            }

            LaunchedEffect(
                homeState.pendingQuickIntent,
                homeState.armedAutoDownloadKey,
                activeParsedKey,
                effectiveLoading,
                preparingLinkParse,
                sizeLoading,
                homeCanDownload,
                searchMode,
            ) {
                if (preparingLinkParse) return@LaunchedEffect
                if (HomeQuickPipeline.shouldTriggerAutoDownload(
                        autoDownloadArmed = homeState.pendingQuickIntent == HomeQuickPendingIntent.AutoDownload,
                        armedKey = homeState.armedAutoDownloadKey,
                        activeParsedKey = activeParsedKey,
                        loading = effectiveLoading,
                        sizeLoading = sizeLoading,
                        canDownload = homeCanDownload,
                        searchMode = searchMode,
                    )
                ) {
                    homeState.clearPendingQuickIntent()
                    downloadCurrentHomeSelection(fromAutoDownload = true)
                }
            }

            LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                isActivityForeground = true
                ParseForegroundService.stop(this@MainActivity)
                ParseForegroundService.clearFinishedNotification(this@MainActivity)
                if (homeState.pendingResumeAutoDownload && homeCanDownload && !searchMode) {
                    homeState.pendingResumeAutoDownload = false
                    downloadCurrentHomeSelection(fromAutoDownload = true)
                }
            }

            LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
                isActivityForeground = false
                val autoDownloadPending = homeState.pendingQuickIntent == HomeQuickPendingIntent.AutoDownload
                if (isLinkParsing || (autoDownloadPending && sizeLoading)) {
                    ParseForegroundService.startIfNeeded(
                        this@MainActivity,
                        autoDownload = autoDownloadPending,
                        onCancel = ::cancelActiveParse,
                    )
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
                        showSettingDescriptions = false,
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
                    "redownload_batch" -> {
                        val ids = pending.getStringArrayList("tasks")?.toSet().orEmpty()
                        if (ids.isNotEmpty()) {
                            val entries = withContext(Dispatchers.IO) {
                                BiliApplication.store.snapshot().filter { it.id in ids && it.state == "Completed" }
                            }
                            if (entries.isNotEmpty()) redownloadCompletedBatch(entries)
                        }
                    }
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
            LaunchedEffect(Unit) {
                delay(1200L)
                if (appUpdateState != AppUpdateCheckState.Idle) return@LaunchedEffect
                val result = AppUpdateChecker.check(
                    currentVersion = BuildConfig.VERSION_NAME,
                    supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    network = BiliApplication.networkSettings.current,
                )
                when (result) {
                    is AppUpdateCheckState.UpdateAvailable -> {
                        appUpdateState = result
                        val prompt = AppUpdatePromptPolicy.shouldShowStartupBanner(result, dismissedUpdateVersion)
                        if (prompt != null) startupUpdatePrompt = prompt
                    }
                    is AppUpdateCheckState.UpToDate -> {
                        appUpdateState = result
                    }
                    else -> Unit
                }
            }
            LaunchedEffect(componentState.ready) {
                if (componentState.ready) {
                    delay(500L)
                    youtube.warmUp()
                }
            }
            LaunchedEffect(media, selected, effectiveLoading, detailAttempt, mode, parsedInput) {
                if (effectiveLoading || retryParse || media.isEmpty()) return@LaunchedEffect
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
                        homeState.clearPendingQuickIntent()
                        ParseForegroundService.stop(this@MainActivity)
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
                data class ClearCompletedReview(val ids: Set<String>, val localFiles: Map<String, List<String>>, val permanent: Boolean)

                LaunchedEffect(completedRows) {
                    val uncheckedUris = completedRows.asSequence()
                        .flatMap { sequenceOf(it.uri, it.danmakuVideoUri) }
                        .filterNotNull()
                        .filter { it.isNotBlank() && it !in completedFileStates }
                        .distinct()
                    uncheckedUris.chunked(12).forEach { batch ->
                        val inspections = coroutineScope {
                            batch.map { uri -> async { uri to completedFileProbe.inspect(uri) } }.awaitAll()
                        }
                        for ((uri, insp) in inspections) {
                            completedFileStates[uri] = insp.state
                            if (insp.sizeBytes != null) completedFileSizes[uri] = insp.sizeBytes
                        }
                    }
                }
                val recordIds = remember(completedRows) { completedRows.mapTo(HashSet()) { it.id } }
                val deletableSummaries = CompletedVideoFiles.summarizeDeletable(completedRows, completedFileStates, completedFileSizes)
                val needsVariantChoice = CompletedVideoFiles.needsVariantChoice(deletableSummaries)
                var clearDeleteScope by remember(confirmClearCompleted) { mutableStateOf(DeleteVideoFileScope.Both) }
                val deletableAllFiles = CompletedVideoFiles.resolveUrisToDelete(deletableSummaries, clearDeleteScope)
                val selectedFilesToDelete = if (clearCompletedDeleteFiles) deletableAllFiles else emptyMap()
                val currentReview = ClearCompletedReview(recordIds, selectedFilesToDelete, clearCompletedPermanent)
                var reviewed by remember { mutableStateOf<ClearCompletedReview?>(null) }
                val clearStep = updateTransition(reviewed?.takeIf { it == currentReview }, label = "clearCompletedStep")
                val isFinalStep = clearStep.targetState != null
                SaltDialog(
                    onDismissRequest = { confirmClearCompleted = false },
                    title = { Text("清空全部记录") },
                    text = {
                        clearStep.AnimatedContent { confirmed ->
                            Column {
                                if (confirmed == null) {
                                    Text(
                                        if (clearCompletedPermanent) {
                                            "将永久清空全部 ${recordIds.size} 条已完成记录，不放入回收站。"
                                        } else {
                                            "将把全部 ${recordIds.size} 条已完成记录移入回收站，可在设置 → 回收站中恢复。"
                                        },
                                    )
                                    val anyDeletable = deletableSummaries.any { it.second.hasOriginal || it.second.hasDanmaku }
                                    if (anyDeletable) {
                                        val fileCount = deletableAllFiles.values.flatten().toSet().size
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 10.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { clearCompletedDeleteFiles = !clearCompletedDeleteFiles }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            SaltCheckbox(
                                                checked = clearCompletedDeleteFiles,
                                                onCheckedChange = { clearCompletedDeleteFiles = it },
                                            )
                                            SmoothRollingDialogText(
                                                text = "同时删除本地文件（$fileCount 个）",
                                                label = "clearDeleteCount",
                                            )
                                        }
                                        DeleteVideoScopeAnimatedPicker(
                                            visible = clearCompletedDeleteFiles && needsVariantChoice,
                                            scope = clearDeleteScope,
                                            singleSummary = null,
                                            onScopeChange = {
                                                appHaptics.perform(AppHapticKind.Toggle)
                                                clearDeleteScope = it
                                            },
                                        )
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 10.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable { clearCompletedPermanent = !clearCompletedPermanent }
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        SaltCheckbox(
                                            checked = clearCompletedPermanent,
                                            onCheckedChange = { clearCompletedPermanent = it },
                                        )
                                        Text("永久删除，不放进回收站")
                                    }
                                } else {
                                    Text(
                                        if (confirmed.permanent) {
                                            "再次确认：将永久清空全部 ${confirmed.ids.size} 条已完成记录，无法恢复。"
                                        } else {
                                            "再次确认：将把全部 ${confirmed.ids.size} 条已完成记录移入回收站。"
                                        },
                                    )
                                    if (confirmed.localFiles.isNotEmpty()) {
                                        val fileCount = confirmed.localFiles.values.flatten().toSet().size
                                        Text(
                                            "且将永久删除全部 $fileCount 个本地文件，无法恢复！",
                                            color = saltColors().error,
                                            style = MaterialTheme.typography.titleMedium,
                                            modifier = Modifier.padding(top = 10.dp),
                                        )
                                    } else if (confirmed.permanent) {
                                        Text(
                                            "记录将直接删除且不会进入回收站，确定继续吗？",
                                            color = saltColors().error,
                                            style = MaterialTheme.typography.titleMedium,
                                            modifier = Modifier.padding(top = 10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            enabled = recordIds.isNotEmpty() && clearStep.currentState == clearStep.targetState,
                            onClick = {
                                if (clearStep.currentState != clearStep.targetState) return@SaltTextButton
                                if (isFinalStep) {
                                    val confirmed = reviewed?.takeIf { it == currentReview } ?: return@SaltTextButton
                                    val currentEntries = BiliApplication.store.entries.value
                                    val latestTargets = QueueBatchAction.ClearCompleted.targets(currentEntries)
                                    val latestIds = latestTargets.mapTo(HashSet()) { it.id }
                                    if (confirmed.ids != latestIds) {
                                        reviewed = null
                                        return@SaltTextButton
                                    }
                                    dismissWithAnimation {
                                        confirmClearCompleted = false
                                        scope.launch {
                                            try {
                                                val (removedCount, failedDeletes) = withContext(Dispatchers.IO) {
                                                    val removed = if (confirmed.permanent) {
                                                        BiliApplication.store.applyBatch(QueueBatchAction.ClearCompleted, latestIds)
                                                    } else {
                                                        BiliApplication.store.moveCompletedToRecycleBin(latestTargets)
                                                    }
                                                    var missed = 0
                                                    if (confirmed.localFiles.isNotEmpty()) {
                                                        val attempted = HashSet<String>()
                                                        for (entry in removed) {
                                                            val uris = confirmed.localFiles[entry.id].orEmpty()
                                                            for (uri in uris) {
                                                                if (attempted.add(uri) && !DownloadActions.deleteMediaUriIfUnused(this@MainActivity, uri)) {
                                                                    missed++
                                                                }
                                                            }
                                                        }
                                                    }
                                                    removed.size to missed
                                                }
                                                exitCompletedSelection()
                                                if (failedDeletes > 0) {
                                                    message = "已处理 $removedCount 条记录，有 $failedDeletes 个本地文件未能删除或已不存在。"
                                                    messageIsError = true
                                                } else if (removedCount > 0) {
                                                    message = if (confirmed.permanent) {
                                                        if (confirmed.localFiles.isNotEmpty()) "已永久清空 $removedCount 条记录及本地文件"
                                                        else "已永久清空 $removedCount 条记录"
                                                    } else {
                                                        if (confirmed.localFiles.isNotEmpty()) "已将 $removedCount 条记录移入回收站并删除本地文件"
                                                        else "已将 $removedCount 条记录移入回收站"
                                                    }
                                                    messageIsError = false
                                                }
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (_: Exception) {
                                                message = "清空失败，请重试。"
                                                messageIsError = true
                                            }
                                        }
                                    }
                                } else {
                                    reviewed = currentReview.takeIf { it.ids.isNotEmpty() }
                                }
                            },
                        ) {
                            if (isFinalStep) Text(if (clearCompletedPermanent || clearCompletedDeleteFiles) "确认删除" else "确认清空", color = saltColors().error)
                            else Text("继续清空")
                        }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { confirmClearCompleted = false } }) { Text("取消") }
                        if (isFinalStep) SaltTextButton(onClick = { reviewed = null }) { Text("返回") }
                    },
                )
            }

            if (removeIds.isNotEmpty() && loadedCompleted != null) {
                data class RemovalReview(
                    val completedIds: Set<String>,
                    val localFiles: Map<String, List<String>>,
                    val permanent: Boolean,
                    val keepRecord: Boolean,
                )

                val targetIds = removeIds
                val completedTargets = remember(targetIds, completedRows) {
                    completedRows.filter { it.id in targetIds }
                }
                LaunchedEffect(completedTargets) {
                    val uncheckedUris = completedTargets.asSequence()
                        .flatMap { sequenceOf(it.uri, it.danmakuVideoUri) }
                        .filterNotNull()
                        .filter { it.isNotBlank() && it !in completedFileStates }
                        .distinct()
                    uncheckedUris.chunked(12).forEach { batch ->
                        val inspections = coroutineScope {
                            batch.map { uri -> async { uri to completedFileProbe.inspect(uri) } }.awaitAll()
                        }
                        for ((uri, insp) in inspections) {
                            completedFileStates[uri] = insp.state
                            if (insp.sizeBytes != null) completedFileSizes[uri] = insp.sizeBytes
                        }
                    }
                }
                var removeDeleteScope by remember(targetIds) { mutableStateOf(DeleteVideoFileScope.Both) }
                var keepRecordOnlyDeleteFiles by remember(targetIds) { mutableStateOf(false) }
                var userToggledKeepRecord by remember(targetIds) { mutableStateOf(false) }
                val deletableSummaries = if (removeRecordOnly) {
                    emptyList()
                } else {
                    CompletedVideoFiles.summarizeDeletable(completedTargets, completedFileStates, completedFileSizes)
                }
                val needsVariantChoice = CompletedVideoFiles.needsVariantChoice(deletableSummaries)
                val singleSummary = deletableSummaries.singleOrNull()?.second
                val deletableTargets = CompletedVideoFiles.resolveUrisToDelete(deletableSummaries, removeDeleteScope)
                val filesToDelete = if (deleteLocalFiles) deletableTargets else emptyMap()
                val canKeepRecord = deleteLocalFiles && completedTargets.isNotEmpty() && filesToDelete.isNotEmpty()
                val effectiveKeepRecord = canKeepRecord && keepRecordOnlyDeleteFiles
                val coversAllCompleted = completedRows.isNotEmpty() && completedTargets.size == completedRows.size
                val requiresReview = coversAllCompleted && (!effectiveKeepRecord || removeDeleteScope == DeleteVideoFileScope.Both)
                val completedTargetIds = remember(completedTargets) { completedTargets.mapTo(HashSet()) { it.id } }
                val review = if (requiresReview) RemovalReview(completedTargetIds, filesToDelete, removePermanent, effectiveKeepRecord) else null
                var reviewedRemoval by remember(targetIds) { mutableStateOf<RemovalReview?>(null) }
                val removalStep = updateTransition(reviewedRemoval?.takeIf { it == review }, label = "removeCompletedStep")
                val isFinalStep = removalStep.targetState != null
                fun changeDeleteLocalFiles(checked: Boolean) {
                    if (review == null || reviewedRemoval != review) {
                        deleteLocalFiles = checked
                        if (!checked) {
                            keepRecordOnlyDeleteFiles = false
                            userToggledKeepRecord = false
                        } else if (needsVariantChoice && removeDeleteScope != DeleteVideoFileScope.Both && !userToggledKeepRecord) {
                            keepRecordOnlyDeleteFiles = true
                        }
                    }
                }
                fun changeRemovePermanent(checked: Boolean) {
                    if (review == null || reviewedRemoval != review) removePermanent = checked
                }
                val dialogTitleText = when {
                    effectiveKeepRecord && targetIds.size > 1 -> "仅删除 ${targetIds.size} 项的本地文件？"
                    effectiveKeepRecord -> "仅删除本地文件？"
                    targetIds.size > 1 -> "移除 ${targetIds.size} 条记录？"
                    else -> "移除任务记录？"
                }
                val summaryText = when {
                    completedTargets.isEmpty() -> "进行中的下载会停止，并清理临时缓存。已下载的文件会保留。"
                    effectiveKeepRecord && needsVariantChoice && removeDeleteScope == DeleteVideoFileScope.OriginalOnly ->
                        "将仅删除原视频，任务记录会保留并自动指向剩余的弹幕版视频。"
                    effectiveKeepRecord && needsVariantChoice && removeDeleteScope == DeleteVideoFileScope.DanmakuOnly ->
                        "将仅删除带弹幕视频，任务记录与原视频都会保留。"
                    effectiveKeepRecord ->
                        "将仅删除本地文件，任务记录会保留在已完成列表中（可随时重新下载）。"
                    removePermanent -> "将永久删除选中的已完成记录，不会放入回收站。"
                    else -> "将把选中的已完成记录移入回收站，可在设置 → 回收站中随时恢复。"
                }
                SaltDialog(
                    onDismissRequest = { removeIds = emptySet() },
                    title = {
                        SmoothRollingDialogText(
                            text = dialogTitleText,
                            label = "removeDialogTitle",
                        )
                    },
                    text = {
                        removalStep.AnimatedContent { confirmed ->
                            Column {
                                if (confirmed != null) {
                                    if (confirmed.keepRecord) {
                                        val fileCount = confirmed.localFiles.values.flatten().toSet().size
                                        Text(
                                            "将保留全部 ${confirmed.completedIds.size} 条已完成记录，仅永久删除 $fileCount 个本地文件，无法恢复！",
                                            color = saltColors().error,
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                    } else {
                                        Text(
                                            if (confirmed.permanent) {
                                                "即将永久移除全部 ${confirmed.completedIds.size} 条已完成记录，无法恢复。"
                                            } else {
                                                "即将把全部 ${confirmed.completedIds.size} 条已完成记录移入回收站。"
                                            },
                                        )
                                        if (confirmed.localFiles.isNotEmpty()) {
                                            val fileCount = confirmed.localFiles.values.flatten().toSet().size
                                            Text(
                                                "且将永久删除 $fileCount 个本地文件，无法恢复！",
                                                color = saltColors().error,
                                                style = MaterialTheme.typography.titleMedium,
                                                modifier = Modifier.padding(top = 10.dp),
                                            )
                                        }
                                    }
                                } else {
                                    SmoothRollingDialogText(
                                        text = summaryText,
                                        label = "removeDialogSummary",
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    val anyDeletable = deletableSummaries.any { it.second.hasOriginal || it.second.hasDanmaku }
                                    if (anyDeletable) {
                                        val fileCount = deletableTargets.values.flatten().toSet().size
                                        val deleteFilesLabel = if (fileCount > 1) {
                                            "同时删除已下载的本地文件（$fileCount 个）"
                                        } else {
                                            "同时删除已下载的本地文件"
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 10.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { changeDeleteLocalFiles(!deleteLocalFiles) }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            SaltCheckbox(checked = deleteLocalFiles, onCheckedChange = ::changeDeleteLocalFiles)
                                            SmoothRollingDialogText(
                                                text = deleteFilesLabel,
                                                label = "removeDeleteFilesLabel",
                                            )
                                        }
                                        DeleteVideoScopeAnimatedPicker(
                                            visible = deleteLocalFiles && needsVariantChoice,
                                            scope = removeDeleteScope,
                                            singleSummary = singleSummary,
                                            onScopeChange = { next ->
                                                if (review == null || reviewedRemoval != review) {
                                                    appHaptics.perform(AppHapticKind.Toggle)
                                                    removeDeleteScope = next
                                                    if (!userToggledKeepRecord) {
                                                        keepRecordOnlyDeleteFiles = next != DeleteVideoFileScope.Both
                                                    }
                                                }
                                            },
                                        )
                                        val keepRecordLabel = if (needsVariantChoice && removeDeleteScope != DeleteVideoFileScope.Both) {
                                            "保留任务记录（仅删除所选文件）"
                                        } else {
                                            "仅删本地文件，保留任务记录"
                                        }
                                        AnimatedVisibility(
                                            visible = canKeepRecord,
                                            enter = expandVertically(
                                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
                                                expandFrom = Alignment.Top,
                                            ) + fadeIn(tween(180, easing = FastOutSlowInEasing)),
                                            exit = shrinkVertically(
                                                animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
                                                shrinkTowards = Alignment.Top,
                                            ) + fadeOut(tween(130, easing = FastOutSlowInEasing)),
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 10.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable {
                                                        if (review == null || reviewedRemoval != review) {
                                                            appHaptics.perform(AppHapticKind.Toggle)
                                                            userToggledKeepRecord = true
                                                            keepRecordOnlyDeleteFiles = !keepRecordOnlyDeleteFiles
                                                        }
                                                    }
                                                    .padding(vertical = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                SaltCheckbox(
                                                    checked = keepRecordOnlyDeleteFiles,
                                                    onCheckedChange = { checked ->
                                                        if (review == null || reviewedRemoval != review) {
                                                            appHaptics.perform(AppHapticKind.Toggle)
                                                            userToggledKeepRecord = true
                                                            keepRecordOnlyDeleteFiles = checked
                                                        }
                                                    },
                                                )
                                                SmoothRollingDialogText(
                                                    text = keepRecordLabel,
                                                    label = "removeKeepRecordLabel",
                                                )
                                            }
                                        }
                                    }
                                    AnimatedVisibility(
                                        visible = completedTargets.isNotEmpty() && !effectiveKeepRecord,
                                        enter = expandVertically(
                                            animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
                                            expandFrom = Alignment.Top,
                                        ) + fadeIn(tween(180, easing = FastOutSlowInEasing)),
                                        exit = shrinkVertically(
                                            animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
                                            shrinkTowards = Alignment.Top,
                                        ) + fadeOut(tween(130, easing = FastOutSlowInEasing)),
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(top = 10.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { changeRemovePermanent(!removePermanent) }
                                                .padding(vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            SaltCheckbox(checked = removePermanent, onCheckedChange = ::changeRemovePermanent)
                                            Text("永久删除，不放进回收站")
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
                                val latestSummaries = if (removeRecordOnly) {
                                    emptyList()
                                } else {
                                    CompletedVideoFiles.summarizeDeletable(latestTargets, completedFileStates, completedFileSizes)
                                }
                                val latestFiles = if (deleteLocalFiles) {
                                    CompletedVideoFiles.resolveUrisToDelete(latestSummaries, removeDeleteScope)
                                } else emptyMap()
                                val latestKeepRecord = deleteLocalFiles && latestTargets.isNotEmpty() && latestFiles.isNotEmpty() && keepRecordOnlyDeleteFiles
                                val latestRequiresReview = latestCompleted.isNotEmpty() && latestTargets.size == latestCompleted.size &&
                                    (!latestKeepRecord || removeDeleteScope == DeleteVideoFileScope.Both)
                                if (requiresReview != latestRequiresReview || latestFiles != filesToDelete ||
                                    latestKeepRecord != effectiveKeepRecord ||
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
                                val moveToBin = !removePermanent
                                val scopeSnapshot = removeDeleteScope
                                val hadBothVariants = needsVariantChoice
                                dismissWithAnimation {
                                    removeIds = emptySet()
                                    scope.launch {
                                        try {
                                            if (effectiveKeepRecord) {
                                                val (deletedCount, failedDeletes) = DownloadActions.deleteLocalFilesOnly(
                                                    context = this@MainActivity,
                                                    entries = latestTargets,
                                                    approvedUrisByEntryId = filesToDelete,
                                                )
                                                completedFileRevision++
                                                if (targetIds.size > 1 || completedSelectionMode) {
                                                    selectedCompleted = selectedCompleted - targetIds
                                                    if (selectedCompleted.isEmpty()) completedSelectionMode = false
                                                }
                                                if (failedDeletes > 0) {
                                                    message = "已保留记录，删除 $deletedCount 个文件，另有 $failedDeletes 个未能删除。"
                                                    messageIsError = true
                                                } else if (deletedCount > 0) {
                                                    message = when {
                                                        hadBothVariants && scopeSnapshot == DeleteVideoFileScope.OriginalOnly ->
                                                            "已删除原视频，记录已更新为弹幕版视频"
                                                        hadBothVariants && scopeSnapshot == DeleteVideoFileScope.DanmakuOnly ->
                                                            "已删除弹幕版视频，保留原视频与记录"
                                                        else -> "已删除 $deletedCount 个本地文件，任务记录已保留"
                                                    }
                                                    messageIsError = false
                                                }
                                                return@launch
                                            }
                                            val (changed, failedDeletes) = withContext(Dispatchers.IO) {
                                                var changed = 0
                                                var missed = 0
                                                val targets = currentEntries.filter { it.id in targetIds }
                                                val lastOwnerForUri = HashMap<String, String>()
                                                for (entry in targets) {
                                                    for (uri in filesToDelete[entry.id].orEmpty()) {
                                                        lastOwnerForUri[uri] = entry.id
                                                    }
                                                }
                                                for (entry in targets) {
                                                    val uris = filesToDelete[entry.id].orEmpty()
                                                        .filter { lastOwnerForUri[it] == entry.id }
                                                    when (DownloadActions.remove(this@MainActivity, entry, uris, moveToRecycleBin = moveToBin)) {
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
                                            } else if (completedTargets.isNotEmpty() && moveToBin) {
                                                message = if (targetIds.size > 1) "已将 ${targetIds.size} 条记录移入回收站" else "已移入回收站"
                                                messageIsError = false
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
                                effectiveKeepRecord -> Text("仅删文件", color = saltColors().error)
                                removePermanent -> Text("永久删除", color = saltColors().error)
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

            if (recycleBinDeleteIds.isNotEmpty()) {
                val targets = remember(recycleBinDeleteIds, recycledRows) {
                    recycledRows.filter { it.entry.id in recycleBinDeleteIds }
                }
                LaunchedEffect(targets) {
                    val uncheckedUris = targets.asSequence()
                        .flatMap { sequenceOf(it.entry.uri, it.entry.danmakuVideoUri) }
                        .filterNotNull()
                        .filter { it.isNotBlank() && it !in completedFileStates }
                        .distinct()
                    uncheckedUris.chunked(12).forEach { batch ->
                        val inspections = coroutineScope {
                            batch.map { uri -> async { uri to completedFileProbe.inspect(uri) } }.awaitAll()
                        }
                        for ((uri, insp) in inspections) {
                            completedFileStates[uri] = insp.state
                            if (insp.sizeBytes != null) completedFileSizes[uri] = insp.sizeBytes
                        }
                    }
                }
                var binDeleteScope by remember(recycleBinDeleteIds) { mutableStateOf(DeleteVideoFileScope.Both) }
                val deletableSummaries = CompletedVideoFiles.summarizeDeletable(
                    entries = targets.map { it.entry },
                    states = completedFileStates,
                    sizes = completedFileSizes,
                    requireExplicitAvailable = true,
                )
                val needsVariantChoice = CompletedVideoFiles.needsVariantChoice(deletableSummaries)
                val singleSummary = deletableSummaries.singleOrNull()?.second
                val deletableUris = CompletedVideoFiles.resolveUrisToDelete(deletableSummaries, binDeleteScope)
                    .values.flatten().toSet()
                SaltDialog(
                    onDismissRequest = { recycleBinDeleteIds = emptySet() },
                    title = { Text(if (targets.size > 1) "彻底删除 ${targets.size} 条记录？" else "彻底删除此记录？") },
                    text = {
                        Column {
                            Text("将从回收站永久删除记录，删除后无法恢复。")
                            if (deletableSummaries.any { it.second.hasOriginal || it.second.hasDanmaku }) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { recycleBinDeleteFiles = !recycleBinDeleteFiles }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SaltCheckbox(
                                        checked = recycleBinDeleteFiles,
                                        onCheckedChange = { recycleBinDeleteFiles = it },
                                    )
                                    SmoothRollingDialogText(
                                        text = if (deletableUris.size > 1) "同时删除仍保留的本地文件（${deletableUris.size} 个）" else "同时删除仍保留的本地文件",
                                        label = "binDeleteCount",
                                    )
                                }
                                DeleteVideoScopeAnimatedPicker(
                                    visible = recycleBinDeleteFiles && needsVariantChoice,
                                    scope = binDeleteScope,
                                    singleSummary = singleSummary,
                                    onScopeChange = {
                                        appHaptics.perform(AppHapticKind.Toggle)
                                        binDeleteScope = it
                                    },
                                )
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            onClick = {
                                val ids = recycleBinDeleteIds
                                val approvedUris = if (recycleBinDeleteFiles) deletableUris else emptySet()
                                dismissWithAnimation {
                                    recycleBinDeleteIds = emptySet()
                                    scope.launch {
                                        val (removed, failedFiles) = DownloadActions.deleteRecycled(this@MainActivity, ids, approvedUris)
                                        selectedRecycled = selectedRecycled - ids
                                        if (selectedRecycled.isEmpty()) recycleBinSelectionMode = false
                                        if (failedFiles > 0) {
                                            message = "已彻底删除 $removed 条记录，有 $failedFiles 个本地文件未能删除。"
                                            messageIsError = true
                                        } else if (removed > 0) {
                                            message = "已彻底删除 $removed 条回收站记录"
                                            messageIsError = false
                                        }
                                    }
                                }
                            },
                        ) { Text("彻底删除", color = saltColors().error) }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { recycleBinDeleteIds = emptySet() } }) { Text("取消") }
                    },
                )
            }

            postBurnConfirmEntry?.let { confirmEntry ->
                SaltDialog(
                    onDismissRequest = { postBurnConfirmEntry = null },
                    title = { Text("合成弹幕视频") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = confirmEntry.item.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                            )
                            SaltSegmentedControl(
                                options = listOf("new" to "创建新视频", "overwrite" to "覆盖原视频"),
                                selectedValue = if (postBurnOverwrite) "overwrite" else "new",
                                onSelect = { value ->
                                    appHaptics.perform(AppHapticKind.Toggle)
                                    postBurnOverwrite = value == "overwrite"
                                },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            AnimatedContent(
                                targetState = postBurnOverwrite,
                                transitionSpec = {
                                    (fadeIn(tween(170)) + slideInVertically(tween(190)) { if (targetState) it / 4 else -it / 4 })
                                        .togetherWith(fadeOut(tween(120)))
                                },
                                label = "postBurnModeHint",
                            ) { overwrite ->
                                Text(
                                    text = if (overwrite) {
                                        "将直接替换原视频文件，不占用双份空间（覆盖后不可撤销）。"
                                    } else {
                                        "保留原视频，另存为带「[弹幕].mp4」后缀的新文件。"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (overwrite) saltColors().error else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable {
                                        appHaptics.perform(AppHapticKind.Toggle)
                                        postBurnIncludeBvid = !postBurnIncludeBvid
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SaltCheckbox(
                                    checked = postBurnIncludeBvid,
                                    onCheckedChange = {
                                        appHaptics.perform(AppHapticKind.Toggle)
                                        postBurnIncludeBvid = it
                                    },
                                )
                                Text("片头叠加原视频 BV 号弹幕", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            onClick = {
                                val target = confirmEntry
                                val includeBvid = postBurnIncludeBvid
                                val overwrite = postBurnOverwrite
                                dismissWithAnimation {
                                    postBurnConfirmEntry = null
                                    if (postBurnJob == null) {
                                        postBurnEntry = target
                                        postBurnProgress = 0f
                                        postBurnStatus = "正在准备弹幕合成…"
                                        postBurnJob = scope.launch {
                                            try {
                                                BiliApplication.engine.postBurnDanmakuToCompleted(
                                                    entry = target,
                                                    showBvidIntroOverride = includeBvid,
                                                    overwriteOriginal = overwrite,
                                                ) { frac, statusText ->
                                                    scope.launch(Dispatchers.Main.immediate) {
                                                        postBurnProgress = frac
                                                        postBurnStatus = statusText
                                                    }
                                                }
                                                completedFileRevision++
                                                message = if (overwrite) {
                                                    "已用带弹幕视频覆盖原文件"
                                                } else {
                                                    "已合成带弹幕视频（后缀 [弹幕].mp4）"
                                                }
                                                messageIsError = false
                                            } catch (e: CancellationException) {
                                                message = "已取消弹幕合成"
                                                messageIsError = false
                                            } catch (e: Exception) {
                                                message = if (e is BiliException) e.message.orEmpty() else "合成弹幕视频失败，请重试。"
                                                messageIsError = true
                                            } finally {
                                                postBurnEntry = null
                                                postBurnJob = null
                                            }
                                        }
                                    }
                                }
                            },
                        ) {
                            Text(
                                text = if (postBurnOverwrite) "覆盖并合成" else "开始合成",
                                color = if (postBurnOverwrite) saltColors().error else MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { postBurnConfirmEntry = null } }) { Text("取消") }
                    },
                )
            }

            if (postBurnEntry != null) {
                SaltDialog(
                    onDismissRequest = { /* Keep open until cancelled or completed */ },
                    title = { Text("合成弹幕视频") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = postBurnEntry?.item?.title.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                            )
                            SaltDualStageProgressBar(
                                progressProvider = { postBurnProgress },
                                isSecondStage = true,
                                height = 6.dp,
                                showShimmer = true,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = postBurnStatus.ifBlank { "正在硬件烧录弹幕…" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${(postBurnProgress.coerceIn(0f, 1f) * 100f).toInt()}%",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        SaltTextButton(onClick = { postBurnJob?.cancel() }) { Text("取消合成") }
                    },
                )
            }

            if (showAppUpdateDialog) {
                val available = appUpdateState as? AppUpdateCheckState.UpdateAvailable
                if (available == null) {
                    showAppUpdateDialog = false
                } else {
                    InAppUpdateDialog(
                        available = available,
                        onDismiss = { showAppUpdateDialog = false },
                        onOpenReleasePage = { releaseUrl ->
                            runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, releaseUrl.toUri()))
                            }.onFailure {
                                message = "无法打开浏览器，请手动访问 GitHub Releases。"
                                messageIsError = true
                            }
                        },
                    )
                }
            }

            if (confirmClearRecycleBin) {
                LaunchedEffect(recycledRows) {
                    val uncheckedUris = recycledRows.asSequence()
                        .flatMap { sequenceOf(it.entry.uri, it.entry.danmakuVideoUri) }
                        .filterNotNull()
                        .filter { it.isNotBlank() && it !in completedFileStates }
                        .distinct()
                    uncheckedUris.chunked(12).forEach { batch ->
                        val inspections = coroutineScope {
                            batch.map { uri -> async { uri to completedFileProbe.inspect(uri) } }.awaitAll()
                        }
                        for ((uri, insp) in inspections) {
                            completedFileStates[uri] = insp.state
                            if (insp.sizeBytes != null) completedFileSizes[uri] = insp.sizeBytes
                        }
                    }
                }
                var clearBinDeleteScope by remember(confirmClearRecycleBin) { mutableStateOf(DeleteVideoFileScope.Both) }
                val deletableSummaries = CompletedVideoFiles.summarizeDeletable(
                    entries = recycledRows.map { it.entry },
                    states = completedFileStates,
                    sizes = completedFileSizes,
                    requireExplicitAvailable = true,
                )
                val needsVariantChoice = CompletedVideoFiles.needsVariantChoice(deletableSummaries)
                val deletableUris = CompletedVideoFiles.resolveUrisToDelete(deletableSummaries, clearBinDeleteScope)
                    .values.flatten().toSet()
                SaltDialog(
                    onDismissRequest = { confirmClearRecycleBin = false },
                    title = { Text("清空回收站？") },
                    text = {
                        Column {
                            Text(
                                "将永久清空回收站中的全部 ${recycledRows.size} 条记录，操作无法撤销。",
                                color = saltColors().error,
                            )
                            if (deletableSummaries.any { it.second.hasOriginal || it.second.hasDanmaku }) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { recycleBinDeleteFiles = !recycleBinDeleteFiles }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SaltCheckbox(
                                        checked = recycleBinDeleteFiles,
                                        onCheckedChange = { recycleBinDeleteFiles = it },
                                    )
                                    SmoothRollingDialogText(
                                        text = "同时删除仍保留的本地文件（${deletableUris.size} 个）",
                                        label = "clearBinDeleteCount",
                                    )
                                }
                                DeleteVideoScopeAnimatedPicker(
                                    visible = recycleBinDeleteFiles && needsVariantChoice,
                                    scope = clearBinDeleteScope,
                                    singleSummary = null,
                                    onScopeChange = {
                                        appHaptics.perform(AppHapticKind.Toggle)
                                        clearBinDeleteScope = it
                                    },
                                )
                            }
                        }
                    },
                    confirmButton = {
                        SaltTextButton(
                            enabled = recycledRows.isNotEmpty(),
                            onClick = {
                                val approvedUris = if (recycleBinDeleteFiles) deletableUris else emptySet()
                                dismissWithAnimation {
                                    confirmClearRecycleBin = false
                                    scope.launch {
                                        val (removed, failedFiles) = DownloadActions.clearRecycleBin(this@MainActivity, approvedUris)
                                        exitRecycleBinSelection()
                                        if (failedFiles > 0) {
                                            message = "已清空 $removed 条回收站记录，有 $failedFiles 个本地文件未能删除。"
                                            messageIsError = true
                                        } else if (removed > 0) {
                                            message = "已清空回收站（共 $removed 条）"
                                            messageIsError = false
                                        }
                                    }
                                }
                            },
                        ) { Text("确认清空", color = saltColors().error) }
                    },
                    dismissButton = {
                        SaltTextButton(onClick = { dismissWithAnimation { confirmClearRecycleBin = false } }) { Text("取消") }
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
            val audioPlayer = remember { InAppAudioPlayerController(applicationContext) }
            DisposableEffect(audioPlayer) {
                onDispose { audioPlayer.release() }
            }
            fun openFileExternally(entry: DownloadEntry) {
                withCompletedFile(entry) {
                    val uri = entry.uri?.toUri() ?: return@withCompletedFile
                    runCatching {
                        val viewIntent = Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, entry.mime)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        startActivity(
                            if (entry.isAudioFile) Intent.createChooser(viewIntent, "选择应用播放")
                            else viewIntent,
                        )
                    }.onFailure { message = "没有可打开该文件的应用，或文件已被移除。"; messageIsError = true }
                }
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
                onLoadCollectionAssets = { item ->
                    if (item.usesBridge && !components.state.value.ready) {
                        throw BiliException("请先在设置中下载媒体解析组件。", BiliErrorKind.YoutubeComponent)
                    }
                    when {
                        item.externalPlatform != null -> {
                            val link = BridgeLink.sourceOf(item)
                            youtube.resolve(link).items
                        }
                        item.x != null -> {
                            youtube.xPost(XLink(item.x.postId)).items
                        }
                        else -> listOf(item)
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
                    currentTab == 3 && settingsSubPage == "RecycleBin" && recycleBinSelectionMode -> "RecycleBinBatch"
                    currentTab == 3 && settingsSubPage != "Overview" -> "Hidden"
                    else -> "Nav"
                }
                var barHeightPx by remember { mutableIntStateOf(0) }
                var playerBarHeightPx by remember { mutableIntStateOf(0) }
                val densityForPlayer = LocalDensity.current
                val extraPlayerBarPx = if (audioPlayer.currentEntry != null && playerBarHeightPx > 0) {
                    playerBarHeightPx + with(densityForPlayer) { 8.dp.roundToPx() }
                } else 0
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
                val scrubberTouchSignal = remember { ScrubberOutsideTouchSignal() }
                CompositionLocalProvider(LocalScrubberOutsideTouchSignal provides scrubberTouchSignal) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                        .pointerInput(scrubberTouchSignal) {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                                scrubberTouchSignal.onRootDown()
                            }
                        },
                ) {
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
                                0 -> MainTabPage(barHeightPx, extraPlayerBarPx) {
                                    val neteaseReference = homeChosen.firstOrNull { it.netease != null }
                                        ?: media.firstOrNull { it.netease != null }
                                    val neteaseOptions = remember(neteaseReference) {
                                        neteaseReference?.let(NeteaseQuality::variants).orEmpty()
                                    }
                                    val autoDownloadArmed = homeState.pendingQuickIntent == HomeQuickPendingIntent.AutoDownload
                                    val inputMatchesParsed = parsedInput != null && input.trim() == parsedInput?.trim()
                                    val isQuickBusy = pastingClipboard || isLinkParsing ||
                                        (sizeLoading && (autoDownloadArmed || inputMatchesParsed))
                                    val effectiveCachedInput = parsedInput ?: savedLastInput
                                    HomeScreen(
                                        isActive = isActive,
                                        listState = listStates[0],
                                        input = if (searchMode) searchInput else input,
                                        parsedInput = parsedInput,
                                        quickFabEnabled = quickFabEnabled,
                                        quickFabPosition = quickFabPosition,
                                        showQuickClose = !searchMode && media.isNotEmpty() && activeParsedKey != null,
                                        isLinkParsing = isLinkParsing,
                                        isQuickBusy = isQuickBusy,
                                        autoDownloadArmed = autoDownloadArmed,
                                        quickFabPulseTrigger = quickFabPulseTrigger,
                                        guideExpanded = guideExpanded,
                                        onToggleGuideExpanded = {
                                            guideExpanded = !guideExpanded
                                            prefs.edit { putBoolean("homeGuideExpanded", guideExpanded) }
                                        },
                                        onInputChange = { text ->
                                            if (searchMode) {
                                                if (searchInput != text && searchSubmitted) resetHomeResults()
                                                searchInput = text
                                            } else {
                                                if (input != text) homeState.clearPendingQuickIntent()
                                                input = text
                                            }
                                        },
                                        search = HomeSearchContent(
                                            active = searchMode,
                                            kind = searchKind,
                                            collections = searchCollections,
                                            expandedTitle = expandedSearchCollection?.let {
                                                if (searchKind == NeteaseSearchKind.Artist) "${it.title} 热门歌曲" else it.title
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
                                        loading = effectiveLoading,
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
                                        onCompressVideos = onCompressVideos,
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
                                        canDownload = homeCanDownload,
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
                                        onCancelParse = ::cancelActiveParse,
                                        onImportLinkFile = { linkFilePicker.launch(arrayOf("text/plain", "application/octet-stream")) },
                                        importingLinkFile = importingFile,
                                        remainingImportedLinks = remainingImportedLinks.size,
                                        onParseImportedBatch = { parseImportedBatch(remainingImportedLinks) },
                                        onPaste = { clipboardText().firstOrNull()?.let { input = it } },
                                        onQuickFabClick = {
                                            val decision = HomeQuickPipeline.decideTap(
                                                HomeQuickTapContext(
                                                    inputBlank = input.isBlank(),
                                                    pasting = pastingClipboard,
                                                    preparingParse = preparingLinkParse,
                                                    parsing = homeState.isLinkParsing,
                                                    estimating = sizeLoading,
                                                    canDownload = homeCanDownload,
                                                    inputMatchesParsed = inputMatchesParsed,
                                                    pendingIntent = homeState.pendingQuickIntent,
                                                ),
                                            )
                                            when (decision) {
                                                HomeQuickTapDecision.StartPaste -> {
                                                    val before = input
                                                    val texts = clipboardText()
                                                    clipboardJob?.cancel()
                                                    pastingClipboard = true
                                                    clipboardJob = scope.launch {
                                                        try {
                                                            val link = withContext(Dispatchers.Default) {
                                                                texts.asReversed().firstNotNullOfOrNull { Links.clipboardLinks(it).lastOrNull() }
                                                            }
                                                            if (input != before || currentTab != 0 || searchMode || isLinkParsing) {
                                                                homeState.clearPendingQuickIntent()
                                                                return@launch
                                                            }
                                                            message = if (link == null) "剪贴板中没有可解析的链接。" else ""
                                                            messageIsError = false
                                                            if (link == null) {
                                                                homeState.clearPendingQuickIntent()
                                                                return@launch
                                                            }
                                                            input = link
                                                            appHaptics.perform(AppHapticKind.Confirm)
                                                            when (homeState.pendingQuickIntent) {
                                                                HomeQuickPendingIntent.AutoParse -> {
                                                                    homeState.clearPendingQuickIntent()
                                                                    parseLinks()
                                                                }
                                                                HomeQuickPendingIntent.AutoDownload -> {
                                                                    homeState.armedAutoDownloadKey = null
                                                                    parseLinks()
                                                                }
                                                                HomeQuickPendingIntent.None -> Unit
                                                            }
                                                        } finally {
                                                            if (clipboardJob === coroutineContext[Job]) {
                                                                pastingClipboard = false
                                                            }
                                                        }
                                                    }
                                                }
                                                HomeQuickTapDecision.BufferAutoParse -> {
                                                    homeState.pendingQuickIntent = HomeQuickPendingIntent.AutoParse
                                                    quickFabPulseTrigger++
                                                }
                                                HomeQuickTapDecision.StartParse -> parseLinks()
                                                HomeQuickTapDecision.ArmAutoDownload -> {
                                                    homeState.pendingQuickIntent = HomeQuickPendingIntent.AutoDownload
                                                    homeState.armedAutoDownloadKey = homeState.inFlightParseKey
                                                        ?: activeParsedKey?.takeIf { inputMatchesParsed }
                                                    quickFabPulseTrigger++
                                                }
                                                HomeQuickTapDecision.StartDownload -> downloadCurrentHomeSelection()
                                                HomeQuickTapDecision.AlreadyArmedFeedback -> {
                                                    quickFabPulseTrigger++
                                                }
                                            }
                                        },
                                        onCancelAutoDownload = {
                                            homeState.clearPendingQuickIntent()
                                        },
                                        onSelectAll = {
                                            val osuSeen = HashSet<String>()
                                            selected = media.mapNotNull { item ->
                                                if (item.x?.available == false) return@mapNotNull null
                                                if (item.externalPlatform == BridgePlatform.Osu) {
                                                    val key = item.sourceUrl ?: item.title
                                                    if (!osuSeen.add(key)) return@mapNotNull null
                                                }
                                                item.id
                                            }.toSet()
                                        },
                                        onSelectNone = { selected = emptySet() },
                                        onCloseResults = ::closeHomeResults,
                                        onToggleItem = { id, checked -> selected = if (checked) selected + id else selected - id },
                                        onSwitchAssetGroup = { groupIds, targetId ->
                                            selected = (selected - groupIds) + targetId
                                        },
                                        onRenameItem = { item, initial -> renameId = item.id; renameText = initial },
                                        onDownloadSelected = { downloadCurrentHomeSelection() },
                                        biliDanmakuFormat = biliDanmakuFormat,
                                        includeRegularDanmaku = homeIncludeRegularDanmaku,
                                        includeAdvancedDanmaku = homeIncludeAdvancedDanmaku,
                                        includeBvidIntro = homeIncludeBvidIntro,
                                        onExpandDanmakuSplit = {
                                            homeIncludeRegularDanmaku = true
                                            homeIncludeAdvancedDanmaku = danmakuStyle.includeAdvancedDanmaku
                                        },
                                        onToggleRegularDanmaku = {
                                            homeIncludeRegularDanmaku = !homeIncludeRegularDanmaku
                                        },
                                        onToggleAdvancedDanmaku = {
                                            homeIncludeAdvancedDanmaku = !homeIncludeAdvancedDanmaku
                                        },
                                        onIncludeBvidIntroChange = { homeIncludeBvidIntro = it },
                                        compressVideo = homeCompressVideo,
                                        compressVideoPreset = homeCompressPreset,
                                        onToggleCompressVideo = { homeCompressVideo = !homeCompressVideo },
                                        onSelectCompressVideoPreset = { homeCompressPresetName = it.name },
                                        scrubberStyle = quickScrubberStyle,
                                        scrubberKeepOpen = quickScrubberKeepOpen,
                                    )
                                }

                                1, 2 -> MainTabPage(barHeightPx, extraPlayerBarPx) {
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
                                            if (action == QueueBatchAction.ClearCompleted) askClearCompleted()
                                            else applyQueueBatch(action)
                                        },
                                        downloadMetrics = downloadMetrics,
                                        completedFileStates = completedFileStates,
                                        completedFileSizes = completedFileSizes,
                                        completedFileRevision = completedFileRevision,
                                        scrubberStyle = quickScrubberStyle,
                                        scrubberKeepOpen = quickScrubberKeepOpen,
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
                                            if (entry.isAudioFile) {
                                                withCompletedFile(entry) {
                                                    audioPlayer.play(entry)
                                                }
                                            } else {
                                                openFileExternally(entry)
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
                                        onPostBurnDanmaku = { entry ->
                                            if (postBurnJob == null) {
                                                postBurnIncludeBvid = danmakuStyle.showSourceBvidIntro
                                                postBurnOverwrite = false
                                                postBurnConfirmEntry = entry
                                            }
                                        },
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

                                else -> MainTabPage(barHeightPx, extraPlayerBarPx) { SettingsScreen(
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
                                    visualPerformance = visualPerformance,
                                    autoJumpQueueOnDownload = autoJumpQueueOnDownload,
                                    autoJumpCompletedOnFinish = autoJumpCompletedOnFinish,
                                    quickFabEnabled = quickFabEnabled,
                                    quickFabPosition = quickFabPosition,
                                    quickScrubberStyle = quickScrubberStyle,
                                    quickScrubberKeepOpen = quickScrubberKeepOpen,
                                    preciseSliderStep = preciseSliderStep,
                                    hapticFeedbackLevel = hapticFeedbackLevel,
                                    expandRelated = expand,
                                    detectClipboard = detect,
                                    xGrouped = xGrouped,
                                    autoCollectionDirectory = autoCollectionDirectory,
                                    saveNeteaseLyrics = saveNeteaseLyrics,
                                    embedNeteaseLyrics = embedNeteaseLyrics,
                                    downloadVideoSubtitles = downloadVideoSubtitles,
                                    biliDanmakuFormat = biliDanmakuFormat,
                                    danmakuStyle = danmakuStyle,
                                    downloadPerformance = BiliApplication.engine.performanceSettings.collectAsStateWithLifecycle().value,
                                    networkSettings = BiliApplication.networkSettings.values.collectAsStateWithLifecycle().value,
                                    directory = directory,
                                    namingDraft = namingDraft,
                                    onLogin = { launchLogin(LoginPlatform.Bilibili) },
                                    onRefreshBiliAccount = {
                                        scope.launch {
                                            try {
                                                val nav = BiliApplication.api.api("https://api.bilibili.com/x/web-interface/nav")
                                                val loggedIn = nav.optBoolean("isLogin")
                                                message = if (loggedIn) {
                                                    "Bilibili 登录状态正常（${nav.optString("uname").ifBlank { "已登录" }}）"
                                                } else {
                                                    "登录后可下载高画质与大会员视频"
                                                }
                                                messageIsError = false
                                            } catch (e: CancellationException) {
                                                throw e
                                            } catch (e: Exception) {
                                                message = if (e is BiliException) e.message.orEmpty() else "暂时无法验证登录状态，请检查网络。"
                                                messageIsError = true
                                            }
                                        }
                                    },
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
                                    douyinAccount = douyinAccount,
                                    xhsAccount = xhsAccount,
                                    instagramAccount = instagramAccount,
                                    pixivAccount = pixivAccount,
                                    osuAccount = osuAccount,
                                    niconicoAccount = niconicoAccount,
                                    facebookAccount = facebookAccount,
                                    tiktokAccount = tiktokAccount,
                                    twitchAccount = twitchAccount,
                                    redditAccount = redditAccount,
                                    bandcampAccount = bandcampAccount,
                                    onLoginNetease = { launchLogin(LoginPlatform.Netease) },
                                    onImportNeteaseCookies = { importNeteaseCookies() },
                                    onClearNeteaseSession = {
                                        BiliApplication.netease.logout()
                                        invalidateParseCache()
                                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                                        message = "网易云账号已退出"; messageIsError = false
                                    },
                                    onLoginExternal = { platform ->
                                        val target = when (platform) {
                                            BridgePlatform.Douyin -> LoginPlatform.Douyin
                                            BridgePlatform.Xiaohongshu -> LoginPlatform.Xiaohongshu
                                            BridgePlatform.Instagram -> LoginPlatform.Instagram
                                            BridgePlatform.Pixiv -> LoginPlatform.Pixiv
                                            BridgePlatform.Osu -> LoginPlatform.Osu
                                            BridgePlatform.NicoNico -> LoginPlatform.NicoNico
                                            BridgePlatform.Facebook -> LoginPlatform.Facebook
                                            BridgePlatform.TikTok -> LoginPlatform.TikTok
                                            BridgePlatform.Twitch -> LoginPlatform.Twitch
                                            BridgePlatform.Reddit -> LoginPlatform.Reddit
                                            BridgePlatform.Bandcamp -> LoginPlatform.Bandcamp
                                            else -> null
                                        }
                                        if (target != null) launchLogin(target)
                                    },
                                    onImportExternalCookies = { platform -> importExternalCookieFile(platform) },
                                    onClearExternalSession = { platform ->
                                        youtube.externalSession(platform)?.clear()
                                        invalidateParseCache()
                                        sizeCache.clear(); audioCache.clear(); detailAttempt++
                                        message = "${platform.label} 会话已移除"; messageIsError = false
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
                                        visualPerformance = visualPerformance.copy(navRealtimeBlur = checked)
                                        VisualPerformanceSettings.save(prefs, visualPerformance)
                                    },
                                    onVisualPerformanceChange = { updated ->
                                        visualPerformance = updated
                                        navRealtimeBlur = updated.navRealtimeBlur
                                        VisualPerformanceSettings.save(prefs, updated)
                                    },
                                    onResetNavAnim = {
                                        navFollowSpeed = 22.5f
                                        navBounciness = 0.20f
                                        navLiquidDeform = 1.15f
                                        navDockPressScale = 1.04f
                                        prefs.edit {
                                            putFloat("navFollowSpeed", navFollowSpeed)
                                            putFloat("navBounciness", navBounciness)
                                            putFloat("navLiquidDeform", navLiquidDeform)
                                            putFloat("navDockPressScale", navDockPressScale)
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
                                    onQuickScrubberStyleChange = { style ->
                                        quickScrubberStyle = style
                                        prefs.edit { putString(QuickScrubberStyle.PREF_KEY, style.key) }
                                    },
                                    onQuickScrubberKeepOpenChange = { keep ->
                                        quickScrubberKeepOpen = keep
                                        prefs.edit { putBoolean(QuickScrubberStyle.KEEP_OPEN_PREF_KEY, keep) }
                                    },
                                    onPreciseSliderStepChange = { checked ->
                                        preciseSliderStep = checked
                                        prefs.edit { putBoolean("preciseSliderStep", checked) }
                                    },
                                    onHapticFeedbackLevelChange = { level ->
                                        hapticFeedbackLevel = level
                                        prefs.edit { putString("hapticFeedbackLevel", level.key) }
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
                                        if (format != BiliDanmakuFormat.Off) {
                                            homeIncludeRegularDanmaku = true
                                            homeIncludeAdvancedDanmaku = danmakuStyle.includeAdvancedDanmaku
                                        } else {
                                            homeIncludeRegularDanmaku = false
                                            homeIncludeAdvancedDanmaku = false
                                        }
                                        prefs.edit { putString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, format.setting) }
                                    },
                                    onDanmakuStyleChange = { updated ->
                                        val normalized = updated.normalized()
                                        if (normalized.showSourceBvidIntro != danmakuStyle.showSourceBvidIntro) {
                                            homeIncludeBvidIntro = normalized.showSourceBvidIntro
                                        }
                                        if (normalized.includeAdvancedDanmaku != danmakuStyle.includeAdvancedDanmaku &&
                                            (homeIncludeRegularDanmaku || homeIncludeAdvancedDanmaku)
                                        ) {
                                            homeIncludeAdvancedDanmaku = normalized.includeAdvancedDanmaku
                                        }
                                        danmakuStyle = normalized
                                        DanmakuStyleSettings.save(prefs, normalized)
                                    },
                                    onConcurrentDownloadsChange = { count ->
                                        BiliApplication.engine.configureDownloads { it.copy(concurrentDownloads = count) }
                                    },
                                    onDownloadThreadsChange = { threads ->
                                        BiliApplication.engine.configureDownloads { it.copy(downloadThreadsPerTask = threads) }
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
                                    onResetAppearancePage = {
                                        theme = "Default"
                                        accent = "Pink"
                                        listDensity = "Standard"
                                        pageAnimStyle = "SharedAxis"
                                        pageAnimDurationMs = 340
                                        pageAnimDamping = 0.90f
                                        pageAnimIntensity = 1.0f
                                        subPageAnimStyle = SubPageAnimationSettings.DEFAULT_STYLE
                                        subPageAnimDurationMs = SubPageAnimationSettings.DEFAULT_DURATION_MS
                                        subPageAnimDamping = SubPageAnimationSettings.DEFAULT_DAMPING
                                        subPageAnimIntensity = SubPageAnimationSettings.DEFAULT_INTENSITY
                                        navFollowSpeed = 22.5f
                                        navBounciness = 0.20f
                                        navLiquidDeform = 1.15f
                                        navDockPressScale = 1.04f
                                        visualPerformance = VisualPerformanceSettings.DEFAULT
                                        navRealtimeBlur = visualPerformance.navRealtimeBlur
                                        quickFabEnabled = true
                                        quickFabPosition = "Right"
                                        quickScrubberStyle = QuickScrubberStyle.Linear
                                        quickScrubberKeepOpen = QuickScrubberStyle.DEFAULT_KEEP_OPEN
                                        preciseSliderStep = false
                                        hapticFeedbackLevel = HapticFeedbackLevel.DEFAULT
                                        VisualPerformanceSettings.save(prefs, visualPerformance)
                                        prefs.edit {
                                            putString("theme", theme)
                                            putString("accent", accent)
                                            putString("listDensity", listDensity)
                                            putString("pageAnimStyle", pageAnimStyle)
                                            putInt("pageAnimDurationMs", pageAnimDurationMs)
                                            putFloat("pageAnimDamping", pageAnimDamping)
                                            putFloat("pageAnimIntensity", pageAnimIntensity)
                                            putString("subPageAnimStyle", subPageAnimStyle)
                                            putInt("subPageAnimDurationMs", subPageAnimDurationMs)
                                            putFloat("subPageAnimDamping", subPageAnimDamping)
                                            putFloat("subPageAnimIntensity", subPageAnimIntensity)
                                            putFloat("navFollowSpeed", navFollowSpeed)
                                            putFloat("navBounciness", navBounciness)
                                            putFloat("navLiquidDeform", navLiquidDeform)
                                            putFloat("navDockPressScale", navDockPressScale)
                                            putBoolean("quickFabEnabled", quickFabEnabled)
                                            putString("quickFabPosition", quickFabPosition)
                                            putString(QuickScrubberStyle.PREF_KEY, quickScrubberStyle.key)
                                            putBoolean(QuickScrubberStyle.KEEP_OPEN_PREF_KEY, quickScrubberKeepOpen)
                                            putBoolean("preciseSliderStep", preciseSliderStep)
                                            putString("hapticFeedbackLevel", hapticFeedbackLevel.key)
                                        }
                                        message = "已恢复「外观与交互」默认设置"
                                        messageIsError = false
                                    },
                                    onResetNetworkPage = {
                                        saveNetworkSettings(NetworkSettings.validate(ProxyMode.System, "", ""))
                                        message = "已恢复「网络与代理」默认设置"
                                        messageIsError = false
                                    },
                                    onResetDownloadPage = {
                                        BiliApplication.engine.configureDownloads { DownloadPerformanceSettings() }
                                        directory = null
                                        xGrouped = true
                                        autoCollectionDirectory = false
                                        autoJumpQueueOnDownload = true
                                        autoJumpCompletedOnFinish = false
                                        expand = false
                                        detect = false
                                        saveNeteaseLyrics = false
                                        embedNeteaseLyrics = false
                                        downloadVideoSubtitles = false
                                        biliDanmakuFormat = BiliDanmakuFormat.Off
                                        danmakuStyle = DanmakuStyleSettings.DEFAULT
                                        homeIncludeRegularDanmaku = false
                                        homeIncludeAdvancedDanmaku = false
                                        homeIncludeBvidIntro = danmakuStyle.showSourceBvidIntro
                                        namingTemplate = FileNaming.DEFAULT
                                        namingDraft = FileNaming.DEFAULT
                                        DanmakuStyleSettings.save(prefs, danmakuStyle)
                                        prefs.edit {
                                            remove("directory")
                                            putBoolean("xGrouped", xGrouped)
                                            putBoolean(FileNaming.AUTO_COLLECTION_DIRECTORY_KEY, autoCollectionDirectory)
                                            putBoolean("autoJumpQueueOnDownload", autoJumpQueueOnDownload)
                                            putBoolean("autoJumpCompletedOnFinish", autoJumpCompletedOnFinish)
                                            putBoolean("expandRelated", expand)
                                            putBoolean("detect", detect)
                                            putBoolean(DownloadExtraPreferences.SAVE_NETEASE_LYRICS, saveNeteaseLyrics)
                                            putBoolean(DownloadExtraPreferences.EMBED_NETEASE_LYRICS, embedNeteaseLyrics)
                                            putBoolean(DownloadExtraPreferences.DOWNLOAD_VIDEO_SUBTITLES, downloadVideoSubtitles)
                                            putString(DownloadExtraPreferences.BILI_DANMAKU_FORMAT, biliDanmakuFormat.setting)
                                            putString("filenameTemplate", namingTemplate)
                                        }
                                        message = "已恢复「下载与存储」默认设置"
                                        messageIsError = false
                                    },
                                    onCopyLogs = { text, desensitized ->
                                        val cm = getSystemService(ClipboardManager::class.java)
                                        cm?.setPrimaryClip(ClipData.newPlainText("BiliDownload Log", text))
                                        message = if (desensitized) "脱敏日志已复制到剪贴板" else "运行日志已复制到剪贴板"
                                        messageIsError = false
                                    },
                                    appUpdateState = appUpdateState,
                                    onCheckAppUpdate = {
                                        if (appUpdateState is AppUpdateCheckState.Checking) return@SettingsScreen
                                        val existingAvailable = appUpdateState as? AppUpdateCheckState.UpdateAvailable
                                        if (existingAvailable != null) {
                                            showAppUpdateDialog = true
                                            return@SettingsScreen
                                        }
                                        appUpdateState = AppUpdateCheckState.Checking
                                        scope.launch {
                                            val result = AppUpdateChecker.check(
                                                currentVersion = BuildConfig.VERSION_NAME,
                                                supportedAbis = Build.SUPPORTED_ABIS.toList(),
                                            )
                                            appUpdateState = result
                                            when (result) {
                                                is AppUpdateCheckState.UpdateAvailable -> showAppUpdateDialog = true
                                                is AppUpdateCheckState.UpToDate -> {
                                                    message = "当前已是最新版本（v${result.currentVersion}）"
                                                    messageIsError = false
                                                }
                                                is AppUpdateCheckState.Failed -> {
                                                    message = result.message
                                                    messageIsError = true
                                                }
                                                else -> Unit
                                            }
                                        }
                                    },
                                    recycleBinCount = recycledCount,
                                    recycleBinAutoDeleteDays = recycleBinAutoDeleteDays,
                                    recycleBinContent = {
                                        RecycleBinScreen(
                                            isActive = isActive && settingsSubPage == "RecycleBin",
                                            entries = recycledRows,
                                            visible = visibleRecycled,
                                            query = recycleBinQuery,
                                            filter = recycleBinFilter,
                                            autoDeleteDays = recycleBinAutoDeleteDays,
                                            listDensity = listDensity,
                                            quickFabPosition = quickFabPosition,
                                            completedFileStates = completedFileStates,
                                            completedFileSizes = completedFileSizes,
                                            completedFileRevision = completedFileRevision,
                                            scrubberStyle = quickScrubberStyle,
                                            scrubberKeepOpen = quickScrubberKeepOpen,
                                            onCheckCompletedFile = { checkCompletedFile(it) },
                                            selectionMode = recycleBinSelectionMode,
                                            selectedIds = selectedRecycled,
                                            onBack = {
                                                exitRecycleBinSelection()
                                                settingsSubPage = "Overview"
                                            },
                                            onQueryChange = { recycleBinQuery = it },
                                            onFilterChange = { recycleBinFilter = it },
                                            onAutoDeleteDaysChange = { days ->
                                                val normalized = RecycleBinPolicy.normalizeDays(days)
                                                recycleBinAutoDeleteDays = normalized
                                                prefs.edit { putInt(RecycleBinPolicy.PREF_AUTO_DELETE_DAYS, normalized) }
                                                scope.launch {
                                                    val purged = if (normalized > 0) {
                                                        withContext(Dispatchers.IO) { BiliApplication.store.purgeExpiredRecycleBin(normalized) }
                                                    } else 0
                                                    message = if (purged > 0) {
                                                        "已设为${RecycleBinPolicy.autoDeleteLabel(normalized)}，并清理了 $purged 条过期记录"
                                                    } else {
                                                        "回收站自动清理已设为：${RecycleBinPolicy.autoDeleteLabel(normalized)}"
                                                    }
                                                    messageIsError = false
                                                }
                                            },
                                            onEnterSelection = { initialId ->
                                                recycleBinSelectionMode = true
                                                if (initialId != null) selectedRecycled = selectedRecycled + initialId
                                            },
                                            onToggleSelect = { id ->
                                                selectedRecycled = if (id in selectedRecycled) selectedRecycled - id else selectedRecycled + id
                                            },
                                            onExitSelection = ::exitRecycleBinSelection,
                                            onRestore = { recycled ->
                                                scope.launch {
                                                    val count = withContext(Dispatchers.IO) {
                                                        BiliApplication.store.restoreFromRecycleBin(setOf(recycled.entry.id))
                                                    }
                                                    if (count > 0) {
                                                        completedFileRevision++
                                                        message = "已恢复到「已完成」"
                                                        messageIsError = false
                                                    }
                                                }
                                            },
                                            onPermanentDelete = { recycled ->
                                                recycleBinDeleteFiles = false
                                                recycleBinDeleteIds = setOf(recycled.entry.id)
                                            },
                                            onClearAll = {
                                                if (recycledRows.isNotEmpty()) {
                                                    recycleBinDeleteFiles = false
                                                    confirmClearRecycleBin = true
                                                }
                                            },
                                            listState = recycleBinListState,
                                        )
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

                    val showBandcampVerifyAction = failureKind == BiliErrorKind.BandcampVerify.name
                    val showNeteaseLoginAction = failureKind == BiliErrorKind.NeteaseSession.name
                    val showBiliLoginAction = !showNeteaseLoginAction && AuthRecovery.needsLogin(failureKind, BiliApplication.session.state)
                    val showDetailRetryAction = currentTab == 0 && detailRetry && !retryParse
                    val showReparseAction = currentTab == 0 && retryParse
                    val hasBannerActions = failureKind == "XSession" ||
                        failureKind == "YoutubeSession" ||
                        showBandcampVerifyAction ||
                        showNeteaseLoginAction ||
                        showBiliLoginAction ||
                        showDetailRetryAction ||
                        showReparseAction
                    LaunchedEffect(triggerBandcampReparse) {
                        if (triggerBandcampReparse > 0) parseLinks(forceRefresh = true)
                    }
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
                                if (showBandcampVerifyAction) {
                                    SaltTextButton(onClick = {
                                        launchLogin(LoginPlatform.Bandcamp, verifyMode = true, targetUrl = pendingBandcampVerifyUrl)
                                    }) { Text("去验证") }
                                }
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

                    val activeStartupUpdate = startupUpdatePrompt
                    SaltAnimatedAlertBanner(
                        visible = activeStartupUpdate != null && message.isBlank(),
                        message = activeStartupUpdate?.let { "发现新版本 v${it.version}，点击查看更新" }.orEmpty(),
                        isError = false,
                        onDismiss = {
                            activeStartupUpdate?.let { markStartupUpdateDismissed(it.version) }
                        },
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .statusBarsPadding()
                            .zIndex(4f),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        autoDismissMs = 5500L,
                        allowAutoDismissWithActions = true,
                        floating = true,
                        actions = activeStartupUpdate?.let { info ->
                            {
                                SaltTextButton(onClick = {
                                    markStartupUpdateDismissed(info.version)
                                    showAppUpdateDialog = true
                                }) { Text("查看") }
                            }
                        },
                    )

                    val playerBottomOffset = with(LocalDensity.current) {
                        if (bottomBarMode == "Hidden") 12.dp else barHeightPx.toDp() + 8.dp
                    }
                    InAppAudioPlayerBar(
                        controller = audioPlayer,
                        onOpenExternal = ::openFileExternally,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                            .padding(start = 14.dp, end = 14.dp, bottom = playerBottomOffset)
                            .onSizeChanged { if (it.height > 0) playerBarHeightPx = it.height },
                    )

                    if (bottomBarMode != "Hidden") {
                        val navInsetBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(navInsetBottom + 14.dp)
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false).consume()
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            event.changes.forEach { it.consume() }
                                            if (event.changes.none { it.pressed }) break
                                        }
                                    }
                                },
                        )
                    }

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
                                val selectedRows = remember(visibleCompleted, selectedVisible) {
                                    visibleCompleted.filter { it.id in selectedVisible }
                                }
                                val primaryAction = RecycleBinPolicy.resolveCompletedBatchAction(selectedRows, completedFileStates)
                                val hasMissingSelected = primaryAction == CompletedBatchPrimaryAction.RedownloadMissing
                                SaltBatchActionBar(
                                    selectedCount = selectedVisible.size,
                                    allSelected = allSelected,
                                    selectAllEnabled = allIds.isNotEmpty(),
                                    onToggleSelectAll = {
                                        selectedCompleted = if (allSelected) selectedCompleted - allIds else selectedCompleted + allIds
                                    },
                                    primaryLabel = if (hasMissingSelected) "下载缺失项" else "分享",
                                    primaryIconRes = if (hasMissingSelected) R.drawable.ic_download else R.drawable.ic_share,
                                    primaryAccent = hasMissingSelected,
                                    primaryActionKey = primaryAction,
                                    onPrimaryAction = {
                                        if (hasMissingSelected) {
                                            scope.launch {
                                                val missingRows = selectedRows.filter { checkCompletedFile(it) == CompletedFileState.Missing }
                                                if (missingRows.isNotEmpty()) {
                                                    redownloadCompletedBatch(missingRows)
                                                } else {
                                                    message = "所选本地文件均正常，可直接分享。"
                                                    messageIsError = false
                                                }
                                            }
                                        } else {
                                            scope.launch {
                                                try {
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
                                            }
                                        }
                                    },
                                    onBatchDelete = {
                                        if (selectedVisible.isNotEmpty()) askRemove(selectedVisible)
                                    },
                                    backdropLayer = if (navRealtimeBlur) contentBackdropLayer else null,
                                    backdropCoords = contentCoords,
                                    observeBackdrop = observeBackdrop,
                                )
                            }
                            "RecycleBinBatch" -> {
                                val allIds = remember(visibleRecycled) { visibleRecycled.mapTo(HashSet()) { it.entry.id } }
                                val selectedVisible = remember(selectedRecycled, allIds) { selectedRecycled.intersect(allIds) }
                                val allSelected = allIds.isNotEmpty() && selectedVisible.size == allIds.size
                                SaltBatchActionBar(
                                    selectedCount = selectedVisible.size,
                                    allSelected = allSelected,
                                    selectAllEnabled = allIds.isNotEmpty(),
                                    onToggleSelectAll = {
                                        selectedRecycled = if (allSelected) selectedRecycled - allIds else selectedRecycled + allIds
                                    },
                                    primaryLabel = "恢复",
                                    primaryIconRes = R.drawable.ic_refresh,
                                    primaryAccent = true,
                                    primaryActionKey = "recycle_restore",
                                    deleteLabel = "彻底删除",
                                    onPrimaryAction = {
                                        if (selectedVisible.isNotEmpty()) {
                                            scope.launch {
                                                val count = withContext(Dispatchers.IO) {
                                                    BiliApplication.store.restoreFromRecycleBin(selectedVisible)
                                                }
                                                exitRecycleBinSelection()
                                                if (count > 0) {
                                                    completedFileRevision++
                                                    message = "已恢复 $count 条记录到「已完成」"
                                                    messageIsError = false
                                                }
                                            }
                                        }
                                    },
                                    onBatchDelete = {
                                        if (selectedVisible.isNotEmpty()) {
                                            recycleBinDeleteFiles = false
                                            recycleBinDeleteIds = selectedVisible
                                        }
                                    },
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
                                            scope.launch { smoothScrollToTop(listStates[idx]) }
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
    }
}

@Composable
private fun SmoothRollingDialogText(
    text: String,
    label: String,
    modifier: Modifier = Modifier,
) {
    AnimatedContent(
        targetState = text,
        contentKey = { it },
        transitionSpec = {
            (slideInVertically(
                animationSpec = spring(dampingRatio = 0.90f, stiffness = 460f),
                initialOffsetY = { (it * 0.34f).toInt() },
            ) + fadeIn(tween(180, easing = FastOutSlowInEasing)))
                .togetherWith(
                    slideOutVertically(
                        animationSpec = tween(140, easing = FastOutSlowInEasing),
                        targetOffsetY = { -(it * 0.28f).toInt() },
                    ) + fadeOut(tween(110, easing = FastOutSlowInEasing)),
                )
                .using(
                    SizeTransform(clip = false) { _, _ ->
                        spring(dampingRatio = 1.0f, stiffness = 460f)
                    },
                )
        },
        modifier = modifier,
        label = label,
    ) { value ->
        Text(value)
    }
}

@Composable
private fun DeleteVideoScopeAnimatedPicker(
    visible: Boolean,
    scope: DeleteVideoFileScope,
    singleSummary: EntryVideoFileSummary?,
    onScopeChange: (DeleteVideoFileScope) -> Unit,
) {
    val options = remember { DeleteVideoFileScope.entries }
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    AnimatedVisibility(
        visible = visible,
        enter = expandVertically(
            animationSpec = spring(dampingRatio = 1.0f, stiffness = 460f),
            expandFrom = Alignment.Top,
        ) + fadeIn(tween(190, easing = FastOutSlowInEasing)),
        exit = shrinkVertically(
            animationSpec = spring(dampingRatio = 1.0f, stiffness = 480f),
            shrinkTowards = Alignment.Top,
        ) + fadeOut(tween(130, easing = FastOutSlowInEasing)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "检测到同时存在原视频与弹幕版，请选择要删除的文件",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            SaltSegmentedControl(
                options = options.map { it.name to it.label },
                selectedValue = scope.name,
                onSelect = { name ->
                    options.firstOrNull { it.name == name }?.let(onScopeChange)
                },
                modifier = Modifier.fillMaxWidth(),
            )
            val hintColor by animateColorAsState(
                targetValue = if (scope == DeleteVideoFileScope.Both) salt.error else colors.onSurfaceVariant,
                animationSpec = tween(220, easing = FastOutSlowInEasing),
                label = "deleteVideoScopeHintColor",
            )
            AnimatedContent(
                targetState = scope,
                contentKey = { it },
                transitionSpec = {
                    val forward = targetState.ordinal >= initialState.ordinal
                    val dir = if (forward) 1 else -1
                    (slideInHorizontally(
                        animationSpec = spring(dampingRatio = 0.90f, stiffness = 460f),
                        initialOffsetX = { (it * 0.16f).toInt() * dir },
                    ) + fadeIn(tween(190, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            slideOutHorizontally(
                                animationSpec = tween(140, easing = FastOutSlowInEasing),
                                targetOffsetX = { -(it * 0.14f).toInt() * dir },
                            ) + fadeOut(tween(110, easing = FastOutSlowInEasing)),
                        )
                        .using(
                            SizeTransform(clip = false) { _, _ ->
                                spring(dampingRatio = 1.0f, stiffness = 460f)
                            },
                        )
                },
                label = "deleteVideoScopeHint",
            ) { currentScope ->
                val hint = when (currentScope) {
                    DeleteVideoFileScope.Both -> "将同时删除原视频与带弹幕视频。"
                    DeleteVideoFileScope.OriginalOnly -> "仅删除原视频，保留已合成的弹幕版视频。"
                    DeleteVideoFileScope.DanmakuOnly -> "仅删除带弹幕视频，保留原视频文件。"
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = hintColor,
                )
            }
            singleSummary?.takeIf { it.hasBoth }?.let { s ->
                val origText = s.originalSizeBytes?.let { "原视频 ${MediaSize.format(it)}" } ?: "原视频"
                val dmText = s.danmakuSizeBytes?.let { "弹幕版 ${MediaSize.format(it)}" } ?: "弹幕版"
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DeleteTargetFileStatusPill(
                        label = origText,
                        markedForDelete = scope != DeleteVideoFileScope.DanmakuOnly,
                        modifier = Modifier.weight(1f),
                    )
                    DeleteTargetFileStatusPill(
                        label = dmText,
                        markedForDelete = scope != DeleteVideoFileScope.OriginalOnly,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DeleteTargetFileStatusPill(
    label: String,
    markedForDelete: Boolean,
    modifier: Modifier = Modifier,
) {
    val salt = saltColors()
    val colors = MaterialTheme.colorScheme
    val bgColor by animateColorAsState(
        targetValue = if (markedForDelete) salt.error.copy(alpha = if (salt.isDark) 0.16f else 0.10f) else salt.subCard,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "deletePillBg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (markedForDelete) salt.error.copy(alpha = 0.42f) else salt.subtleBorder,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "deletePillBorder",
    )
    val textColor by animateColorAsState(
        targetValue = if (markedForDelete) salt.error else colors.onSurfaceVariant,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "deletePillText",
    )
    val tagBg by animateColorAsState(
        targetValue = if (markedForDelete) salt.error.copy(alpha = if (salt.isDark) 0.28f else 0.16f) else salt.accentSoftBg,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "deletePillTagBg",
    )
    val tagFg by animateColorAsState(
        targetValue = if (markedForDelete) salt.error else salt.accentSoftFg,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "deletePillTagFg",
    )
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Surface(
                shape = RoundedCornerShape(6.dp),
                color = tagBg,
                modifier = Modifier.padding(start = 6.dp),
            ) {
                AnimatedContent(
                    targetState = if (markedForDelete) "删" else "留",
                    contentKey = { it },
                    transitionSpec = {
                        (slideInVertically(
                            animationSpec = spring(dampingRatio = 0.88f, stiffness = 500f),
                            initialOffsetY = { if (targetState == "删") it / 2 else -it / 2 },
                        ) + fadeIn(tween(150)))
                            .togetherWith(
                                slideOutVertically(
                                    animationSpec = tween(120),
                                    targetOffsetY = { if (targetState == "删") -it / 2 else it / 2 },
                                ) + fadeOut(tween(100)),
                            )
                    },
                    label = "deletePillTag",
                ) { badge ->
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = tagFg,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
        }
    }
}
