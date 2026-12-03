package io.github.bilidownload

import org.json.JSONObject
import java.util.Locale
import kotlin.math.pow

internal enum class LocalAudioFormat(val label: String, val extension: String, val encoder: String, val muxer: String) {
    Original("原格式", "", "", ""),
    Mp3_320("MP3 320 kbps", ".mp3", "libmp3lame", "mp3"),
    Mp3_192("MP3 192 kbps", ".mp3", "libmp3lame", "mp3"),
    Mp3_128("MP3 128 kbps", ".mp3", "libmp3lame", "mp3"),
    Flac("FLAC", ".flac", "flac", "flac"),
    M4a("M4A", ".m4a", "aac", "mp4"),
    Wav("WAV", ".wav", "pcm_s16le", "wav"),
    Ogg("OGG", ".ogg", "vorbis", "ogg");

    fun ffmpegOptions(): List<String> {
        require(this != Original)
        val audioOptions = when (this) {
            Mp3_320 -> listOf("-b:a", "320k", "-ac", "2")
            Mp3_192 -> listOf("-b:a", "192k", "-ac", "2")
            Mp3_128 -> listOf("-b:a", "128k", "-ac", "2")
            M4a -> listOf("-b:a", "256k", "-movflags", "+faststart")
            Ogg -> listOf("-strict", "experimental", "-q:a", "5", "-ac", "2")
            else -> emptyList()
        }
        return listOf("-map", "0:a:0", "-vn", "-sn", "-dn", "-map_metadata", "0", "-c:a", encoder) + audioOptions
    }
}

internal data class LocalReplayGain(val gainDb: Double, val peak: Double) {
    fun tags(): Map<String, Array<String>> = mapOf(
        "REPLAYGAIN_TRACK_GAIN" to arrayOf(String.format(Locale.ROOT, "%+.2f dB", gainDb)),
        "REPLAYGAIN_TRACK_PEAK" to arrayOf(String.format(Locale.ROOT, "%.8f", peak)),
    )

    companion object {
        const val FILTER = "loudnorm=I=-18:TP=-1.0:LRA=11:print_format=json"
        private val measurement = Regex("""\{[^{}]*"input_i"[^{}]*\}""")

        fun parse(log: String): LocalReplayGain? {
            val block = measurement.findAll(log).lastOrNull()?.value ?: return null
            val json = runCatching { JSONObject(block) }.getOrNull() ?: return null
            val loudness = json.optString("input_i").toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
            val truePeak = json.optString("input_tp").toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
            val peak = 10.0.pow(truePeak / 20.0).takeIf { it.isFinite() && it > 0 } ?: return null
            return LocalReplayGain(-18.0 - loudness, peak)
        }
    }
}

internal data class LocalAudioTags(
    val title: String,
    val artist: String,
    val album: String,
    val cover: ByteArray? = null,
) {
    fun applyTo(properties: HashMap<String, Array<String>>) {
        val existing = from(properties)
        if (existing.title != title) properties.replaceText("TITLE", title)
        if (existing.artist != artist) {
            val artists = artist.split(" / ").map(String::trim).filter(String::isNotEmpty)
            if (artists.isEmpty()) properties.remove("ARTIST") else properties["ARTIST"] = artists.toTypedArray()
        }
        if (existing.album != album) properties.replaceText("ALBUM", album)
    }

    companion object {
        fun from(properties: Map<String, Array<String>>, cover: ByteArray? = null) = LocalAudioTags(
            properties["TITLE"]?.firstOrNull().orEmpty(),
            properties["ARTIST"]?.joinToString(" / ").orEmpty(),
            properties["ALBUM"]?.firstOrNull().orEmpty(),
            cover,
        )
    }
}

private fun HashMap<String, Array<String>>.replaceText(key: String, value: String) {
    if (value.isBlank()) remove(key) else put(key, arrayOf(value.trim()))
}
