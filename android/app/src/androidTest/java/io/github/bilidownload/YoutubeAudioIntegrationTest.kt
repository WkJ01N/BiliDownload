package io.github.bilidownload

import android.graphics.Bitmap
import android.media.MediaMuxer
import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import com.kyant.taglib.TagLib
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

class YoutubeAudioIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val engine = BiliApplication.engine
    private val id = UUID.randomUUID().toString()
    private val url = "https://example.invalid/$id.jpg"
    private val tags = MusicTags("试听", "Artist", "Album", url)
    private val item = MediaItem(id, tags.title, tags.title, "video", 0, "", 0, 0, 1, youtubeId = "abcdefghijk")
    private val cover = ByteArrayOutputStream().apply {
        Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, this)
    }.toByteArray()

    private suspend fun withCover(test: suspend (File) -> Unit) {
        assumeTrue(MediaPublisher(context).selectedTree() == null)
        val key = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        val cached = File(context.cacheDir, "covers/$key.img")
        val work = File(context.cacheDir, "opus-$id").apply { mkdir() }
        try {
            cached.parentFile!!.mkdirs()
            cached.writeBytes(cover)
            test(work)
        } finally {
            cached.delete()
            work.deleteRecursively()
        }
    }

    @Test fun exportsWebmAndReusesOggWithoutChangingSource(): Unit = runBlocking(Dispatchers.IO) {
        withCover { work ->
            val source = File(work, "audio.track")
            instrumentation.context.assets.open("opus.webm").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val original = source.readBytes()
            val exported = File(work, "webm.opus")
            export(source, exported, 1, false)
            assertArrayEquals(original, source.readBytes())
            val ogg = exported.readBytes()
            assertEquals("OggS", String(ogg, 0, 4, Charsets.US_ASCII))
            export(exported, File(work, "copy.opus"), 1, false, music = true)
            assertArrayEquals(ogg, exported.readBytes())
        }
    }

    @Test fun missingCoverDoesNotBlockSavingTextTags(): Unit = runBlocking(Dispatchers.IO) {
        withCover { work ->
            val source = File(work, "audio.track")
            instrumentation.context.assets.open("opus.webm").use { input ->
                source.outputStream().use { input.copyTo(it) }
            }
            val out = File(work, "audio.opus")
            val selected = AudioOutput(AudioTrack("251", "Opus", 128, "", 2, 1.0, false, null, null, tags))
            val waiting = CompletableDeferred<Unit>()
            val stages = mutableListOf<Float>()
            var requests = 0
            withTimeout(10_000) {
                engine.exportAudio(listOf(source), out, selected, item.copy(music = true), loadCover = {
                    assertEquals(url, it)
                    requests++
                    waiting.await()
                    null
                }) { progress, message ->
                    assertEquals(1, requests)
                    stages += progress
                    if (progress == .82f) {
                        assertEquals("获取封面", message)
                        waiting.complete(Unit)
                    }
                }
            }
            assertEquals(listOf(.35f, .82f, .90f), stages)
            val uri = engine.publish(out, "BiliDownload-QA-$id.opus", selected.mime)
            try {
                context.contentResolver.openFileDescriptor(uri, "r")!!.use { fd ->
                    val metadata = TagLib.getMetadata(fd.dup().detachFd(), true)!!
                    assertEquals(tags.title, metadata.propertyMap["TITLE"]?.single())
                    assertEquals(tags.artist, metadata.propertyMap["ARTIST"]?.single())
                    assertEquals(tags.album, metadata.propertyMap["ALBUM"]?.single())
                    assertTrue(metadata.pictures.isEmpty())
                }
            } finally {
                context.contentResolver.delete(uri, null, null)
            }
        }
    }

    // Opt in with -e longOpus true after staging WebM inputs as cache/opus-{600,3600}.track.
    @Test fun measuresLongOpusExports(): Unit = runBlocking(Dispatchers.IO) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("longOpus") == "true")
        withCover { work ->
            for (seconds in listOf(600, 3600)) {
                val source = File(context.cacheDir, "opus-$seconds.track")
                assertTrue(source.length() > 0)
                repeat(3) { run ->
                    for (legacy in listOf(true, false)) {
                        val out = File(work, "$seconds-$run-$legacy.opus")
                        export(source, out, seconds, legacy, keep = run == 2)
                        out.delete()
                    }
                }
            }
        }
    }

    private suspend fun export(source: File, output: File, seconds: Int, legacy: Boolean,
                               music: Boolean = false, keep: Boolean = false) {
        val track = AudioTrack("251", "Opus", 128, "", 2, seconds.toDouble(), false, source.length(), null, tags)
        val selection = AudioOutput(track)
        val start = SystemClock.elapsedRealtime()
        var tagStart = 0L
        if (legacy) {
            muxMedia(listOf(source), null, MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG), true)
            tagStart = SystemClock.elapsedRealtime()
            AudioTags.write(output, tags, cover)
        } else {
            val stages = mutableListOf<Pair<Float, String>>()
            engine.exportAudio(listOf(source), output, selection, item.copy(music = music)) { progress, message ->
                stages += progress to message
                if (progress == .90f) tagStart = SystemClock.elapsedRealtime()
            }
            assertEquals(.35f to if (music) "复制原始音频" else "正在封装 Opus", stages.first())
            assertEquals(.90f to "写入音频标签", stages.last())
        }
        val saveStart = SystemClock.elapsedRealtime()
        val uri = engine.publish(output, "BiliDownload-QA-$id.opus", selection.mime)
        val end = SystemClock.elapsedRealtime()
        val resolver = context.contentResolver
        try {
            resolver.openFileDescriptor(uri, "r")!!.use { fd ->
                val metadata = TagLib.getMetadata(fd.dup().detachFd(), true)!!
                assertEquals(tags.title, metadata.propertyMap["TITLE"]?.single())
                assertEquals(tags.artist, metadata.propertyMap["ARTIST"]?.single())
                assertEquals(tags.album, metadata.propertyMap["ALBUM"]?.single())
                assertArrayEquals(cover, metadata.pictures.single().data)
            }
            if (seconds > 1) instrumentation.sendStatus(0, Bundle().apply {
                putString("stream", "Opus seconds=$seconds legacy=$legacy muxMs=${tagStart - start} " +
                    "tagsMs=${saveStart - tagStart} saveMs=${end - saveStart} totalMs=${end - start}\n")
            })
            if (keep && InstrumentationRegistry.getArguments().getString("verifyFiles") == "true") {
                val file = File(context.cacheDir, "qa-opus-$seconds-$legacy.opus")
                resolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
            }
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
