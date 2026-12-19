package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File

internal enum class AudioExportRoute { Copy, FFmpegFirst, PlatformFirst, FFmpegOnly }

internal fun audioExportRoute(files: List<File>, selection: AudioOutput, youtube: Boolean): AudioExportRoute {
    if (selection.mp3Kbps > 0) return AudioExportRoute.FFmpegOnly
    val source = files.singleOrNull()?.takeUnless { selection.track.mixed }
    val extension = selection.extension
    if (source != null) {
        val unchanged = when (extension) {
            ".mp3", ".flac", ".opus" -> {
                val head = ByteArray(8)
                val size = source.inputStream().use { it.read(head) }
                val expected = if (extension == ".opus") ".ogg" else extension
                size > 0 && AudioSniff.knownExtension(head.copyOf(size)) == expected
            }
            ".m4a" -> canSaveMp4Directly(source, audioOnly = true)
            else -> false
        }
        if (unchanged) return AudioExportRoute.Copy
        // YouTube's WebM streams arrive as .track files. Avoid one extractor/muxer round trip per packet.
        if (youtube && extension == ".opus") return AudioExportRoute.FFmpegFirst
    }
    return if (extension == ".opus" || extension == ".m4a") AudioExportRoute.PlatformFirst
        else AudioExportRoute.FFmpegOnly
}

internal suspend fun remuxAudio(
    output: File, ffmpegFirst: Boolean, ffmpeg: suspend () -> Unit, platform: suspend () -> Unit,
) {
    val context = currentCoroutineContext()
    context.ensureActive()
    try {
        if (ffmpegFirst) ffmpeg() else platform()
    } catch (e: CancellationException) {
        throw e
    } catch (first: Exception) {
        context.ensureActive()
        output.delete()
        try {
            if (ffmpegFirst) platform() else ffmpeg()
        } catch (e: CancellationException) {
            throw e
        } catch (second: Exception) {
            context.ensureActive()
            output.delete()
            second.addSuppressed(first)
            throw second
        }
    }
}
