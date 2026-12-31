package io.github.bilidownload

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class CoverDecodeSize(val maxWidthPx: Int, val maxHeightPx: Int) {
    Thumb(280, 180),
    Banner(760, 440),
}

private const val MAX_COVER_PIXELS = 1_048_576L

internal fun computeCoverSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    reqWidth: Int,
    reqHeight: Int,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || reqWidth <= 0 || reqHeight <= 0) return 1
    var sample = 1L
    while ((srcWidth / (sample * 2)) >= reqWidth && (srcHeight / (sample * 2)) >= reqHeight) {
        sample *= 2
    }
    // A very wide or tall cover can reach the requested short side before it is safe to decode.
    while (((srcWidth + sample - 1) / sample) * ((srcHeight + sample - 1) / sample) > MAX_COVER_PIXELS) {
        sample *= 2
    }
    return sample.toInt()
}

internal fun coverCacheKey(
    url: String,
    decodeSize: CoverDecodeSize,
    quality: CoverQualityPreset = CoverQualityPreset.Balanced,
): String = "${decodeSize.name}|${quality.key}|$url"

internal fun externalCoverReferer(host: String): String? {
    val normalized = host.lowercase(java.util.Locale.ROOT).trimEnd('.')
    return when {
        normalized == "pximg.net" || normalized.endsWith(".pximg.net") ||
            normalized == "pixiv.net" || normalized.endsWith(".pixiv.net") -> "https://www.pixiv.net/"
        normalized == "xhscdn.com" || normalized.endsWith(".xhscdn.com") -> "https://www.xiaohongshu.com/"
        normalized == "douyinpic.com" || normalized.endsWith(".douyinpic.com") ||
            normalized == "douyincdn.com" || normalized.endsWith(".douyincdn.com") ||
            normalized == "byteimg.com" || normalized.endsWith(".byteimg.com") -> "https://www.douyin.com/"
        normalized == "cdninstagram.com" || normalized.endsWith(".cdninstagram.com") ||
            normalized == "fbcdn.net" || normalized.endsWith(".fbcdn.net") -> "https://www.instagram.com/"
        normalized == "redd.it" || normalized.endsWith(".redd.it") ||
            normalized == "redditmedia.com" || normalized.endsWith(".redditmedia.com") -> "https://www.reddit.com/"
        normalized == "bcbits.com" || normalized.endsWith(".bcbits.com") -> "https://bandcamp.com/"
        else -> null
    }
}

private fun isBilibiliCoverHost(host: String): Boolean {
    val normalized = host.lowercase(java.util.Locale.ROOT).trimEnd('.')
    return normalized == "hdslb.com" || normalized.endsWith(".hdslb.com") ||
        normalized == "bilibili.com" || normalized.endsWith(".bilibili.com") ||
        normalized == "bilivideo.com" || normalized.endsWith(".bilivideo.com")
}

internal fun cachedCoverBytes(url: String, maxBytes: Int): ByteArray? = CoverCache.readCached(url, maxBytes)

private object CoverCache {
    private const val MAX_MEMORY_BYTES = 16 * 1024 * 1024 // 16 MiB
    private const val MAX_DISK_BYTES = 24L * 1024L * 1024L // 24 MiB
    private const val MAX_DOWNLOAD_BYTES = 8 * 1024 * 1024 // 8 MiB safety guard

    val memory = object : LruCache<String, ImageBitmap>(MAX_MEMORY_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int {
            return runCatching { value.asAndroidBitmap().allocationByteCount }
                .getOrElse { value.width * value.height * 2 }
                .coerceAtLeast(1024)
        }
    }

    private val loaderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<ImageBitmap?>>()
    private val fetchLimiter = Semaphore(4)
    private val diskWrites = AtomicInteger(0)

    private fun cacheDir(): File? = runCatching {
        File(BiliApplication.app.cacheDir, "covers").apply { if (!exists()) mkdirs() }
    }.getOrNull()

    private fun diskFileFor(url: String): File? {
        val dir = cacheDir() ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.img")
    }

    fun readCached(url: String, maxBytes: Int): ByteArray? = readCached(diskFileFor(url), maxBytes)

    private fun readCached(file: File?, maxBytes: Int): ByteArray? = runCatching {
        if (file == null || !file.isFile || file.length() !in 1L..maxBytes.toLong()) return null
        file.setLastModified(System.currentTimeMillis())
        file.readBytes()
    }.getOrNull()

    private fun schedulePruneIfNeeded() {
        if (diskWrites.incrementAndGet() % 24 != 0) return
        loaderScope.launch {
            runCatching {
                val dir = cacheDir() ?: return@launch
                val files = dir.listFiles()?.filter { it.isFile } ?: return@launch
                var total = files.sumOf { it.length() }
                if (total <= MAX_DISK_BYTES) return@launch
                val target = (MAX_DISK_BYTES * 3) / 4
                for (file in files.sortedBy { it.lastModified() }) {
                    if (total <= target) break
                    val len = file.length()
                    if (file.delete()) total -= len
                }
            }
        }
    }

    private fun decodeBytes(
        bytes: ByteArray,
        decodeSize: CoverDecodeSize,
        quality: CoverQualityPreset,
    ): ImageBitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val reqWidth = (decodeSize.maxWidthPx * quality.scaleFactor).toInt().coerceAtLeast(120)
        val reqHeight = (decodeSize.maxHeightPx * quality.scaleFactor).toInt().coerceAtLeast(80)
        val sample = computeCoverSampleSize(
            srcWidth = bounds.outWidth,
            srcHeight = bounds.outHeight,
            reqWidth = reqWidth,
            reqHeight = reqHeight,
        )
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (quality == CoverQualityPreset.High) {
                Bitmap.Config.ARGB_8888
            } else {
                Bitmap.Config.RGB_565
            }
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }

    private fun downloadRawBytes(url: String): ByteArray? = runCatching {
        val secure = if (url.startsWith("//")) "https:$url" else url.replaceFirst("http://", "https://")
        val uri = biliMediaHttpsUri(URI(secure)) ?: return@runCatching null
        val host = uri.host.orEmpty()
        val conn = if (isBilibiliCoverHost(host)) {
            BiliApplication.api.connection(uri.toString(), cookieOverride = "")
        } else {
            BiliApplication.networkSettings.current.openConnection(uri).apply {
                connectTimeout = 7000
                readTimeout = 10000
                instanceFollowRedirects = true
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
                )
                setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                externalCoverReferer(host)?.let { referer ->
                    setRequestProperty("Referer", referer)
                }
            }
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(32 * 1024)
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_DOWNLOAD_BYTES) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    suspend fun load(
        url: String,
        decodeSize: CoverDecodeSize,
        quality: CoverQualityPreset = CoverQualityPreset.Balanced,
    ): ImageBitmap? {
        val key = coverCacheKey(url, decodeSize, quality)
        memory.get(key)?.let { return it }

        val deferred = inFlight.computeIfAbsent(key) {
            loaderScope.async {
                try {
                    fetchLimiter.withPermit {
                        memory.get(key)?.let { return@withPermit it }
                        val file = diskFileFor(url)
                        val bytes = readCached(file, MAX_DOWNLOAD_BYTES) ?: downloadRawBytes(url)?.also { downloaded ->
                            if (file != null && downloaded.isNotEmpty()) {
                                runCatching {
                                    // Thumb and banner loads for the same URL can finish concurrently.
                                    val tmp = File.createTempFile("cover-", ".tmp", file.parentFile)
                                    try {
                                        tmp.writeBytes(downloaded)
                                        if (tmp.renameTo(file)) schedulePruneIfNeeded()
                                    } finally {
                                        tmp.delete()
                                    }
                                }
                            }
                        } ?: return@withPermit null

                        decodeBytes(bytes, decodeSize, quality)?.also { decoded ->
                            memory.put(key, decoded)
                        }
                    }
                } finally {
                    inFlight.remove(key)
                }
            }
        }
        return withContext(Dispatchers.IO) { deferred.await() }
    }
}

internal object CoverBackdropSignal {
    var version by mutableIntStateOf(0)
}

private enum class CoverStatus { Loading, Loaded, Empty }

@Composable
fun Cover(
    url: String,
    modifier: Modifier,
    cornerRadius: Dp = 12.dp,
    decodeSize: CoverDecodeSize = CoverDecodeSize.Banner,
    notifyBackdrop: Boolean = true,
) {
    val coverQuality = LocalVisualPerformance.current.coverQuality
    val cacheKey = remember(url, decodeSize, coverQuality) {
        if (url.isBlank()) "" else coverCacheKey(url, decodeSize, coverQuality)
    }
    val initialBitmap = remember(cacheKey) { if (cacheKey.isEmpty()) null else CoverCache.memory.get(cacheKey) }
    var bitmap by remember(cacheKey) { mutableStateOf(initialBitmap) }
    var status by remember(cacheKey) {
        mutableStateOf(
            when {
                url.isBlank() -> CoverStatus.Empty
                initialBitmap != null -> CoverStatus.Loaded
                else -> CoverStatus.Loading
            },
        )
    }
    val imageAlpha = remember(cacheKey) { Animatable(if (initialBitmap != null) 1f else 0f) }

    LaunchedEffect(cacheKey) {
        if (url.isBlank()) {
            status = CoverStatus.Empty
            return@LaunchedEffect
        }
        val cached = CoverCache.memory.get(cacheKey)
        if (cached != null) {
            bitmap = cached
            status = CoverStatus.Loaded
            imageAlpha.snapTo(1f)
            return@LaunchedEffect
        }
        status = CoverStatus.Loading
        val loaded = CoverCache.load(url, decodeSize, coverQuality)
        if (loaded != null) {
            bitmap = loaded
            status = CoverStatus.Loaded
            imageAlpha.snapTo(0f)
            imageAlpha.animateTo(1f, tween(180))
            if (notifyBackdrop) {
                CoverBackdropSignal.version++
            }
        } else {
            status = CoverStatus.Empty
        }
    }

    val salt = saltColors()
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    Box(
        modifier = modifier
            .clip(shape)
            .background(salt.subCard),
        contentAlignment = Alignment.Center,
    ) {
        when (status) {
            CoverStatus.Loaded -> bitmap?.let {
                Image(
                    bitmap = it,
                    contentDescription = "视频封面",
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = imageAlpha.value },
                    contentScale = ContentScale.Crop,
                )
            }
            CoverStatus.Loading -> {
                val skeletonColor = MaterialTheme.colorScheme.outlineVariant
                val transition = rememberInfiniteTransition(label = "coverSkeleton")
                val alphaState = transition.animateFloat(
                    initialValue = 0.25f,
                    targetValue = 0.55f,
                    animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
                    label = "skeletonAlpha",
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(skeletonColor.copy(alpha = alphaState.value))
                        },
                )
            }
            CoverStatus.Empty -> {
                Icon(
                    painter = painterResource(R.drawable.ic_video_placeholder),
                    contentDescription = null,
                    modifier = Modifier.size(26.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                )
            }
        }
    }
}
