package io.github.bilidownload.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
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
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.core.net.toUri
import io.github.bilidownload.AppUpdateCheckState
import io.github.bilidownload.AppUpdateDownloader
import io.github.bilidownload.BiliApplication
import io.github.bilidownload.BiliException
import io.github.bilidownload.MediaSize
import io.github.bilidownload.UpdateDownloadChannel
import io.github.bilidownload.UpdateDownloadProgress
import io.github.bilidownload.UpdateDownloadResult
import io.github.bilidownload.saltColors
import io.github.bilidownload.ui.components.BadgeTone
import io.github.bilidownload.ui.components.SaltAnimatedButtonText
import io.github.bilidownload.ui.components.SaltDialog
import io.github.bilidownload.ui.components.SaltDropdownMenu
import io.github.bilidownload.ui.components.SaltDropdownMenuItem
import io.github.bilidownload.ui.components.SaltStatusBadge
import io.github.bilidownload.ui.components.SaltTextButton
import io.github.bilidownload.ui.components.SaltTonalButton
import io.github.bilidownload.ui.components.saltTrackFocusedInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun InAppUpdateDialog(
    available: AppUpdateCheckState.UpdateAvailable,
    onDismiss: () -> Unit,
    onOpenReleasePage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val network = BiliApplication.networkSettings.current
    val networkHint = remember(network) { AppUpdateDownloader.describeCurrentNetworkMode(network) }

    var channel by remember { mutableStateOf(UpdateDownloadChannel.Auto) }
    var channelMenuOpen by remember { mutableStateOf(false) }
    var customMirror by remember { mutableStateOf("") }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<UpdateDownloadProgress?>(null) }
    var downloaded by remember { mutableStateOf<UpdateDownloadResult?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var needsInstallPermission by remember { mutableStateOf(false) }

    fun triggerInstall(result: UpdateDownloadResult) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            needsInstallPermission = true
            return
        }
        needsInstallPermission = false
        runCatching {
            AppUpdateDownloader.installApk(context, result.apkFile)
        }.onFailure {
            errorMessage = "无法拉起系统安装界面，请点击下方按钮重试或前往发布页手动安装。"
        }
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        val ready = downloaded ?: return@rememberLauncherForActivityResult
        if (context.packageManager.canRequestPackageInstalls()) {
            needsInstallPermission = false
            triggerInstall(ready)
        }
    }

    val downloading = downloadJob != null

    fun startDownload() {
        if (downloading) return
        errorMessage = null
        needsInstallPermission = false
        downloaded = null
        progress = UpdateDownloadProgress(null, 0L, available.latest.assetBytes, 0.0, "准备连接", "正在准备下载新版本…")
        downloadJob = scope.launch {
            try {
                val res = AppUpdateDownloader.download(
                    context = context.applicationContext,
                    release = available.latest,
                    supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    channel = channel,
                    customMirrorPrefix = customMirror,
                    network = BiliApplication.networkSettings.current,
                ) { update ->
                    progress = update
                }
                downloaded = res
                downloadJob = null
                triggerInstall(res)
            } catch (e: CancellationException) {
                downloadJob = null
                progress = null
                throw e
            } catch (e: Exception) {
                downloadJob = null
                errorMessage = (e as? BiliException)?.message ?: "下载失败，请切换镜像线路或检查代理设置。"
            }
        }
    }

    SaltDialog(
        onDismissRequest = {
            if (!downloading) onDismiss()
        },
        properties = DialogProperties(dismissOnClickOutside = !downloading, dismissOnBackPress = !downloading),
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("发现新版本 v${available.latest.version}")
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SaltStatusBadge("v${available.currentVersion}", BadgeTone.Neutral)
                    Text("→", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SaltStatusBadge("v${available.latest.version}", BadgeTone.Accent)
                    available.latest.assetBytes?.takeIf { it > 0L }?.let { size ->
                        SaltStatusBadge(MediaSize.format(size), BadgeTone.Neutral)
                    }
                }
            }
        },
        text = {
            var lastError by remember { mutableStateOf("") }
            if (!errorMessage.isNullOrBlank()) lastError = errorMessage.orEmpty()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f)),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val notes = available.latest.notes.ifBlank { "暂无更新说明，可点击「查看发布页」了解详情。" }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = saltColors().subCard,
                    border = BorderStroke(1.dp, saltColors().subtleBorder),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 170.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = notes,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Route & proxy selector
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "下载线路",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = networkHint,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(modifier = Modifier.fillMaxWidth()) {
                        SaltTonalButton(
                            onClick = { if (!downloading) channelMenuOpen = true },
                            enabled = !downloading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            SaltAnimatedButtonText(channel.label)
                        }
                        SaltDropdownMenu(expanded = channelMenuOpen, onDismissRequest = { channelMenuOpen = false }) {
                            for (option in UpdateDownloadChannel.entries) {
                                SaltDropdownMenuItem(
                                    text = option.label,
                                    selected = option == channel,
                                    onClick = {
                                        channel = option
                                        channelMenuOpen = false
                                        errorMessage = null
                                    },
                                )
                            }
                        }
                    }
                    AnimatedVisibility(
                        visible = channel == UpdateDownloadChannel.CustomMirror,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        OutlinedTextField(
                            value = customMirror,
                            onValueChange = { customMirror = it; errorMessage = null },
                            modifier = Modifier.fillMaxWidth().saltTrackFocusedInput(),
                            enabled = !downloading,
                            singleLine = true,
                            label = { Text("HTTPS 镜像站前缀") },
                            placeholder = { Text("例如 https://gh-proxy.com/") },
                        )
                    }
                }

                // Animated live progress card
                val currentProgress = progress
                AnimatedVisibility(
                    visible = currentProgress != null || downloaded != null,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = saltColors().subCard,
                        border = BorderStroke(1.dp, saltColors().subtleBorder),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateContentSize(animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f))
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val p = currentProgress
                            val ready = downloaded
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                SaltStatusBadge(
                                    text = ready?.routeLabel ?: p?.routeLabel ?: "连接中",
                                    tone = if (ready != null) BadgeTone.Success else BadgeTone.Accent,
                                )
                                val pctText = when {
                                    ready != null -> "100%"
                                    p?.fraction != null -> String.format(Locale.US, "%.1f%%", p.fraction * 100f)
                                    else -> ""
                                }
                                if (pctText.isNotEmpty()) {
                                    Text(pctText, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                }
                            }

                            val frac = if (ready != null) 1f else p?.fraction
                            if (frac != null) {
                                val animatedFrac by animateFloatAsState(
                                    targetValue = frac.coerceIn(0f, 1f),
                                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                                    label = "updateDownloadProgress",
                                )
                                LinearProgressIndicator(
                                    progress = { animatedFrac },
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                val transferText = when {
                                    ready != null -> "${MediaSize.format(ready.fileBytes)} / ${MediaSize.format(ready.fileBytes)}"
                                    p != null && p.totalBytes != null && p.totalBytes > 0L ->
                                        "${MediaSize.format(p.receivedBytes)} / ${MediaSize.format(p.totalBytes)}"
                                    p != null && p.receivedBytes > 0L -> "已下载 ${MediaSize.format(p.receivedBytes)}"
                                    else -> "连接中…"
                                }
                                Text(transferText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val speedText = when {
                                    ready != null -> "校验通过"
                                    p != null && p.bytesPerSecond > 1024.0 -> formatSpeed(p.bytesPerSecond)
                                    else -> ""
                                }
                                if (speedText.isNotEmpty()) {
                                    Text(speedText, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
                                }
                            }

                            val stageText = when {
                                needsInstallPermission -> "安装包已校验通过，需授权「安装未知应用」后即可自动安装。"
                                ready != null -> "安装包已校验通过，正在拉起系统安装界面…"
                                else -> p?.stage.orEmpty()
                            }
                            AnimatedContent(
                                targetState = stageText,
                                transitionSpec = {
                                    (fadeIn(tween(170, easing = FastOutSlowInEasing)) +
                                        slideInVertically(tween(170, easing = FastOutSlowInEasing)) { it / 4 })
                                        .togetherWith(
                                            fadeOut(tween(115, easing = FastOutSlowInEasing)) +
                                                slideOutVertically(tween(115, easing = FastOutSlowInEasing)) { -it / 4 },
                                        )
                                        .using(SizeTransform(clip = false))
                                },
                                label = "updateStageText",
                            ) { text ->
                                if (text.isNotEmpty()) {
                                    Text(
                                        text = text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                AnimatedVisibility(
                    visible = !errorMessage.isNullOrBlank(),
                    enter = expandVertically(spring(dampingRatio = 0.86f, stiffness = 420f)) + fadeIn(tween(170)),
                    exit = shrinkVertically(spring(dampingRatio = 0.90f, stiffness = 460f)) + fadeOut(tween(130)),
                ) {
                    Text(lastError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            val confirmAction = when {
                downloading -> "downloading"
                needsInstallPermission && downloaded != null -> "grant"
                downloaded != null -> "install"
                errorMessage != null -> "retry"
                else -> "start"
            }
            AnimatedContent(
                targetState = confirmAction,
                transitionSpec = {
                    (fadeIn(tween(180, easing = FastOutSlowInEasing)) +
                        scaleIn(tween(180, easing = FastOutSlowInEasing), initialScale = 0.92f))
                        .togetherWith(
                            fadeOut(tween(120, easing = FastOutSlowInEasing)) +
                                scaleOut(tween(120, easing = FastOutSlowInEasing), targetScale = 0.92f),
                        )
                        .using(SizeTransform(clip = false))
                },
                label = "updateConfirmBtn",
            ) { action ->
                when (action) {
                    "downloading" -> Spacer(Modifier.width(0.dp))
                    "grant" -> {
                        SaltTextButton(onClick = {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                "package:${context.packageName}".toUri(),
                            )
                            unknownSourcesLauncher.launch(intent)
                        }) { Text("前往授权安装") }
                    }
                    "install" -> {
                        SaltTextButton(onClick = { downloaded?.let(::triggerInstall) }) { Text("立即安装") }
                    }
                    "retry" -> {
                        SaltTextButton(onClick = ::startDownload) { Text("重试下载") }
                    }
                    else -> {
                        SaltTextButton(onClick = ::startDownload) { Text("立即下载更新") }
                    }
                }
            }
        },
        dismissButton = {
            AnimatedVisibility(
                visible = !downloading,
                enter = fadeIn(tween(180)) + scaleIn(tween(180), initialScale = 0.92f),
                exit = fadeOut(tween(120)) + scaleOut(tween(120), targetScale = 0.92f),
            ) {
                SaltTextButton(onClick = {
                    val releaseUrl = available.latest.releaseUrl
                    dismissWithAnimation {
                        onDismiss()
                        onOpenReleasePage(releaseUrl)
                    }
                }) { Text("查看发布页") }
            }
            SaltTextButton(onClick = {
                if (downloading) {
                    downloadJob?.cancel()
                } else {
                    dismissWithAnimation(onDismiss)
                }
            }) { SaltAnimatedButtonText(if (downloading) "取消下载" else "稍后再说") }
        },
    )
}

private fun formatSpeed(bytesPerSec: Double): String =
    if (bytesPerSec >= 1_048_576.0) String.format(Locale.US, "%.2f MB/s", bytesPerSec / 1_048_576.0)
    else String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
