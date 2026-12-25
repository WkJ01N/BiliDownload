package io.github.bilidownload

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

internal enum class BiliDanmakuFormat(val setting: String, val label: String) {
    Off("off", "关闭"),
    Xml("xml", "外挂 XML 文件"),
    Ass("ass", "外挂 ASS 字幕文件"),
    EmbedMkv("embed_mkv", "内嵌弹幕（MKV，可开关）"),
    BurnMp4("burn_mp4", "烧录弹幕（MP4，硬件加速）");

    val androidFormat: BiliDanmakuFormat get() = this

    companion object {
        fun fromSetting(value: String?): BiliDanmakuFormat = entries.firstOrNull { it.setting == value } ?: Off
    }
}

internal suspend fun BiliApi.getDanmakuComments(item: MediaItem): List<DanmakuComment>? {
    if (item.cid <= 0 || item.usesBridge || item.netease != null) return null
    val segmented = tryFetchSegmentedDanmaku(item)
    if (!segmented.isNullOrEmpty()) return segmented
    val xmlSidecar = getDanmaku(item, BiliDanmakuFormat.Xml) ?: return null
    return withContext(Dispatchers.Default) {
        val coroutine = currentCoroutineContext()
        BiliDanmaku.parseXmlComments(xmlSidecar.bytes) { coroutine.ensureActive() }
    }
}

private suspend fun BiliApi.tryFetchSegmentedDanmaku(item: MediaItem): List<DanmakuComment>? =
    kotlinx.coroutines.withTimeoutOrNull(20_000L) {
        try {
            var totalSegments = 1
            val viewUrl = if (item.aid > 0) {
                "https://api.bilibili.com/x/v2/dm/web/view?type=1&oid=${item.cid}&pid=${item.aid}"
            } else {
                "https://api.bilibili.com/x/v2/dm/web/view?type=1&oid=${item.cid}"
            }
            val viewBytes = fetchDanmakuBinary(viewUrl)
            if (viewBytes != null && viewBytes.isNotEmpty()) {
                val meta = DanmakuProtobuf.parseViewReply(viewBytes)
                if (meta.state == 1) return@withTimeoutOrNull emptyList()
                if (meta.totalSegments > 0) totalSegments = meta.totalSegments.coerceIn(1, 30)
            }
            val gate = kotlinx.coroutines.sync.Semaphore(4)
            val segments = coroutineScope {
                (1..totalSegments).map { segIdx ->
                    async(Dispatchers.IO) {
                        gate.acquire()
                        try {
                            val segUrl = if (item.aid > 0) {
                                "https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=${item.cid}&pid=${item.aid}&segment_index=$segIdx"
                            } else {
                                "https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=${item.cid}&segment_index=$segIdx"
                            }
                            fetchDanmakuBinary(segUrl)?.let(DanmakuProtobuf::parseSegReply)
                        } finally {
                            gate.release()
                        }
                    }
                }.map { it.await() }
            }
            val combined = ArrayList<DanmakuComment>()
            val seenIds = HashSet<Long>()
            for (list in segments) {
                if (list == null) continue
                for (c in list) {
                    if (c.id == 0L || seenIds.add(c.id)) combined += c
                }
            }
            combined.takeIf { it.isNotEmpty() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

private suspend fun BiliApi.fetchDanmakuBinary(url: String): ByteArray? = withContext(Dispatchers.IO) {
    val conn = connection(url).apply {
        connectTimeout = 6_000
        readTimeout = 8_000
        setRequestProperty("Accept-Encoding", "gzip, deflate")
    }
    val coroutine = currentCoroutineContext()
    val monitor = CoroutineScope(coroutine).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { conn.disconnect() }
    }
    try {
        if (conn.responseCode != 200) return@withContext null
        val raw = conn.inputStream.use { BiliDanmaku.readBounded(it) { coroutine.ensureActive() } }
            ?: return@withContext null
        BiliDanmaku.decode(raw, conn.contentEncoding) { coroutine.ensureActive() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } finally {
        monitor.cancel()
        conn.disconnect()
    }
}

internal suspend fun BiliApi.getDanmaku(
    item: MediaItem,
    format: BiliDanmakuFormat,
    style: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    videoWidth: Int = 1280,
    videoHeight: Int = 720,
): MediaSidecar? {
    if (format == BiliDanmakuFormat.Off || item.cid <= 0 || item.usesBridge || item.netease != null) return null
    if (format != BiliDanmakuFormat.Xml) {
        val segmented = tryFetchSegmentedDanmaku(item)
        if (!segmented.isNullOrEmpty()) {
            val withIntro = DanmakuLayoutEngine.withSourceBvidIntro(segmented, item.bvid, style)
            val ass = withContext(Dispatchers.Default) {
                val placed = DanmakuLayoutEngine.layout(withIntro, videoWidth, videoHeight, style)
                if (placed.isEmpty()) null else DanmakuLayoutEngine.toStyledAss(placed, videoWidth, videoHeight, style)
            }
            if (ass != null) return MediaSidecar(SidecarFormat.DanmakuAss, ass)
        }
    }
    val response = withContext(Dispatchers.IO) {
        val conn = connection("https://comment.bilibili.com/${item.cid}.xml", cookieOverride = "").apply {
            connectTimeout = 6_000
            readTimeout = 6_000
            setRequestProperty("Accept-Encoding", "gzip, deflate")
        }
        val coroutine = currentCoroutineContext()
        val monitor = CoroutineScope(coroutine).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { conn.disconnect() }
        }
        try {
            if (conn.responseCode != 200) return@withContext null
            val data = conn.inputStream.use { BiliDanmaku.readBounded(it) { coroutine.ensureActive() } }
                ?: return@withContext null
            data to conn.contentEncoding
        } finally {
            monitor.cancel()
            conn.disconnect()
        }
    } ?: return null

    return withContext(Dispatchers.Default) {
        val coroutine = currentCoroutineContext()
        val check = { coroutine.ensureActive() }
        val xml = BiliDanmaku.decode(response.first, response.second, check) ?: return@withContext null
        when (format) {
            BiliDanmakuFormat.Off -> null
            BiliDanmakuFormat.Xml -> xml.takeIf { BiliDanmaku.isXml(it, check) }
                ?.let { MediaSidecar(SidecarFormat.DanmakuXml, it) }
            BiliDanmakuFormat.Ass, BiliDanmakuFormat.EmbedMkv, BiliDanmakuFormat.BurnMp4 -> BiliDanmaku.toAss(xml, check)
                ?.let { MediaSidecar(SidecarFormat.DanmakuAss, it) }
        }
    }
}

internal object BiliDanmaku {
    private const val MAX_BYTES = 16 * 1024 * 1024
    private const val MAX_COMMENTS = 100_000
    private const val MAX_TEXT = 256
    private const val MAX_SECONDS = 86_400
    private const val WIDTH = 1280
    private const val LANE_HEIGHT = 48
    private const val SCROLL_DURATION = 800
    private const val FIXED_DURATION = 400
    private const val GAP = 8
    private const val HEADER = """[Script Info]
ScriptType: v4.00+
PlayResX: 1280
PlayResY: 720
WrapStyle: 2
ScaledBorderAndShadow: yes

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Danmaku,Microsoft YaHei,25,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,7,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""

    private enum class Motion { Left, Right, Top, Bottom }
    private data class Fields(val start: Int, val motion: Motion, val size: Int, val rgb: Int)
    private data class Comment(val fields: Fields, val text: String)
    private data class ScrollSlot(val start: Int, val width: Int, val motion: Motion)

    fun readBounded(input: InputStream, check: () -> Unit = {}): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            check()
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (count > MAX_BYTES - output.size()) return null
            output.write(buffer, 0, count)
        }
    }

    fun decode(data: ByteArray, encoding: String?, check: () -> Unit = {}): ByteArray? {
        if (data.isEmpty() || data.size > MAX_BYTES) return null
        return try {
            when (encoding?.trim()?.lowercase(Locale.ROOT)) {
                null, "", "identity" -> data
                "gzip" -> GZIPInputStream(data.inputStream()).use { readBounded(it, check) }
                "deflate" -> {
                    try { inflate(data, raw = false, check) }
                    catch (_: IOException) { inflate(data, raw = true, check) }
                }
                else -> null
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun inflate(data: ByteArray, raw: Boolean, check: () -> Unit): ByteArray? {
        val inflater = Inflater(raw)
        return try {
            InflaterInputStream(data.inputStream(), inflater).use { readBounded(it, check) }
        } finally {
            inflater.end()
        }
    }

    fun isXml(xml: ByteArray, check: () -> Unit = {}): Boolean = parse(xml, null, check)

    fun parseXmlComments(xml: ByteArray, check: () -> Unit = {}): List<DanmakuComment>? {
        val raw = ArrayList<Comment>()
        if (!parse(xml, { if (raw.size < MAX_COMMENTS) raw += it }, check)) return null
        var nextId = 1L
        return raw.map { (fields, text) ->
            val motion = when (fields.motion) {
                Motion.Left -> DanmakuMotion.Scroll
                Motion.Right -> DanmakuMotion.Reverse
                Motion.Top -> DanmakuMotion.Top
                Motion.Bottom -> DanmakuMotion.Bottom
            }
            DanmakuComment(nextId++, fields.start * 10, motion, fields.size, fields.rgb, text)
        }
    }

    fun toAss(xml: ByteArray, check: () -> Unit = {}): String? {
        val comments = ArrayList<Comment>()
        if (!parse(xml, { if (comments.size < MAX_COMMENTS) comments += it }, check)) return null
        comments.sortBy { it.fields.start }
        val top = IntArray(3)
        val bottom = IntArray(3)
        val scroll = arrayOfNulls<ScrollSlot>(9)
        val output = StringBuilder(HEADER)
        for ((fields, comment) in comments) {
            check()
            val (start, motion, size, rgb) = fields
            val isFixed = motion == Motion.Top || motion == Motion.Bottom
            val end = start + if (isFixed) FIXED_DURATION else SCROLL_DURATION
            val placement = if (isFixed) {
                val tracks = if (motion == Motion.Top) top else bottom
                val lane = tracks.indexOfFirst { it <= start }
                if (lane < 0) continue
                tracks[lane] = end
                if (motion == Motion.Top) "\\an8\\pos(640,${16 + LANE_HEIGHT * lane})"
                else "\\an2\\pos(640,${704 - LANE_HEIGHT * lane})"
            } else {
                val width = size * comment.codePointCount(0, comment.length) + 6
                val lane = scroll.indexOfFirst { it == null || canShare(it, start, width, motion) }
                if (lane < 0) continue
                scroll[lane] = ScrollSlot(start, width, motion)
                val y = 160 + LANE_HEIGHT * lane
                val from = if (motion == Motion.Left) WIDTH else -width
                val to = if (motion == Motion.Left) -width else WIDTH
                "\\an7\\move($from,$y,$to,$y)"
            }
            val bgr = (rgb and 0xff) shl 16 or (rgb and 0xff00) or (rgb ushr 16)
            val color = bgr.toString(16).padStart(6, '0').uppercase(Locale.ROOT)
            output.append("Dialogue: 0,").append(time(start)).append(',').append(time(end))
                .append(",Danmaku,,0,0,0,,{").append(placement)
                .append("\\fs").append(size).append("\\c&H").append(color).append("&}")
                .append(comment).append('\n')
        }
        return output.takeIf { it.length > HEADER.length }?.toString()
    }

    private fun canShare(previous: ScrollSlot, start: Int, width: Int, motion: Motion): Boolean {
        val elapsed = start - previous.start
        if (elapsed >= SCROLL_DURATION) return true
        if (previous.motion != motion) return false
        // Compare both ends of the shared time interval to prevent a faster comment catching up.
        return (WIDTH + previous.width) * elapsed >= (previous.width + GAP) * SCROLL_DURATION &&
            (WIDTH + width) * (SCROLL_DURATION - elapsed) <= (WIDTH - GAP) * SCROLL_DURATION
    }

    private fun parse(xml: ByteArray, onComment: ((Comment) -> Unit)?, check: () -> Unit): Boolean {
        if (xml.isEmpty() || xml.size > MAX_BYTES) return false
        val handler = DanmakuHandler(onComment, check)
        return try {
            val reader = SAXParserFactory.newInstance().newSAXParser().xmlReader
            reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
            reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler)
            reader.contentHandler = handler
            reader.errorHandler = handler
            reader.entityResolver = handler
            reader.parse(InputSource(xml.inputStream()))
            handler.hasRoot
        } catch (_: SAXException) {
            false
        } catch (_: ParserConfigurationException) {
            false
        } catch (_: IOException) {
            false
        }
    }

    private class DanmakuHandler(private val onComment: ((Comment) -> Unit)?, private val check: () -> Unit) : DefaultHandler2() {
        var hasRoot = false
            private set
        private var depth = 0
        private var fields: Fields? = null
        private val text = StringBuilder()

        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw SAXException("Unexpected DTD")
        }

        override fun fatalError(e: SAXParseException) { throw e }

        override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
            check()
            depth++
            if (depth > 33) throw SAXException("Excessive danmaku XML depth")
            if (depth == 1) {
                if (qName != "i") throw SAXException("Unexpected danmaku XML root")
                hasRoot = true
            }
            if (depth == 2 && qName == "d" && onComment != null) {
                text.setLength(0)
                fields = attributes.getValue("p")?.let(BiliDanmaku::fields)
            } else if (depth > 2) {
                fields = null
            }
        }

        override fun characters(chars: CharArray, start: Int, count: Int) {
            if (fields == null) return
            // Supplemental Unicode characters occupy two UTF-16 code units.
            if (count > MAX_TEXT * 2 - text.length) fields = null
            else text.append(chars, start, count)
        }

        override fun endElement(uri: String, localName: String, qName: String) {
            if (depth == 2 && qName == "d") {
                fields?.let { fields ->
                    val comment = clean(text)
                    if (comment.isNotEmpty() && comment.codePointCount(0, comment.length) <= MAX_TEXT)
                        onComment?.invoke(Comment(fields, comment))
                }
                fields = null
            }
            depth--
        }
    }

    private fun fields(raw: String): Fields? {
        val parts = raw.split(',', limit = 5)
        if (parts.size < 4) return null
        val stamp = parts[0].trim()
        if (stamp.startsWith('-')) return null
        val seconds = stamp.substringBefore('.').toIntOrNull()?.takeIf { it in 0..MAX_SECONDS } ?: return null
        val fraction = stamp.substringAfter('.', "")
        if (fraction.any { it !in '0'..'9' || seconds == MAX_SECONDS && it != '0' }) return null
        val start = seconds * 100 + fraction.take(2).padEnd(2, '0').toInt()
        val motion = when (parts.getOrNull(1)?.trim()?.toIntOrNull()) {
            1, 2, 3 -> Motion.Left
            4 -> Motion.Bottom
            5 -> Motion.Top
            6 -> Motion.Right
            else -> return null
        }
        val size = parts.getOrNull(2)?.trim()?.toIntOrNull()?.coerceIn(12, 40) ?: 25
        val rgb = parts.getOrNull(3)?.trim()?.toIntOrNull()?.takeIf { it in 0..0xffffff } ?: 0xffffff
        return Fields(start, motion, size, rgb)
    }

    private fun clean(text: StringBuilder): String = buildString(text.length) {
        for (char in text) append(when {
            char == '\\' -> '＼'
            char == '{' -> '｛'
            char == '}' -> '｝'
            char.isISOControl() || char == '\u2028' || char == '\u2029' -> ' '
            else -> char
        })
    }.trim()

    private fun time(centiseconds: Int): String {
        val hours = centiseconds / 360_000
        val minutes = (centiseconds / 6_000 % 60).toString().padStart(2, '0')
        val seconds = (centiseconds / 100 % 60).toString().padStart(2, '0')
        val fraction = (centiseconds % 100).toString().padStart(2, '0')
        return "$hours:$minutes:$seconds.$fraction"
    }
}
