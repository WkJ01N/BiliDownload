package io.github.bilidownload

import android.content.Context
import android.net.Uri

class LocalAudioUnlock(private val context: Context) {
    data class Outcome(
        val unlocked: Int,
        val failures: List<String>,
        val exported: List<Uri>,
        val warnings: List<String> = emptyList(),
    )

    suspend fun unlock(
        uris: List<Uri>,
        onProgress: (index: Int, total: Int, name: String) -> Unit = { _, _, _ -> },
    ): Outcome = AudioToolbox(context).process(uris, true, LocalAudioFormat.Original, false, onProgress)
}
