package io.github.bilidownload

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.PriorityQueue
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.roundToInt

internal data class UgoiraFrameSpec(
    val file: File,
    val delayMs: Int,
)

internal data class UgoiraRgbaFrame(
    val width: Int,
    val height: Int,
    val argb: IntArray,
    val delayMs: Int,
)

internal object UgoiraGifEncoder {
    private const val MAX_DIMENSION = 640
    private const val DEFAULT_DELAY_MS = 60

    fun parseConcatFile(concatFile: File): List<UgoiraFrameSpec> {
        if (!concatFile.isFile) return emptyList()
        val baseDir = concatFile.parentFile ?: File(".")
        val entries = mutableListOf<Pair<File, Int?>>()
        var pendingFile: File? = null
        for (rawLine in concatFile.readLines(Charsets.UTF_8)) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            when {
                line.startsWith("file ", ignoreCase = true) -> {
                    pendingFile?.let { entries += it to null }
                    val rawPath = line.substring(5).trim().let { token ->
                        if (token.length >= 2 && ((token.startsWith("'") && token.endsWith("'")) || (token.startsWith("\"") && token.endsWith("\"")))) {
                            token.substring(1, token.length - 1).replace("'\\''", "'")
                        } else {
                            token
                        }
                    }
                    val resolved = File(rawPath).let { candidate ->
                        if (candidate.isAbsolute) candidate else File(baseDir, rawPath)
                    }
                    pendingFile = resolved
                }
                line.startsWith("duration ", ignoreCase = true) -> {
                    val sec = line.substring(9).trim().toDoubleOrNull()
                    val ms = if (sec != null && sec.isFinite() && sec > 0.0) {
                        (sec * 1000.0).roundToInt().coerceIn(20, 60_000)
                    } else {
                        DEFAULT_DELAY_MS
                    }
                    val file = pendingFile
                    if (file != null) {
                        entries += file to ms
                        pendingFile = null
                    }
                }
            }
        }
        // FFmpeg concat demuxer repeats the final `file '...'` line without a duration; skip that trailing duplicate.
        val trailing = pendingFile
        if (trailing != null) {
            val last = entries.lastOrNull()
            if (last == null || last.first.canonicalPath != trailing.canonicalPath || last.second == null) {
                entries += trailing to DEFAULT_DELAY_MS
            }
        }
        return entries.map { (file, ms) -> UgoiraFrameSpec(file, ms ?: DEFAULT_DELAY_MS) }
    }

    suspend fun encodeFromConcat(
        concatFile: File,
        output: File,
        onProgress: ((Float) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        val specs = parseConcatFile(concatFile).filter { it.file.isFile }
        if (specs.isEmpty()) throw BiliException("动图帧列表为空，无法生成 GIF。")

        val firstBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(specs.first().file.absolutePath, firstBounds)
        if (firstBounds.outWidth <= 0 || firstBounds.outHeight <= 0) {
            throw BiliException("无法解码动图帧，请重试。")
        }
        val (targetW, targetH) = computeTargetSize(firstBounds.outWidth, firstBounds.outHeight, MAX_DIMENSION)

        val staged = File(output.parentFile, "${output.name}.tmp")
        try {
            BufferedOutputStream(FileOutputStream(staged), 64 * 1024).use { out ->
                writeGifHeader(out, targetW, targetH)
                val pixels = IntArray(targetW * targetH)
                for (index in specs.indices) {
                    coroutineContext.ensureActive()
                    val spec = specs[index]
                    val bitmap = decodeScaledBitmap(spec.file, targetW, targetH)
                        ?: throw BiliException("动图第 ${index + 1} 帧解码失败，请重试。")
                    try {
                        bitmap.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
                    } finally {
                        bitmap.recycle()
                    }
                    writeGifFrame(out, targetW, targetH, pixels, spec.delayMs)
                    onProgress?.invoke(((index + 1).toFloat() / specs.size.toFloat()).coerceIn(0f, 1f))
                }
                out.write(0x3B)
                out.flush()
            }
            if (output.exists()) output.delete()
            if (!staged.renameTo(output)) {
                staged.copyTo(output, overwrite = true)
                staged.delete()
            }
        } catch (e: Exception) {
            staged.delete()
            throw e
        }
    }

    internal fun encodeRgbaFrames(
        frames: List<UgoiraRgbaFrame>,
        output: OutputStream,
        onProgress: ((Float) -> Unit)? = null,
    ) {
        if (frames.isEmpty()) throw IllegalArgumentException("frames must not be empty")
        val width = frames.first().width
        val height = frames.first().height
        require(width in 1..65535 && height in 1..65535) { "Invalid GIF dimensions" }
        writeGifHeader(output, width, height)
        for (i in frames.indices) {
            val frame = frames[i]
            require(frame.width == width && frame.height == height) { "Frame dimensions must match" }
            require(frame.argb.size >= width * height) { "Frame pixel buffer too small" }
            writeGifFrame(output, width, height, frame.argb, frame.delayMs)
            onProgress?.invoke(((i + 1).toFloat() / frames.size.toFloat()).coerceIn(0f, 1f))
        }
        output.write(0x3B)
        output.flush()
    }

    internal fun computeTargetSize(srcW: Int, srcH: Int, maxDim: Int): Pair<Int, Int> {
        if (srcW <= maxDim && srcH <= maxDim) return srcW to srcH
        val scale = maxDim.toDouble() / max(srcW, srcH).toDouble()
        val w = (srcW * scale).roundToInt().coerceAtLeast(1)
        val h = (srcH * scale).roundToInt().coerceAtLeast(1)
        return w to h
    }

    private fun decodeScaledBitmap(file: File, targetW: Int, targetH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        if (decoded.width == targetW && decoded.height == targetH) return decoded
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    private fun writeGifHeader(out: OutputStream, width: Int, height: Int) {
        // Header: GIF89a
        out.write(byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()))
        // Logical Screen Descriptor (no Global Color Table; each frame carries a 256-color Local Color Table)
        writeShortLE(out, width)
        writeShortLE(out, height)
        out.write(0x70) // Color resolution = 8 bits/channel, no GCT
        out.write(0x00) // Background color index
        out.write(0x00) // Pixel aspect ratio
        // NETSCAPE2.0 Application Extension for infinite looping
        out.write(
            byteArrayOf(
                0x21, 0xFF.toByte(), 0x0B,
                'N'.code.toByte(), 'E'.code.toByte(), 'T'.code.toByte(), 'S'.code.toByte(), 'C'.code.toByte(),
                'A'.code.toByte(), 'P'.code.toByte(), 'E'.code.toByte(), '2'.code.toByte(), '.'.code.toByte(), '0'.code.toByte(),
                0x03, 0x01, 0x00, 0x00, 0x00,
            ),
        )
    }

    private fun writeGifFrame(out: OutputStream, width: Int, height: Int, argb: IntArray, delayMs: Int) {
        val (palette, indices) = quantizeMedianCut(argb, width * height)

        // Graphic Control Extension
        val delayCs = ((delayMs + 5) / 10).coerceIn(2, 65535)
        out.write(0x21)
        out.write(0xF9)
        out.write(0x04)
        out.write(0x04) // Disposal = 1 (do not dispose), no transparency
        writeShortLE(out, delayCs)
        out.write(0x00) // Transparent color index
        out.write(0x00) // Block terminator

        // Image Descriptor
        out.write(0x2C)
        writeShortLE(out, 0)
        writeShortLE(out, 0)
        writeShortLE(out, width)
        writeShortLE(out, height)
        out.write(0x87) // Local Color Table Flag = 1, Size = 7 (256 entries)

        // Local Color Table (256 * 3 = 768 bytes)
        out.write(palette)

        // LZW Image Data
        writeLzwImageData(out, indices)
    }

    private class ColorBox(
        val bins: IntArray,
        val start: Int,
        val end: Int,
        val hist: IntArray,
    ) {
        var rMin = 31; var rMax = 0
        var gMin = 31; var gMax = 0
        var bMin = 31; var bMax = 0
        var totalPixels = 0L

        init {
            for (i in start until end) {
                val bin = bins[i]
                val count = hist[bin]
                totalPixels += count
                val r = (bin ushr 10) and 31
                val g = (bin ushr 5) and 31
                val b = bin and 31
                if (r < rMin) rMin = r; if (r > rMax) rMax = r
                if (g < gMin) gMin = g; if (g > gMax) gMax = g
                if (b < bMin) bMin = b; if (b > bMax) bMax = b
            }
        }

        val canSplit: Boolean get() = end - start > 1
        val priority: Long get() = totalPixels * max(1, max(rMax - rMin, max(gMax - gMin, bMax - bMin))).toLong()

        fun split(): Pair<ColorBox, ColorBox> {
            val rSpan = rMax - rMin
            val gSpan = gMax - gMin
            val bSpan = bMax - bMin
            val channel = when {
                rSpan >= gSpan && rSpan >= bSpan -> 0
                gSpan >= bSpan -> 1
                else -> 2
            }
            // Counting sort bins[start..end) by 5-bit channel value (0..31)
            val counts = IntArray(32)
            for (i in start until end) {
                val v = channelValue(bins[i], channel)
                counts[v]++
            }
            val offsets = IntArray(32)
            var sum = 0
            for (c in 0..31) {
                offsets[c] = sum
                sum += counts[c]
            }
            val temp = IntArray(end - start)
            for (i in start until end) {
                val bin = bins[i]
                val v = channelValue(bin, channel)
                temp[offsets[v]++] = bin
            }
            System.arraycopy(temp, 0, bins, start, temp.size)

            val half = totalPixels / 2L
            var acc = 0L
            var mid = start + 1
            for (i in start until end - 1) {
                acc += hist[bins[i]]
                mid = i + 1
                if (acc >= half) break
            }
            return ColorBox(bins, start, mid, hist) to ColorBox(bins, mid, end, hist)
        }

        private fun channelValue(bin: Int, channel: Int): Int = when (channel) {
            0 -> (bin ushr 10) and 31
            1 -> (bin ushr 5) and 31
            else -> bin and 31
        }
    }

    private fun quantizeMedianCut(argb: IntArray, count: Int): Pair<ByteArray, ByteArray> {
        val hist = IntArray(32_768)
        for (i in 0 until count) {
            val c = argb[i]
            val bin = ((c ushr 9) and 0x7C00) or ((c ushr 6) and 0x03E0) or ((c ushr 3) and 0x001F)
            hist[bin]++
        }
        var distinct = 0
        for (b in 0 until 32_768) {
            if (hist[b] > 0) distinct++
        }
        val bins = IntArray(distinct)
        var pos = 0
        for (b in 0 until 32_768) {
            if (hist[b] > 0) bins[pos++] = b
        }

        val palette = ByteArray(256 * 3)
        val lut = ByteArray(32_768)
        if (distinct == 0) {
            return palette to ByteArray(count)
        }

        val pq = PriorityQueue<ColorBox>(256) { a, b -> b.priority.compareTo(a.priority) }
        pq.add(ColorBox(bins, 0, distinct, hist))
        val finished = ArrayList<ColorBox>(256)
        while (pq.isNotEmpty() && pq.size + finished.size < 256) {
            val box = pq.poll()!!
            if (!box.canSplit) {
                finished += box
                continue
            }
            val (left, right) = box.split()
            pq.add(left)
            pq.add(right)
        }
        while (pq.isNotEmpty()) finished += pq.poll()!!

        for (paletteIdx in finished.indices) {
            val box = finished[paletteIdx]
            var rSum = 0L; var gSum = 0L; var bSum = 0L; var wSum = 0L
            for (i in box.start until box.end) {
                val bin = box.bins[i]
                val w = hist[bin].toLong()
                val r5 = (bin ushr 10) and 31
                val g5 = (bin ushr 5) and 31
                val b5 = bin and 31
                rSum += ((r5 shl 3) or (r5 ushr 2)) * w
                gSum += ((g5 shl 3) or (g5 ushr 2)) * w
                bSum += ((b5 shl 3) or (b5 ushr 2)) * w
                wSum += w
                lut[bin] = paletteIdx.toByte()
            }
            val denom = max(1L, wSum)
            val base = paletteIdx * 3
            palette[base] = (rSum / denom).toInt().coerceIn(0, 255).toByte()
            palette[base + 1] = (gSum / denom).toInt().coerceIn(0, 255).toByte()
            palette[base + 2] = (bSum / denom).toInt().coerceIn(0, 255).toByte()
        }

        val indices = ByteArray(count)
        for (i in 0 until count) {
            val c = argb[i]
            val bin = ((c ushr 9) and 0x7C00) or ((c ushr 6) and 0x03E0) or ((c ushr 3) and 0x001F)
            indices[i] = lut[bin]
        }
        return palette to indices
    }

    private fun writeLzwImageData(out: OutputStream, indices: ByteArray) {
        val minCodeSize = 8
        val clearCode = 1 shl minCodeSize // 256
        val eoiCode = clearCode + 1 // 257
        out.write(minCodeSize)

        val block = ByteArray(255)
        var blockLen = 0
        var bitBuf = 0
        var bitCount = 0

        fun flushBlock() {
            if (blockLen > 0) {
                out.write(blockLen)
                out.write(block, 0, blockLen)
                blockLen = 0
            }
        }

        fun emitCode(code: Int, codeSize: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += codeSize
            while (bitCount >= 8) {
                block[blockLen++] = (bitBuf and 0xFF).toByte()
                if (blockLen == 255) flushBlock()
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        // Open-addressing hash table for (prefix << 8) | k -> code
        val tableCap = 8192 // Power of 2, > 2x max 4096 entries
        val tableMask = tableCap - 1
        val keys = IntArray(tableCap)
        val vals = IntArray(tableCap)
        val stamps = IntArray(tableCap)
        var stamp = 1

        var codeSize = minCodeSize + 1 // 9
        var nextCode = eoiCode + 1 // 258

        emitCode(clearCode, codeSize)
        if (indices.isNotEmpty()) {
            var prefix = indices[0].toInt() and 0xFF
            for (i in 1 until indices.size) {
                val k = indices[i].toInt() and 0xFF
                val key = (prefix shl 8) or k
                var slot = ((key * 2654435761L).toInt() ushr 19) and tableMask
                var found = -1
                while (stamps[slot] == stamp) {
                    if (keys[slot] == key) {
                        found = vals[slot]
                        break
                    }
                    slot = (slot + 1) and tableMask
                }
                if (found >= 0) {
                    prefix = found
                } else {
                    emitCode(prefix, codeSize)
                    if (nextCode < 4096) {
                        keys[slot] = key
                        vals[slot] = nextCode
                        stamps[slot] = stamp
                        if (nextCode == (1 shl codeSize) && codeSize < 12) {
                            codeSize++
                        }
                        nextCode++
                    } else {
                        emitCode(clearCode, codeSize)
                        stamp++
                        if (stamp == 0) {
                            stamps.fill(0)
                            stamp = 1
                        }
                        codeSize = minCodeSize + 1
                        nextCode = eoiCode + 1
                    }
                    prefix = k
                }
            }
            emitCode(prefix, codeSize)
            if (nextCode == (1 shl codeSize) && codeSize < 12) {
                codeSize++
            }
        }
        emitCode(eoiCode, codeSize)
        if (bitCount > 0) {
            block[blockLen++] = (bitBuf and 0xFF).toByte()
        }
        flushBlock()
        out.write(0x00) // Block terminator
    }

    private fun writeShortLE(out: OutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
