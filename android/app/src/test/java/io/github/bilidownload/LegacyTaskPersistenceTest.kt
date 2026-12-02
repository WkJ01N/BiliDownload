package io.github.bilidownload

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyTaskPersistenceTest {
    @Test fun oldTaskRowsKeepTheirAudioSelectionAndCompletedFile() {
        // tasks.db version 1 stores one Gson payload per row. This shape predates the new fields.
        val payload = """
            {
              "id": "legacy-audio", "quality": 0, "state": "Completed", "progress": 1.0,
              "message": "已完成", "uri": "content://media/external/audio/media/42",
              "outputFileName": "Song.mp3", "finalFileName": "Song (1).mp3", "formatId": "140",
              "item": {
                "id": "ytm:dQw4w9WgXcQ", "title": "Song", "partTitle": "Song", "kind": "video",
                "aid": 0, "bvid": "", "cid": 0, "episodeId": 0, "index": 1, "partCount": 1,
                "cover": "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", "youtubeId": "dQw4w9WgXcQ", "music": true
              },
              "audioOutput": {
                "mp3Kbps": 192,
                "track": {
                  "id": "140", "codec": "AAC", "bitrate": 128, "language": "", "channels": 2,
                  "duration": 210.0, "mixed": false, "downloadBytes": 3360000, "audioBytes": 3360000,
                  "tags": { "title": "Song", "artist": "Artist", "album": "Album", "cover": "" },
                  "container": "m4a", "drc": false
                }
              }
            }
        """.trimIndent()
        val gson = Gson()
        val task = gson.fromJson(payload, DownloadEntry::class.java)
        assertNull(task.collectionDirectory)
        assertNull(task.item.collectionTitle)
        assertNull(task.item.sourceTags)
        assertNull(task.item.externalPlatform)
        assertNull(task.item.externalSourceUrl)
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", task.item.canonicalUrl())
        assertEquals("content://media/external/audio/media/42", task.uri)
        assertEquals("Song (1).mp3", task.finalFileName)
        assertEquals("140", task.audioOutput?.track?.id)
        assertEquals(192, task.audioOutput?.mp3Kbps)
        assertEquals("Artist - Album.mp3", FileNaming.render(task.item, "{artist} - {album}", extension = ".mp3", audio = task.audioOutput))

        val queuedAgain = task.copy(state = "Queued", uri = null, finalFileName = null)
        assertEquals(queuedAgain, gson.fromJson(gson.toJson(queuedAgain), DownloadEntry::class.java))
    }
}
