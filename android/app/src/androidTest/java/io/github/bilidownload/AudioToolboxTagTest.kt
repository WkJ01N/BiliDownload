package io.github.bilidownload

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import com.kyant.taglib.TagLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class AudioToolboxTagTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val cover = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lH1sAAAAASUVORK5CYII=",
    )

    @Test
    fun readsAndWritesLocalTagsCoverAndReplayGain() {
        val audio = File.createTempFile("toolbox-tags-", ".m4a", instrumentation.targetContext.cacheDir)
        try {
            copyFixture(audio)
            ParcelFileDescriptor.open(audio, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                val props = requireNotNull(TagLib.getMetadata(descriptor.dup().detachFd(), false)).propertyMap
                props["COMMENT"] = arrayOf("原始备注")
                assertTrue(TagLib.savePropertyMap(descriptor.dup().detachFd(), props))
            }
            AudioTags.writeLocal(audio, LocalAudioTags("新标题", "歌手", "专辑"), cover)
            AudioTags.writeReplayGain(audio, LocalReplayGain(-2.5, 0.625))
            assertMetadata(audio, LocalReplayGain(-2.5, 0.625))
        } finally {
            audio.delete()
        }
    }

    @Test
    fun transcodesAllLocalFormatsAndPreservesTagsAndCover(): Unit = runBlocking(Dispatchers.IO) {
        val context = instrumentation.targetContext
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "toolbox-formats-").toFile()
        try {
            val source = File(work, "original.m4a")
            copyFixture(source)
            ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_WRITE).use { descriptor ->
                val props = requireNotNull(TagLib.getMetadata(descriptor.dup().detachFd(), false)).propertyMap
                props["COMMENT"] = arrayOf("原始备注")
                assertTrue(TagLib.savePropertyMap(descriptor.dup().detachFd(), props))
            }
            AudioTags.writeLocal(source, LocalAudioTags("新标题", "歌手", "专辑"), cover)

            val processor = AudioProcessor(context)
            processor.requireLocalTools(LocalAudioFormat.Original, replayGain = true)
            for (format in LocalAudioFormat.entries.filterNot { it == LocalAudioFormat.Original }) {
                val output = File(work, format.name + format.extension)
                processor.requireLocalTools(format, replayGain = false)
                processor.transcodeLocal(source, output, format)
                AudioTags.copyLocal(source, output)
                val gain = requireNotNull(processor.replayGain(output)) { format.label }
                AudioTags.writeReplayGain(output, gain)
                assertMetadata(output, gain)
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun copyFixture(audio: File) {
        instrumentation.context.assets.open("aac.m4a").use { source ->
            audio.outputStream().use { source.copyTo(it) }
        }
    }

    private fun assertMetadata(audio: File, gain: LocalReplayGain) {
        val tags = ParcelFileDescriptor.open(audio, ParcelFileDescriptor.MODE_READ_ONLY).use(AudioTags::readLocal)
        assertEquals("新标题", tags.title)
        assertEquals("歌手", tags.artist)
        assertEquals("专辑", tags.album)
        assertArrayEquals(cover, tags.cover)
        ParcelFileDescriptor.open(audio, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val props = requireNotNull(TagLib.getMetadata(fd.dup().detachFd(), false)).propertyMap
            // ID3 can expose identical text from multiple comment frames.
            assertEquals(audio.name, listOf("原始备注"), props["COMMENT"]?.distinct())
            gain.tags().forEach { (key, expected) -> assertArrayEquals(expected, props[key]) }
        }
    }
}
