package io.github.bilidownload
import org.json.JSONObject
import java.util.Locale
object MediaSize {
    internal fun selectedLabel(items: List<MediaItem>, selected: Set<String>, bytes: (MediaItem) -> Long?): String {
        var total = 0L
        var partial = false
        for (item in items) {
            if (item.id !in selected) continue
            val size = bytes(item)
            if (size == null || size <= 0) partial = true
            else if (size > Long.MAX_VALUE - total) return format(null)
            else total += size
        }
        return format(total) + if (partial && total > 0) "（部分大小未知）" else ""
    }

    internal fun progressive(parts: List<JSONObject>): Long? {
        var total = 0L
        for (part in parts) {
            val size = part.optLong("size")
            if (size <= 0 || size > Long.MAX_VALUE - total) return null
            total += size
        }
        return total.takeIf { it > 0 }
    }
    fun estimate(data: JSONObject, video: JSONObject): Long? {
        val dash = data.getJSONObject("dash")
        val duration = dash.optDouble("duration", data.optDouble("timelength", 0.0) / 1000.0)
        val bandwidth = video.optLong("bandwidth")
        var audioBandwidth = 0L
        if(bandwidth <= 0 || duration <= 0 || !duration.isFinite()) return null
        val audio = dash.optJSONArray("audio").objects()
        if(audio.isNotEmpty()) {
            val aac = audio.filter { it.optString("codecs").startsWith("mp4a") }.maxOfOrNull { it.optLong("bandwidth") } ?: return null
            if(aac <= 0) return null
            audioBandwidth = aac
        }
        return fromBitrates(duration, bandwidth, audioBandwidth)
    }
    fun fromBitrates(duration: Double, video: Long, audio: Long = 0): Long? {
        if(!duration.isFinite() || duration <= 0 || video <= 0 || audio < 0) return null
        val size = duration * (video.toDouble() + audio) / 8
        return if(size > 0 && size < Long.MAX_VALUE) kotlin.math.ceil(size).toLong() else null
    }
    fun format(bytes: Long?): String = when {
        bytes == null || bytes <= 0 -> "大小未知"
        bytes >= 1073741824L -> String.format(Locale.getDefault(), "%.2f GiB", bytes / 1073741824.0)
        bytes >= 1048576L -> String.format(Locale.getDefault(), "%.1f MiB", bytes / 1048576.0)
        else -> String.format(Locale.getDefault(), "%.0f KiB", (bytes / 1024.0).coerceAtLeast(1.0))
    }
}
