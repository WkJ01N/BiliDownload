package io.github.bilidownload.ui.screens

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltDropdownMenu
import io.github.bilidownload.ui.components.SaltDropdownMenuItem
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.SaltTonalButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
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

private data class AudioBatch(val files: List<Uri>, val unlock: Boolean)
private data class AudioBatchProgress(val index: Int, val total: Int, val name: String)

@Composable
internal fun rememberAudioToolbox(onTagsSaved: () -> Unit): AudioToolboxActions {
    val context = LocalContext.current
    val toolbox = remember(context) { AudioToolbox(context) }
    var batch by remember { mutableStateOf<AudioBatch?>(null) }
    var tagFile by remember { mutableStateOf<Uri?>(null) }
    val unlockPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty()) batch = AudioBatch(files, unlock = true)
    }
    val transcodePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty()) batch = AudioBatch(files, unlock = false)
    }
    val tagPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { file ->
        tagFile = file
    }

    batch?.let { AudioBatchDialog(toolbox, it) { batch = null } }
    tagFile?.let { uri ->
        AudioTagDialog(toolbox, uri, onDismiss = { tagFile = null }, onSaved = {
            tagFile = null
            onTagsSaved()
        })
    }

    return AudioToolboxActions(
        // Some providers label encrypted formats as application/octet-stream.
        unlock = { unlockPicker.launch(arrayOf("*/*")) },
        transcode = { transcodePicker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
        editTags = { tagPicker.launch(arrayOf("audio/*", "application/ogg", "application/octet-stream")) },
    )
}

@Composable
private fun AudioBatchDialog(toolbox: AudioToolbox, batch: AudioBatch, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var format by remember(batch) { mutableStateOf(if (batch.unlock) LocalAudioFormat.Original else LocalAudioFormat.Mp3_320) }
    var replayGain by remember(batch) { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember(batch) { mutableStateOf(AudioBatchProgress(0, batch.files.size, "")) }
    var outcome by remember(batch) { mutableStateOf<LocalAudioUnlock.Outcome?>(null) }
    var error by remember(batch) { mutableStateOf<String?>(null) }
    var canceled by remember(batch) { mutableStateOf(false) }
    val choices = if (batch.unlock) LocalAudioFormat.entries.filter { it != LocalAudioFormat.Wav && it != LocalAudioFormat.Ogg }
    else LocalAudioFormat.entries.filter { it != LocalAudioFormat.Original }
    val running = job != null

    fun start() {
        if (job != null) return
        error = null
        canceled = false
        progress = AudioBatchProgress(0, batch.files.size, "")
        val request = scope.launch(start = CoroutineStart.LAZY) {
            try {
                outcome = toolbox.process(batch.files, batch.unlock, format, replayGain) { index, total, name ->
                    scope.launch { progress = AudioBatchProgress(index, total, name) }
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

    SaltDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = !running, dismissOnBackPress = !running),
        title = { Text(if (batch.unlock) "解锁本地音频" else "批量转码") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val completed = outcome
                when {
                    running -> {
                        LinearProgressIndicator(progress = { progress.index.toFloat() / progress.total.coerceAtLeast(1) },
                            modifier = Modifier.fillMaxWidth())
                        Text("${progress.index.coerceAtMost(progress.total - 1) + 1}/${progress.total} ${progress.name}",
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    completed != null -> {
                        Text("成功 ${completed.unlocked} 个 · 失败 ${completed.failures.size} 个")
                        for (notice in completed.failures + completed.warnings) Text(notice, style = MaterialTheme.typography.bodySmall)
                    }
                    canceled -> Text("已取消，已保存的文件可在目标目录查看。")
                    else -> {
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
                            Checkbox(checked = replayGain, onCheckedChange = null)
                            Text("写入音量均衡信息（ReplayGain）")
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            if (!running) {
                val finished = outcome != null || canceled
                SaltTextButton(onClick = { if (finished) dismissWithAnimation(onDismiss) else start() }) {
                    Text(if (finished) "完成" else "开始")
                }
            }
        },
        dismissButton = {
            if (running || outcome == null && !canceled) SaltTextButton(onClick = {
                if (running) job?.cancel() else dismissWithAnimation(onDismiss)
            }) { Text("取消") }
        },
    )
}

@Composable
private fun AudioFormatChooser(format: LocalAudioFormat, choices: List<LocalAudioFormat>, onSelect: (LocalAudioFormat) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("输出格式", modifier = Modifier.weight(1f))
        Box {
            SaltTonalButton(onClick = { opened = true }) { Text(format.label) }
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

@Composable
private fun AudioTagDialog(toolbox: AudioToolbox, uri: Uri, onDismiss: () -> Unit, onSaved: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var tags by remember(uri) { mutableStateOf<LocalAudioTags?>(null) }
    var snapshot by remember(uri) { mutableStateOf<AudioFileSnapshot?>(null) }
    var image by remember(uri) { mutableStateOf<Uri?>(null) }
    var loading by remember(uri) { mutableStateOf(true) }
    var saving by remember(uri) { mutableStateOf(false) }
    var error by remember(uri) { mutableStateOf<String?>(null) }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen ->
        if (chosen != null) { image = chosen; error = null }
    }
    LaunchedEffect(uri) {
        try {
            val edit = toolbox.readTags(uri)
            snapshot = edit.snapshot
            tags = edit.tags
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

    SaltDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnClickOutside = !saving, dismissOnBackPress = !saving),
        title = { Text("编辑标签与封面") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                tags?.let { draft ->
                    OutlinedTextField(draft.title, { tags = draft.copy(title = it) }, Modifier.fillMaxWidth(),
                        label = { Text("标题") }, singleLine = true, enabled = !saving)
                    OutlinedTextField(draft.artist, { tags = draft.copy(artist = it) }, Modifier.fillMaxWidth(),
                        label = { Text("歌手") }, singleLine = true, enabled = !saving)
                    OutlinedTextField(draft.album, { tags = draft.copy(album = it) }, Modifier.fillMaxWidth(),
                        label = { Text("专辑") }, singleLine = true, enabled = !saving)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        preview?.let {
                            Image(it, contentDescription = "封面", contentScale = ContentScale.Crop,
                                modifier = Modifier.size(56.dp).clip(RoundedCornerShape(8.dp)))
                        }
                        SaltTonalButton(enabled = !saving, onClick = { coverPicker.launch(arrayOf("image/jpeg", "image/png")) }) {
                            Text("替换封面")
                        }
                    }
                }
                if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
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
            }) { Text("保存") }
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
