package io.github.bilidownload

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream

/** The audio range and in-place transform used by the file and byte-array decoding paths. */
internal class AudioPayload(
    val start: Long,
    private val length: Long,
    private val extension: String? = null,
    private val fallbackExtension: String = ".mp3",
    private val unknownHeaderMessage: String? = null,
    private val transform: (ByteArray, Int, Long) -> Unit = { _, _, _ -> }
) {
    fun decode(bytes: ByteArray): DecodedAudio {
        val audio = bytes.copyOfRange(start.toInt(), (start + length).toInt())
        transform(audio, audio.size, 0)
        val meta = metadata(audio)
        return DecodedAudio(audio, meta.extension, meta.codec)
    }

    /** [input] is positioned at [start]. Never read beyond the audio range into a key footer. */
    fun decode(input: InputStream, output: OutputStream): DecodedAudioMeta {
        val data = DataInputStream(input)
        val buffer = ByteArray(minOf(length, 64L * 1024).toInt())
        data.readFully(buffer)
        transform(buffer, buffer.size, 0)
        val meta = metadata(buffer)
        output.write(buffer)
        var offset = buffer.size.toLong()
        while (offset < length) {
            val count = minOf(length - offset, buffer.size.toLong()).toInt()
            data.readFully(buffer, 0, count)
            transform(buffer, count, offset)
            output.write(buffer, 0, count)
            offset += count
        }
        return meta
    }

    private fun metadata(bytes: ByteArray): DecodedAudioMeta {
        val detected = extension ?: AudioSniff.knownExtension(bytes)
        if (detected == null && unknownHeaderMessage != null) throw BiliException(unknownHeaderMessage)
        val outputExtension = detected ?: fallbackExtension
        return DecodedAudioMeta(outputExtension, AudioSniff.codec(outputExtension))
    }
}
