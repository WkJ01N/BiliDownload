package io.github.bilidownload.ui.screens

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.github.bilidownload.AudioFileSnapshot
import io.github.bilidownload.AudioToolbox
import io.github.bilidownload.BiliException
import io.github.bilidownload.LocalAudioFormat
import io.github.bilidownload.LocalAudioTags
import io.github.bilidownload.LocalAudioUnlock
import io.github.bilidownload.ui.components.SaltAnimatedButtonText
import io.github.bilidownload.ui.components.SaltCheckbox
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltDropdownMenu
import io.github.bilidownload.ui.components.SaltDropdownMenuItem
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.SaltTonalButton
import io.github.bilidownload.ui.components.saltTrackFocusedInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

internal class AudioToolboxActions(
    val unlock: () -> Unit,
    val transcode: () -> Unit,
    val editTags: () -> Unit,
)

internal class ToolboxState : ViewModel() {
    var batch by mutableStateOf<AudioBatch?>(null)
    var videoBatch by mutableStateOf<VideoCompressBatch?>(null)
}

internal data class AudioBatchProgress(val index: Int, val total: Int, val name: String)

@Composable
internal fun rememberAudioToolbox(state: ToolboxState, onTagsSaved: () -> Unit): AudioToolboxActions {
    val context = LocalContext.current.applicationContext
    val toolbox = remember(context) { AudioToolbox(context) }
    var tagFile by rememberSaveable { mutableStateOf<Uri?>(null) }
    val unlockPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty() && state.batch == null) state.batch = AudioBatch(files, unlock = true)
    }
    val transcodePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty() && state.batch == null) state.batch = AudioBatch(files, unlock = false)
    }
    val tagPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        tagFile = file
    }

    state.batch?.let { batch ->
        batch.Dialog(toolbox, state.viewModelScope) { if (state.batch === batch && batch.job == null) state.batch = null }
    }
    tagFile?.let { uri ->
        AudioTagDialog(toolbox, uri, onDismiss = { tagFile = null }, onSaved = {
            tagFile = null
            onTagsSaved()
        })
    }

    return remember(unlockPicker, transcodePicker, tagPicker) { AudioToolboxActions(
        // Some providers label encrypted formats as application/octet-stream.
        unlock = { unlockPicker.launch(arrayOf("*/*")) },
        transcode = { transcodePicker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
        editTags = { tagPicker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
    ) }
}

// The job belongs to the Activity's ViewModel and has no reference to a composition or window.
internal class AudioBatch(val files: List<Uri>, val unlock: Boolean) {
    var format by mutableStateOf(if (unlock) LocalAudioFormat.Original else LocalAudioFormat.Mp3_320)
    var replayGain by mutableStateOf(false)
    var job by mutableStateOf<Job?>(null)
        private set
    var progress by mutableStateOf(AudioBatchProgress(0, files.size, ""))
    var outcome by mutableStateOf<LocalAudioUnlock.Outcome?>(null)
    var error by mutableStateOf<String?>(null)
    var canceled by mutableStateOf(false)
    val choices = if (unlock) LocalAudioFormat.entries.filter { it != LocalAudioFormat.Wav && it != LocalAudioFormat.Ogg }
    else LocalAudioFormat.entries.filter { it != LocalAudioFormat.Original }

    fun start(toolbox: AudioToolbox, scope: CoroutineScope) {
        if (job != null) return
        error = null
        canceled = false
        progress = AudioBatchProgress(0, files.size, "")
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val current = coroutineContext[Job]
                outcome = toolbox.process(files, unlock, format, replayGain) { index, total, name ->
                    scope.launch { if (job === current) progress = AudioBatchProgress(index, total, name) }
                }
            } catch (e: CancellationException) {
                canceled = true
                throw e
            } catch (e: Exception) {
                error = (e as? BiliException)?.message ?: "无法处理音频，请检查文件或目录权限。"
            } finally {
                job = null
            }
        }
        job = request
        request.start()
    }
}

private enum class AudioBatchPhase { Configure, Running, Completed, Canceled }

@Composable
private fun AudioBatch.Dialog(toolbox: AudioToolbox, scope: CoroutineScope, onDismiss: () -> Unit) {
    val batch = this
    val running = job != null
    val completed = outcome
    val phase = when {
        running -> AudioBatchPhase.Running
        completed != null -> AudioBatchPhase.Completed
        canceled -> AudioBatchPhase.Canceled
        else -> AudioBatchPhase.Configure
    }
    var lastError by remember { mutableStateOf("") }
    if (!error.isNullOrBlank()) lastError = error.orEmpty()

    SaltDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = !running, dismissOnBackPress = !running),
        title = {
            AnimatedContent(
                targetState = phase,
                transitionSpec = {
                    (fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                        scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.96f))
                        .togetherWith(fadeOut(tween(120, easing = FastOutSlowInEasing)))
                },
                label = "audioBatchTitle",
            ) { currentPhase ->
                val base = if (batch.unlock) "解锁本地音频" else "批量转码"
                val titleText = when (currentPhase) {
                    AudioBatchPhase.Configure -> base
                    AudioBatchPhase.Running -> if (batch.unlock) "正在解锁音频…" else "正在批量转码…"
                    AudioBatchPhase.Completed -> if (batch.unlock) "音频解锁完成" else "批量转码完成"
                    AudioBatchPhase.Canceled -> "已取消处理"
                }
                Text(titleText)
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f)),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AnimatedContent(
                    targetState = phase,
                    transitionSpec = {
                        val dir = if (targetState.ordinal >= initialState.ordinal) 1 else -1
                        (slideInHorizontally(spring(dampingRatio = 0.86f, stiffness = 420f)) { dir * it / 5 } +
                            fadeIn(tween(200, easing = FastOutSlowInEasing)))
                            .togetherWith(
                                slideOutHorizontally(tween(150, easing = FastOutSlowInEasing)) { -dir * it / 6 } +
                                    fadeOut(tween(130, easing = FastOutSlowInEasing)),
                            )
                            .using(SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 0.86f, stiffness = 420f) })
                    },
                    label = "audioBatchBody",
                ) { currentPhase ->
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        when (currentPhase) {
                            AudioBatchPhase.Running -> {
                                val targetFrac = (progress.index.toFloat() / progress.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val animatedFrac by animateFloatAsState(
                                    targetValue = targetFrac,
                                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                                    label = "audioBatchProgress",
                                )
                                LinearProgressIndicator(
                                    progress = { animatedFrac },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                )
                                Text(
                                    "${progress.index.coerceAtMost(progress.total - 1) + 1}/${progress.total} ${progress.name}",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            AudioBatchPhase.Completed -> {
                                val done = completed
                                if (done != null) {
                                    Text("成功 ${done.unlocked} 个，失败 ${done.failures.size} 个")
                                    for (notice in done.failures + done.warnings) {
                                        Text(notice, style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            AudioBatchPhase.Canceled -> {
                                Text("已取消，已保存的文件可在目标目录查看。")
                            }
                            AudioBatchPhase.Configure -> {
                                Text("已选择 ${batch.files.size} 个文件")
                                AudioFormatChooser(format, choices, onSelect = { format = it; error = null })
                                Row(
                                    modifier = Modifier.fillMaxWidth().toggleable(
                                        value = replayGain, role = Role.Checkbox,
                                        onValueChange = { replayGain = it; error = null },
                                    ).heightIn(min = 48.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    SaltCheckbox(
                                        checked = replayGain,
                                        onCheckedChange = { replayGain = it; error = null },
                                    )
                                    Text("写入音量均衡信息（ReplayGain）")
                                }
                            }
                        }
                    }
                }
                AnimatedVisibility(
                    visible = !error.isNullOrBlank(),
                    enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                    exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                ) {
                    Text(lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            AnimatedVisibility(
                visible = phase != AudioBatchPhase.Running,
                enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.92f),
                exit = fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.92f),
            ) {
                val finished = phase == AudioBatchPhase.Completed || phase == AudioBatchPhase.Canceled
                SaltTextButton(onClick = { if (finished) dismissWithAnimation(onDismiss) else start(toolbox, scope) }) {
                    SaltAnimatedButtonText(if (finished) "完成" else "开始")
                }
            }
        },
        dismissButton = {
            AnimatedVisibility(
                visible = phase == AudioBatchPhase.Running || phase == AudioBatchPhase.Configure,
                enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.92f),
                exit = fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.92f),
            ) {
                SaltTextButton(onClick = {
                    if (running) job?.cancel() else dismissWithAnimation(onDismiss)
                }) { SaltAnimatedButtonText(if (running) "取消处理" else "取消") }
            }
        },
    )
}

@Composable
private fun AudioFormatChooser(format: LocalAudioFormat, choices: List<LocalAudioFormat>, onSelect: (LocalAudioFormat) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("输出格式", modifier = Modifier.weight(1f))
        Box {
            SaltTonalButton(onClick = { opened = true }) { SaltAnimatedButtonText(format.label) }
            SaltDropdownMenu(expanded = opened, onDismissRequest = { opened = false }) {
                for (choice in choices) {
                    SaltDropdownMenuItem(
                        text = choice.label,
                        selected = choice == format,
                        onClick = {
                            opened = false
                            onSelect(choice)
                        },
                    )
                }
            }
        }
    }
}

private val tagDraftSaver = Saver<String?, String>(save = { it?.takeIf { value -> value.length <= 4096 } }, restore = { it })

@Composable
private fun AudioTagDialog(toolbox: AudioToolbox, uri: Uri, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var tags by remember(uri) { mutableStateOf<LocalAudioTags?>(null) }
    var snapshot by remember(uri) { mutableStateOf<AudioFileSnapshot?>(null) }
    var image by rememberSaveable(uri) { mutableStateOf<Uri?>(null) }
    var editedTitle by rememberSaveable(uri, stateSaver = tagDraftSaver) { mutableStateOf<String?>(null) }
    var editedArtist by rememberSaveable(uri, stateSaver = tagDraftSaver) { mutableStateOf<String?>(null) }
    var editedAlbum by rememberSaveable(uri, stateSaver = tagDraftSaver) { mutableStateOf<String?>(null) }
    var originalLength by rememberSaveable(uri) { mutableStateOf<Long?>(null) }
    var originalTime by rememberSaveable(uri) { mutableStateOf<Long?>(null) }
    var loading by remember(uri) { mutableStateOf(true) }
    var saving by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen ->
        if (chosen != null) { image = chosen; error = null }
    }
    LaunchedEffect(uri) {
        try {
            val edit = toolbox.readTags(uri)
            originalLength?.let { AudioFileSnapshot(it, originalTime).requireUnchanged(edit.snapshot) }
            originalLength = edit.snapshot.length
            originalTime = edit.snapshot.lastModified
            snapshot = edit.snapshot
            tags = edit.tags.copy(title = editedTitle ?: edit.tags.title, artist = editedArtist ?: edit.tags.artist,
                album = editedAlbum ?: edit.tags.album)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = (e as? BiliException)?.message ?: "无法读取音频标签。"
        } finally {
            loading = false
        }
    }
    val originalCover = tags?.cover
    val preview by produceState<ImageBitmap?>(null, image, originalCover) {
        value = readCoverPreview(context, image, originalCover)
    }

    var lastError by remember(uri) { mutableStateOf("") }
    if (!error.isNullOrBlank()) lastError = error.orEmpty()

    SaltDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = !saving, dismissOnBackPress = !saving),
        title = { Text("编辑标签与封面") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f)),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AnimatedContent(
                    targetState = loading to (tags != null),
                    transitionSpec = {
                        fadeIn(tween(200, easing = FastOutSlowInEasing))
                            .togetherWith(fadeOut(tween(130, easing = FastOutSlowInEasing)))
                            .using(SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 0.86f, stiffness = 420f) })
                    },
                    label = "audioTagBody",
                ) { (isLoading, hasTags) ->
                    when {
                        isLoading -> {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                                )
                                Text(
                                    "正在读取音频标签…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        hasTags -> {
                            val draft = tags
                            if (draft != null) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(draft.title, { editedTitle = it; tags = draft.copy(title = it) }, Modifier.fillMaxWidth().saltTrackFocusedInput(),
                                        label = { Text("标题") }, singleLine = true, enabled = !saving)
                                    OutlinedTextField(draft.artist, { editedArtist = it; tags = draft.copy(artist = it) }, Modifier.fillMaxWidth().saltTrackFocusedInput(),
                                        label = { Text("歌手") }, singleLine = true, enabled = !saving)
                                    OutlinedTextField(draft.album, { editedAlbum = it; tags = draft.copy(album = it) }, Modifier.fillMaxWidth().saltTrackFocusedInput(),
                                        label = { Text("专辑") }, singleLine = true, enabled = !saving)
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        AnimatedContent(
                                            targetState = preview,
                                            transitionSpec = {
                                                (fadeIn(tween(200)) + scaleIn(tween(200), initialScale = 0.90f))
                                                    .togetherWith(fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.92f))
                                            },
                                            label = "audioTagCoverPreview",
                                        ) { bitmap ->
                                            if (bitmap != null) {
                                                Image(
                                                    bitmap,
                                                    contentDescription = "封面",
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)),
                                                )
                                            }
                                        }
                                        SaltTonalButton(enabled = !saving, onClick = { coverPicker.launch(arrayOf("image/jpeg", "image/png")) }) {
                                            Text("替换封面")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                AnimatedVisibility(
                    visible = saving,
                    enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                    exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                    )
                }
                AnimatedVisibility(
                    visible = !error.isNullOrBlank(),
                    enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                    exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                ) {
                    Text(lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            SaltTextButton(enabled = tags != null && snapshot != null && !saving, onClick = {
                val draft = tags
                val original = snapshot
                if (draft != null && original != null && !saving) {
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            toolbox.saveTags(uri, draft, original, image)
                        } catch (e: CancellationException) {
                            saving = false
                            throw e
                        } catch (e: Exception) {
                            saving = false
                            error = (e as? BiliException)?.message ?: "无法写入音频标签，请检查文件权限。"
                            return@launch
                        }
                        dismissWithAnimation(onSaved)
                    }
                }
            }) { SaltAnimatedButtonText(if (saving) "保存中…" else "保存") }
        },
        dismissButton = {
            SaltTextButton(onClick = { dismissWithAnimation(onDismiss) }, enabled = !saving) { Text("取消") }
        },
    )
}

private suspend fun readCoverPreview(context: Context, uri: Uri?, bytes: ByteArray?): ImageBitmap? =
    withContext(Dispatchers.IO) {
        fun open(): InputStream? = if (uri != null) context.contentResolver.openInputStream(uri) else bytes?.inputStream()
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxSide <= 0) return@withContext null
            val options = BitmapFactory.Options().apply { inSampleSize = maxOf(1, Integer.highestOneBit(maxSide / 256)) }
            open()?.use { BitmapFactory.decodeStream(it, null, options)?.asImageBitmap() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
