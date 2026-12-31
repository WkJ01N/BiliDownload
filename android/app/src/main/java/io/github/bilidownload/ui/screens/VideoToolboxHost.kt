package io.github.bilidownload.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.viewModelScope
import io.github.bilidownload.AndroidGpuVideoCompressor
import io.github.bilidownload.AppDiagnosticsLog
import io.github.bilidownload.AppHapticKind
import io.github.bilidownload.BiliApplication
import io.github.bilidownload.BiliException
import io.github.bilidownload.Cover
import io.github.bilidownload.CoverDecodeSize
import io.github.bilidownload.DownloadEntry
import io.github.bilidownload.LocalAppHaptics
import io.github.bilidownload.MediaPublisher
import io.github.bilidownload.MediaSize
import io.github.bilidownload.R
import io.github.bilidownload.VideoCompressionOptions
import io.github.bilidownload.VideoCompressionPolicy
import io.github.bilidownload.VideoCompressionPreset
import io.github.bilidownload.mime
import io.github.bilidownload.saltColors
import io.github.bilidownload.ui.components.BadgeTone
import io.github.bilidownload.ui.components.SaltCheckbox
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltLeadingIconBox
import io.github.bilidownload.ui.components.SaltSegmentedControl
import io.github.bilidownload.ui.components.SaltStatusBadge
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.saltPressBounce
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.Locale

internal data class VideoCompressTarget(
    val uri: Uri,
    val displayName: String,
    val completedEntry: DownloadEntry? = null,
)

internal data class VideoCompressItemResult(
    val name: String,
    val success: Boolean,
    val keptOriginal: Boolean,
    val originalBytes: Long,
    val finalBytes: Long,
    val message: String,
) {
    val savedBytes: Long get() = (originalBytes - finalBytes).coerceAtLeast(0L)
}

internal data class VideoCompressBatchOutcome(
    val results: List<VideoCompressItemResult>,
    val canceled: Boolean,
) {
    val compressedCount: Int get() = results.count { it.success && !it.keptOriginal }
    val keptCount: Int get() = results.count { it.success && it.keptOriginal }
    val failureCount: Int get() = results.count { !it.success }
    val totalOriginalBytes: Long get() = results.filter { it.success }.sumOf { it.originalBytes }
    val totalFinalBytes: Long get() = results.filter { it.success }.sumOf { it.finalBytes }
    val totalSavedBytes: Long get() = (totalOriginalBytes - totalFinalBytes).coerceAtLeast(0L)
}

internal data class VideoCompressProgress(
    val index: Int,
    val total: Int,
    val name: String,
    val fileFraction: Float,
    val stage: String,
    val totalSavedBytes: Long,
)

private enum class VideoCompressStep {
    Source,
    PickCompleted,
    Configure,
    Running,
    Result,
}

internal class VideoCompressBatch(
    val targets: List<VideoCompressTarget>,
    private val onCompletedChanged: () -> Unit = {},
) {
    var preset by mutableStateOf(VideoCompressionPreset.Balanced)
    var preferHevc by mutableStateOf(AndroidGpuVideoCompressor.isHevcHardwareEncoderAvailable)
    var overwriteOriginal by mutableStateOf(false)
    var job by mutableStateOf<Job?>(null)
        private set
    var progress by mutableStateOf(VideoCompressProgress(0, targets.size, "", 0f, "准备压缩…", 0L))
    var outcome by mutableStateOf<VideoCompressBatchOutcome?>(null)
    var error by mutableStateOf<String?>(null)

    fun start(context: Context, scope: CoroutineScope) {
        if (job != null) return
        error = null
        outcome = null
        progress = VideoCompressProgress(0, targets.size, "", 0f, "正在准备视频…", 0L)
        val selectedPreset = preset
        val useHevc = preferHevc
        val overwrite = overwriteOriginal
        AppDiagnosticsLog.info("VideoCompress", "start count=${targets.size} preset=${selectedPreset.name} hevc=$useHevc overwrite=$overwrite")
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val current = coroutineContext[Job]
            val results = mutableListOf<VideoCompressItemResult>()
            var totalSaved = 0L
            var canceled = false
            var anyPublished = false
            try {
                withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val publisher = MediaPublisher(context)
                    for ((idx, target) in targets.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val displayName = target.displayName.takeIf { it.isNotBlank() }
                            ?: resolver.query(target.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                                ?.takeIf { it.isNotBlank() }
                            ?: "video_${idx + 1}.mp4"
                        scope.launch {
                            if (job === current) {
                                progress = VideoCompressProgress(idx, targets.size, displayName, 0f, "正在读取视频…", totalSaved)
                            }
                        }

                        val work = Files.createTempDirectory(context.cacheDir.toPath(), "video-compress-").toFile()
                        try {
                            val ext = displayName.substringAfterLast('.', "mp4").lowercase(Locale.ROOT)
                            val inputFile = File(work, "input.$ext")
                            val outputFile = File(work, "compressed.mp4")
                            resolver.openInputStream(target.uri)?.use { input ->
                                inputFile.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                            } ?: throw BiliException("无法读取所选视频文件。")

                            val res = AndroidGpuVideoCompressor.compress(
                                inputFile = inputFile,
                                outputFile = outputFile,
                                options = VideoCompressionOptions(
                                    preset = selectedPreset,
                                    preferHevc = useHevc,
                                ),
                            ) { frac, stage ->
                                scope.launch {
                                    if (job === current) {
                                        progress = VideoCompressProgress(idx, targets.size, displayName, frac, stage, totalSaved)
                                    }
                                }
                            }

                            if (res.compressed && outputFile.isFile) {
                                scope.launch {
                                    if (job === current) {
                                        progress = VideoCompressProgress(
                                            idx,
                                            targets.size,
                                            displayName,
                                            0.96f,
                                            if (overwrite) "正在覆盖原视频…" else "正在保存压缩后视频…",
                                            totalSaved,
                                        )
                                    }
                                }
                                val entry = target.completedEntry
                                if (overwrite) {
                                    val savedUri = overwriteVideoFile(
                                        context = context,
                                        publisher = publisher,
                                        srcUri = target.uri,
                                        compressedFile = outputFile,
                                        fallbackName = displayName,
                                        collectionDir = entry?.collectionDirectory,
                                    )
                                    val finalName = runCatching { publisher.displayName(savedUri) }.getOrNull()
                                        ?: displayName.let { if (it.endsWith(".mp4", ignoreCase = true)) it else "${it.substringBeforeLast('.')}.mp4" }
                                    if (entry != null) {
                                        BiliApplication.store.updateCompressedVideoEntry(
                                            id = entry.id,
                                            savedUri = savedUri.toString(),
                                            finalName = finalName,
                                            sizeBytes = res.finalBytes,
                                            summary = res.summary,
                                        )
                                    } else {
                                        BiliApplication.store.recordCompressedVideoEntry(
                                            sourceEntry = null,
                                            savedUri = savedUri.toString(),
                                            finalName = finalName,
                                            sizeBytes = res.finalBytes,
                                            summary = res.summary,
                                        )
                                    }
                                } else {
                                    val outName = VideoCompressionPolicy.compressedFileName(displayName)
                                    val savedUri = publisher.publish(
                                        outputFile,
                                        outName,
                                        "video/mp4",
                                        null,
                                        null,
                                        publisher.selectedTree(),
                                        emptyList(),
                                        entry?.collectionDirectory,
                                    )
                                    val finalName = runCatching { publisher.displayName(savedUri) }.getOrNull() ?: outName
                                    BiliApplication.store.recordCompressedVideoEntry(
                                        sourceEntry = entry,
                                        savedUri = savedUri.toString(),
                                        finalName = finalName,
                                        sizeBytes = res.finalBytes,
                                        summary = res.summary,
                                    )
                                }
                                anyPublished = true
                                totalSaved += res.savedBytes
                                results += VideoCompressItemResult(
                                    name = displayName,
                                    success = true,
                                    keptOriginal = false,
                                    originalBytes = res.originalBytes,
                                    finalBytes = res.finalBytes,
                                    message = "${res.summary} · ${res.codecUsed}",
                                )
                            } else {
                                results += VideoCompressItemResult(
                                    name = displayName,
                                    success = true,
                                    keptOriginal = true,
                                    originalBytes = res.originalBytes,
                                    finalBytes = res.originalBytes,
                                    message = res.summary,
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppDiagnosticsLog.error("VideoCompress", "item failed: $displayName", e)
                            results += VideoCompressItemResult(
                                name = displayName,
                                success = false,
                                keptOriginal = false,
                                originalBytes = 0L,
                                finalBytes = 0L,
                                message = (e as? BiliException)?.message ?: "该视频无法硬件压缩，已跳过。",
                            )
                        } finally {
                            runCatching { work.deleteRecursively() }
                        }
                    }
                }
            } catch (e: CancellationException) {
                canceled = true
                throw e
            } catch (e: Exception) {
                AppDiagnosticsLog.error("VideoCompress", "batch error", e)
                error = (e as? BiliException)?.message ?: "视频压缩失败，请检查存储空间后重试。"
            } finally {
                if (anyPublished) onCompletedChanged()
                outcome = VideoCompressBatchOutcome(results.toList(), canceled)
                AppDiagnosticsLog.info("VideoCompress", "done compressed=${results.count { it.success && !it.keptOriginal }} saved=$totalSaved canceled=$canceled")
                job = null
            }
        }
        job = request
        request.start()
    }
}

private suspend fun overwriteVideoFile(
    context: Context,
    publisher: MediaPublisher,
    srcUri: Uri,
    compressedFile: File,
    fallbackName: String,
    collectionDir: String?,
): Uri = withContext(Dispatchers.IO) {
    val inPlaceOk = runCatching {
        val out = context.contentResolver.openOutputStream(srcUri, "wt")
            ?: context.contentResolver.openOutputStream(srcUri, "w")
            ?: return@runCatching false
        out.use { stream ->
            compressedFile.inputStream().use { input -> input.copyTo(stream, 256 * 1024) }
            stream.flush()
        }
        true
    }.getOrDefault(false)
    if (inPlaceOk) return@withContext srcUri

    val targetName = fallbackName.let {
        if (it.endsWith(".mp4", ignoreCase = true)) it else "${it.substringBeforeLast('.')}.mp4"
    }
    val replacement = publisher.publish(
        compressedFile,
        targetName,
        "video/mp4",
        null,
        null,
        publisher.selectedTree(),
        emptyList(),
        collectionDir,
    )
    if (replacement.toString() != srcUri.toString()) {
        runCatching { context.contentResolver.delete(srcUri, null, null) }
        runCatching { DocumentFile.fromSingleUri(context, srcUri)?.delete() }
    }
    replacement
}

@Composable
internal fun rememberVideoToolbox(
    state: ToolboxState,
    completedEntries: List<DownloadEntry>,
    onCompletedChanged: () -> Unit = {},
): () -> Unit {
    val context = LocalContext.current.applicationContext
    var wizardOpen by remember { mutableStateOf(false) }
    var wizardStep by remember { mutableStateOf(VideoCompressStep.Source) }
    var pickedFromCompleted by remember { mutableStateOf(false) }
    var selectedCompletedIds by remember { mutableStateOf(emptySet<String>()) }

    val completedVideos = remember(completedEntries) {
        completedEntries.filter { entry ->
            entry.state == "Completed" && !entry.uri.isNullOrBlank() && entry.mime.startsWith("video/")
        }
    }

    // Keep wizard open if a background batch was already running across recomposition
    val activeBatch = state.videoBatch
    LaunchedEffect(activeBatch, activeBatch?.job, activeBatch?.outcome) {
        if (activeBatch != null) {
            wizardOpen = true
            wizardStep = when {
                activeBatch.job != null -> VideoCompressStep.Running
                activeBatch.outcome != null -> VideoCompressStep.Result
                else -> VideoCompressStep.Configure
            }
        }
    }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && state.videoBatch == null) {
            val resolver = context.contentResolver
            val targets = uris.mapIndexed { idx, uri ->
                val name = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: "video_${idx + 1}.mp4"
                VideoCompressTarget(uri = uri, displayName = name, completedEntry = null)
            }
            pickedFromCompleted = false
            state.videoBatch = VideoCompressBatch(targets, onCompletedChanged)
            wizardStep = VideoCompressStep.Configure
        }
    }

    if (wizardOpen) {
        VideoCompressWizardDialog(
            step = wizardStep,
            completedVideos = completedVideos,
            selectedCompletedIds = selectedCompletedIds,
            batch = activeBatch,
            pickedFromCompleted = pickedFromCompleted,
            onChooseCompletedSource = {
                selectedCompletedIds = emptySet()
                wizardStep = VideoCompressStep.PickCompleted
            },
            onChooseGallerySource = {
                galleryPicker.launch(arrayOf("video/*"))
            },
            onToggleCompletedId = { id ->
                selectedCompletedIds = if (id in selectedCompletedIds) selectedCompletedIds - id else selectedCompletedIds + id
            },
            onToggleSelectAllCompleted = {
                selectedCompletedIds = if (selectedCompletedIds.size == completedVideos.size) emptySet()
                else completedVideos.mapTo(HashSet()) { it.id }
            },
            onConfirmCompletedSelection = {
                val chosen = completedVideos.filter { it.id in selectedCompletedIds }
                val targets = chosen.mapNotNull { entry ->
                    val uri = entry.uri?.toUri() ?: return@mapNotNull null
                    val name = entry.finalFileName ?: entry.outputFileName ?: "${entry.item.title}.mp4"
                    VideoCompressTarget(uri = uri, displayName = name, completedEntry = entry)
                }
                if (targets.isNotEmpty()) {
                    pickedFromCompleted = true
                    state.videoBatch = VideoCompressBatch(targets, onCompletedChanged)
                    wizardStep = VideoCompressStep.Configure
                }
            },
            onBackFromPickCompleted = {
                wizardStep = VideoCompressStep.Source
            },
            onBackFromConfigure = {
                if (state.videoBatch?.job == null) {
                    state.videoBatch = null
                    wizardStep = if (pickedFromCompleted) VideoCompressStep.PickCompleted else VideoCompressStep.Source
                }
            },
            onStartCompression = {
                val b = state.videoBatch ?: return@VideoCompressWizardDialog
                wizardStep = VideoCompressStep.Running
                b.start(context, state.viewModelScope)
            },
            onCancelCompression = {
                state.videoBatch?.job?.cancel()
            },
            onCloseWizard = {
                if (state.videoBatch?.job == null) {
                    state.videoBatch = null
                    selectedCompletedIds = emptySet()
                    wizardStep = VideoCompressStep.Source
                    wizardOpen = false
                }
            },
        )
    }

    return remember {
        {
            if (state.videoBatch == null) {
                wizardStep = VideoCompressStep.Source
                selectedCompletedIds = emptySet()
            }
            wizardOpen = true
        }
    }
}

@Composable
private fun VideoCompressWizardDialog(
    step: VideoCompressStep,
    completedVideos: List<DownloadEntry>,
    selectedCompletedIds: Set<String>,
    batch: VideoCompressBatch?,
    pickedFromCompleted: Boolean,
    onChooseCompletedSource: () -> Unit,
    onChooseGallerySource: () -> Unit,
    onToggleCompletedId: (String) -> Unit,
    onToggleSelectAllCompleted: () -> Unit,
    onConfirmCompletedSelection: () -> Unit,
    onBackFromPickCompleted: () -> Unit,
    onBackFromConfigure: () -> Unit,
    onStartCompression: () -> Unit,
    onCancelCompression: () -> Unit,
    onCloseWizard: () -> Unit,
) {
    val running = step == VideoCompressStep.Running || batch?.job != null
    val hevcSupported = AndroidGpuVideoCompressor.isHevcHardwareEncoderAvailable
    val salt = saltColors()
    val haptics = LocalAppHaptics.current
    val allCompletedSelected = completedVideos.isNotEmpty() && selectedCompletedIds.size == completedVideos.size

    SaltDialog(
        onDismissRequest = { if (!running) onCloseWizard() },
        properties = DialogProperties(dismissOnClickOutside = !running, dismissOnBackPress = !running),
        title = {
            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    val dir = if (targetState.ordinal >= initialState.ordinal) 1 else -1
                    (slideInVertically(tween(210, easing = FastOutSlowInEasing)) { dir * it / 3 } +
                        fadeIn(tween(190, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            slideOutVertically(tween(150, easing = FastOutSlowInEasing)) { -dir * it / 3 } +
                                fadeOut(tween(120, easing = FastOutSlowInEasing)),
                        )
                        .using(SizeTransform(clip = false))
                },
                label = "videoWizardTitle",
            ) { currentStep ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val titleText = when (currentStep) {
                        VideoCompressStep.Source -> "选择要压缩的视频"
                        VideoCompressStep.PickCompleted -> "选择已完成视频"
                        VideoCompressStep.Configure -> "视频文件大小压缩"
                        VideoCompressStep.Running -> "正在压缩视频"
                        VideoCompressStep.Result -> "压缩完成"
                    }
                    Text(titleText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    when (currentStep) {
                        VideoCompressStep.PickCompleted -> {
                            SaltTextButton(
                                compact = true,
                                onClick = {
                                    haptics.perform(AppHapticKind.Toggle)
                                    onToggleSelectAllCompleted()
                                },
                            ) {
                                AnimatedContent(
                                    targetState = allCompletedSelected,
                                    transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(110)) },
                                    label = "videoPickAllLabel",
                                ) { all ->
                                    Text(if (all) "取消全选" else "全选")
                                }
                            }
                        }
                        VideoCompressStep.Configure, VideoCompressStep.Running, VideoCompressStep.Result -> {
                            SaltStatusBadge(
                                text = if (hevcSupported) "GPU HEVC" else "GPU H.264",
                                tone = BadgeTone.Accent,
                            )
                        }
                        VideoCompressStep.Source -> Unit
                    }
                }
            }
        },
        text = {
            AnimatedContent(
                targetState = step,
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 360f)),
                transitionSpec = {
                    val forward = targetState.ordinal >= initialState.ordinal
                    val dir = if (forward) 1 else -1
                    (slideInHorizontally(
                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 420f),
                        initialOffsetX = { (it * 0.22f).toInt() * dir },
                    ) + fadeIn(tween(200, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            slideOutHorizontally(
                                animationSpec = tween(160, easing = FastOutSlowInEasing),
                                targetOffsetX = { -(it * 0.16f).toInt() * dir },
                            ) + fadeOut(tween(130, easing = FastOutSlowInEasing)),
                        )
                        .using(
                            SizeTransform(clip = false) { _, _ ->
                                spring(dampingRatio = 0.86f, stiffness = 360f)
                            },
                        )
                },
                label = "videoWizardBody",
            ) { currentStep ->
                when (currentStep) {
                    VideoCompressStep.Source -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            VideoSourceOptionCard(
                                iconRes = R.drawable.ic_check,
                                title = "从「已完成」列表选择",
                                subtitle = if (completedVideos.isNotEmpty()) {
                                    "共 ${completedVideos.size} 个已下载视频，支持覆盖原视频或另存"
                                } else {
                                    "暂无已下载的视频"
                                },
                                enabled = completedVideos.isNotEmpty(),
                                onClick = {
                                    haptics.perform(AppHapticKind.Confirm)
                                    onChooseCompletedSource()
                                },
                            )
                            VideoSourceOptionCard(
                                iconRes = R.drawable.ic_folder,
                                title = "从系统相册 / 文件选择",
                                subtitle = "选取本地相册或存储中的任意视频，压缩后同步显示在已完成",
                                enabled = true,
                                onClick = {
                                    haptics.perform(AppHapticKind.Confirm)
                                    onChooseGallerySource()
                                },
                            )
                        }
                    }

                    VideoCompressStep.PickCompleted -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 340.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (entry in completedVideos) {
                                val checked = entry.id in selectedCompletedIds
                                val rowInteraction = remember(entry.id) { MutableInteractionSource() }
                                val rowBg by animateColorAsState(
                                    targetValue = if (checked) salt.accentSoftBg.copy(alpha = 0.55f) else salt.subCard,
                                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                                    label = "completedRowBg_${entry.id}",
                                )
                                val rowBorder by animateColorAsState(
                                    targetValue = if (checked) MaterialTheme.colorScheme.primary else salt.subtleBorder,
                                    animationSpec = tween(180, easing = FastOutSlowInEasing),
                                    label = "completedRowBorder_${entry.id}",
                                )
                                val rowBorderW by animateDpAsState(
                                    targetValue = if (checked) 1.5.dp else 1.dp,
                                    animationSpec = tween(160, easing = FastOutSlowInEasing),
                                    label = "completedRowBorderW_${entry.id}",
                                )
                                val rowShape = RoundedCornerShape(12.dp)
                                Surface(
                                    shape = rowShape,
                                    color = rowBg,
                                    border = BorderStroke(rowBorderW, rowBorder),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .saltPressBounce(interactionSource = rowInteraction, pressedScale = 0.97f)
                                        .clip(rowShape)
                                        .clickable(
                                            interactionSource = rowInteraction,
                                            indication = ripple(bounded = true),
                                        ) {
                                            haptics.perform(AppHapticKind.SubtleTick)
                                            onToggleCompletedId(entry.id)
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        SaltCheckbox(
                                            checked = checked,
                                            onCheckedChange = {
                                                haptics.perform(AppHapticKind.SubtleTick)
                                                onToggleCompletedId(entry.id)
                                            },
                                        )
                                        Cover(
                                            url = entry.item.cover,
                                            modifier = Modifier.size(width = 52.dp, height = 36.dp),
                                            cornerRadius = 8.dp,
                                            decodeSize = CoverDecodeSize.Thumb,
                                            notifyBackdrop = false,
                                        )
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = entry.item.title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            val subtitle = buildString {
                                                entry.fileSizeBytes?.takeIf { it > 0L }?.let { append(MediaSize.format(it)) }
                                                val fname = entry.finalFileName ?: entry.outputFileName
                                                if (!fname.isNullOrBlank()) {
                                                    if (isNotEmpty()) append(" · ")
                                                    append(fname)
                                                }
                                            }
                                            if (subtitle.isNotBlank()) {
                                                Text(
                                                    text = subtitle,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    VideoCompressStep.Configure -> {
                        val b = batch
                        if (b != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Text(
                                    "已选择 ${b.targets.size} 个视频，原音轨保持无损直通",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SaltSegmentedControl(
                                    options = listOf(
                                        VideoCompressionPreset.Light.name to VideoCompressionPreset.Light.label,
                                        VideoCompressionPreset.Balanced.name to VideoCompressionPreset.Balanced.label,
                                        VideoCompressionPreset.Compact.name to VideoCompressionPreset.Compact.label,
                                    ),
                                    selectedValue = b.preset.name,
                                    onSelect = { key ->
                                        b.preset = VideoCompressionPreset.fromSetting(key)
                                        b.error = null
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                AnimatedContent(
                                    targetState = b.preset.description,
                                    transitionSpec = { fadeIn(tween(150)).togetherWith(fadeOut(tween(100))) },
                                    label = "videoCompressPresetDesc",
                                ) { desc ->
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = salt.subCard,
                                        border = BorderStroke(1.dp, salt.subtleBorder),
                                    ) {
                                        Text(
                                            desc,
                                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                SaltSegmentedControl(
                                    options = listOf("new" to "储存为新视频", "overwrite" to "覆盖原视频"),
                                    selectedValue = if (b.overwriteOriginal) "overwrite" else "new",
                                    onSelect = { key ->
                                        haptics.perform(AppHapticKind.Toggle)
                                        b.overwriteOriginal = key == "overwrite"
                                        b.error = null
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                AnimatedContent(
                                    targetState = b.overwriteOriginal,
                                    transitionSpec = {
                                        (fadeIn(tween(170)) + slideInVertically(tween(190)) { if (targetState) it / 4 else -it / 4 })
                                            .togetherWith(fadeOut(tween(120)))
                                    },
                                    label = "videoCompressSaveModeHint",
                                ) { overwrite ->
                                    Text(
                                        text = if (overwrite) {
                                            "将直接覆盖原视频文件以节省双份空间（覆盖后不可撤销），并在「已完成」更新大小。"
                                        } else {
                                            "保留原视频，另存为带「[已压缩].mp4」后缀的新视频并显示在「已完成」页面。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (overwrite) salt.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .toggleable(
                                            value = b.preferHevc,
                                            role = Role.Checkbox,
                                            onValueChange = {
                                                haptics.perform(AppHapticKind.Toggle)
                                                b.preferHevc = it
                                                b.error = null
                                            },
                                        )
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SaltCheckbox(
                                        checked = b.preferHevc,
                                        onCheckedChange = {
                                            haptics.perform(AppHapticKind.Toggle)
                                            b.preferHevc = it
                                            b.error = null
                                        },
                                    )
                                    Text(
                                        text = if (hevcSupported) "优先使用 HEVC (H.265) 编码（体积更小）"
                                        else "优先使用 HEVC (H.265)（当前设备将自动回退 H.264）",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                var lastErr by remember { mutableStateOf("") }
                                if (!b.error.isNullOrBlank()) lastErr = b.error.orEmpty()
                                AnimatedVisibility(
                                    visible = !b.error.isNullOrBlank(),
                                    enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                                    exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                                ) {
                                    Text(lastErr, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }

                    VideoCompressStep.Running -> {
                        val b = batch
                        if (b != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                val overallTarget = ((b.progress.index + b.progress.fileFraction.coerceIn(0f, 1f)) /
                                    b.progress.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val animatedProgress by animateFloatAsState(
                                    targetValue = overallTarget,
                                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                                    label = "videoCompressProgress",
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = b.progress.name.ifBlank { "准备中…" },
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "${(b.progress.index + 1).coerceAtMost(b.progress.total)} / ${b.progress.total}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { animatedProgress },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = b.progress.stage,
                                        modifier = Modifier.weight(1f),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    AnimatedVisibility(visible = b.progress.totalSavedBytes > 0L) {
                                        SaltStatusBadge(
                                            text = "已省 ${MediaSize.format(b.progress.totalSavedBytes)}",
                                            tone = BadgeTone.Success,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    VideoCompressStep.Result -> {
                        val completed = batch?.outcome
                        if (completed != null) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                val headline = buildString {
                                    if (completed.canceled) append("已取消 · ")
                                    if (completed.totalSavedBytes > 0L && completed.totalOriginalBytes > 0L) {
                                        val pct = completed.totalSavedBytes * 100.0 / completed.totalOriginalBytes
                                        append(
                                            String.format(
                                                Locale.US,
                                                "共节省 %s（缩减 %.1f%%）",
                                                MediaSize.format(completed.totalSavedBytes),
                                                pct,
                                            ),
                                        )
                                    } else if (completed.keptCount > 0 && completed.failureCount == 0) {
                                        append("原视频已足够紧凑，保留原画质")
                                    } else {
                                        append("处理完成")
                                    }
                                }
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = salt.subCard,
                                    border = BorderStroke(1.dp, salt.subtleBorder),
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(headline, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                        val sub = buildList {
                                            if (completed.compressedCount > 0) add("已压缩 ${completed.compressedCount} 个（已同步至「已完成」）")
                                            if (completed.keptCount > 0) add("无需重压 ${completed.keptCount} 个")
                                            if (completed.failureCount > 0) add("失败 ${completed.failureCount} 个")
                                        }.joinToString(" · ")
                                        if (sub.isNotEmpty()) {
                                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                                if (completed.results.isNotEmpty()) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        for (item in completed.results) {
                                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(item.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Text(
                                                    item.message,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (item.success) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            AnimatedContent(
                targetState = step,
                transitionSpec = { fadeIn(tween(170)) togetherWith fadeOut(tween(120)) },
                label = "videoWizardConfirmBtn",
            ) { currentStep ->
                when (currentStep) {
                    VideoCompressStep.Source -> {
                        SaltTextButton(onClick = { dismissWithAnimation(onCloseWizard) }) { Text("取消") }
                    }
                    VideoCompressStep.PickCompleted -> {
                        val hasSelection = selectedCompletedIds.isNotEmpty()
                        val textColor by animateColorAsState(
                            targetValue = if (hasSelection) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                            animationSpec = tween(170),
                            label = "videoPickNextColor",
                        )
                        SaltTextButton(
                            enabled = hasSelection,
                            onClick = onConfirmCompletedSelection,
                        ) {
                            AnimatedContent(
                                targetState = selectedCompletedIds.size,
                                transitionSpec = {
                                    val dir = if (targetState >= initialState) 1 else -1
                                    (slideInVertically(tween(160)) { dir * it / 2 } + fadeIn(tween(140)))
                                        .togetherWith(slideOutVertically(tween(120)) { -dir * it / 2 } + fadeOut(tween(100)))
                                },
                                label = "videoPickNextCount",
                            ) { count ->
                                Text(
                                    text = if (count == 0) "下一步" else "下一步 ($count)",
                                    color = textColor,
                                )
                            }
                        }
                    }
                    VideoCompressStep.Configure -> {
                        val overwrite = batch?.overwriteOriginal == true
                        val btnColor by animateColorAsState(
                            targetValue = if (overwrite) salt.error else MaterialTheme.colorScheme.primary,
                            animationSpec = tween(180),
                            label = "videoStartBtnColor",
                        )
                        SaltTextButton(onClick = onStartCompression) {
                            AnimatedContent(
                                targetState = overwrite,
                                transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(110)) },
                                label = "videoStartBtnLabel",
                            ) { isOverwrite ->
                                Text(if (isOverwrite) "覆盖并压缩" else "开始压缩", color = btnColor)
                            }
                        }
                    }
                    VideoCompressStep.Running -> Box(Modifier.size(0.dp))
                    VideoCompressStep.Result -> {
                        SaltTextButton(onClick = { dismissWithAnimation(onCloseWizard) }) { Text("完成") }
                    }
                }
            }
        },
        dismissButton = {
            AnimatedContent(
                targetState = step,
                transitionSpec = { fadeIn(tween(170)) togetherWith fadeOut(tween(120)) },
                label = "videoWizardDismissBtn",
            ) { currentStep ->
                when (currentStep) {
                    VideoCompressStep.Source, VideoCompressStep.Result -> Box(Modifier.size(0.dp))
                    VideoCompressStep.PickCompleted -> {
                        SaltTextButton(onClick = onBackFromPickCompleted) { Text("上一步") }
                    }
                    VideoCompressStep.Configure -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            SaltTextButton(onClick = onBackFromConfigure) {
                                Text(if (pickedFromCompleted) "重选" else "上一步")
                            }
                            SaltTextButton(onClick = { dismissWithAnimation(onCloseWizard) }) { Text("取消") }
                        }
                    }
                    VideoCompressStep.Running -> {
                        SaltTextButton(onClick = onCancelCompression) { Text("取消") }
                    }
                }
            }
        },
    )
}

@Composable
private fun VideoSourceOptionCard(
    iconRes: Int,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val salt = saltColors()
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(14.dp)
    Surface(
        shape = shape,
        color = salt.subCard,
        border = BorderStroke(1.dp, salt.subtleBorder),
        modifier = Modifier
            .fillMaxWidth()
            .saltPressBounce(interactionSource = interactionSource, enabled = enabled, pressedScale = 0.96f)
            .clip(shape)
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = ripple(bounded = true),
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SaltLeadingIconBox(
                iconRes = iconRes,
                tint = if (enabled) salt.accentSoftFg else MaterialTheme.colorScheme.onSurfaceVariant,
                containerColor = if (enabled) salt.accentSoftBg else salt.card,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (enabled) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
