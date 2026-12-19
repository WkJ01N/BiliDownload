package io.github.bilidownload

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class GoldenContractTest {
    private fun load(name: String): JsonElement =
        requireNotNull(javaClass.getResourceAsStream("/$name.json")) { "Missing golden fixture $name" }
            .bufferedReader(Charsets.UTF_8).use { JsonParser.parseReader(it) }

    private fun JsonArray.rows() = map { it.asJsonObject }
    private fun JsonObject.rows(name: String) = getAsJsonArray(name).rows()
    private fun JsonObject.text(key: String): String = get(key).asString
    private fun JsonObject.strings(key: String) = getAsJsonArray(key).map { it.asString }
    private fun JsonObject.document(version: Int) = rows("documents").single { it["schemaVersion"].asInt == version }

    @Test fun clipboardAndTextImport() {
        for (row in load("links").asJsonArray.rows()) {
            val text = row.text("input")
            val id = row.text("id")
            assertEquals("$id clipboard", row.strings("expected"), Links.clipboardLinks(text))
            val imported = row.strings(if (row.has("imported")) "imported" else "expected")
            assertEquals("$id text", imported, PortableBackup.readText(text.byteInputStream()))
            row["public"]?.let { assertEquals(id, it.asString, BridgeLink.parse(text)?.url) }
        }
    }

    private fun media(data: JsonObject): MediaItem {
        val song = data["netease"]?.asLong
        val artist = data["artist"]?.asString.orEmpty()
        val album = data["album"]?.asString.orEmpty()
        val title = data.text("title")
        return MediaItem(song?.let { "ne:$it" } ?: "sample", title, data["part"]?.asString.orEmpty(), "video",
            0, data["bvid"]?.asString.orEmpty(), 0, 0, data["index"]?.asInt ?: 1,
            partCount = data["partCount"]?.asInt ?: 1, youtubeId = data["youtube"]?.asString,
            playlistId = data["playlist"]?.asString, collectionTitle = data["collection"]?.asString,
            x = data["post"]?.let { XContent(it.asString, data.text("handle"), "2", "image", ".png", null, emptyList(), false, 0.0) },
            netease = song?.let { NeteaseSong(it, artist, album) },
            sourceTags = if (song == null && artist.isNotEmpty()) MusicTags(title, artist, album) else null,
            externalPlatform = data["bridge"]?.let { requireNotNull(BridgePlatform.fromWire(it.asString)) })
    }

    @Test fun fileNamesAndTemplates() {
        val naming = load("naming").asJsonObject
        assertEquals(naming.strings("variables"), FileNaming.variables)
        for (row in naming.rows("normalize")) {
            assertEquals(row.text("id"), row.text("expected"), FileNaming.normalize(row.text("input"), row.text("extension")))
        }
        for (row in naming.rows("render")) {
            val item = media(row.getAsJsonObject("item"))
            assertEquals(row.text("id"), row.text("expected"), FileNaming.render(item, row.text("template"),
                row["custom"]?.asString, row.text("extension"), row["quality"]?.asInt))
        }
        for (template in naming.strings("invalidTemplates")) {
            assertThrows(template, IllegalArgumentException::class.java) { FileNaming.validate(template) }
        }
    }

    private fun task(state: String, url: String? = null): DownloadEntry =
        DownloadEntry("sample", MediaItem("sample", "fixture", "", "video", 0, "", 0, 0, 1, sourceUrl = url),
            80, state = state, progress = .42f, uri = "content://fixture-private/track.mp4")

    @Test fun queueTransitionMatrix() {
        val queue = load("queue").asJsonObject
        val restart = queue.getAsJsonObject("restart")
        val actions = mapOf(
            "PauseAll" to QueueBatchAction.Pause, "ResumeAll" to QueueBatchAction.Continue,
            "RetryFailed" to QueueBatchAction.Retry, "ClearCanceled" to QueueBatchAction.ClearCanceled,
            "ClearCompleted" to QueueBatchAction.ClearCompleted,
        )
        assertEquals(QueueBatchAction.entries.toSet(), actions.values.toSet())
        assertEquals(actions.keys, queue.rows("actions").map { it.text("id") }.toSet())
        for ((state, restored) in restart.entrySet()) {
            val entry = task(state)
            val recovered = entry.restoredAfterRestart()
            assertEquals(state, restored.asString, recovered.state)
            assertEquals(entry.progress, recovered.progress)
            assertEquals(entry.uri, recovered.uri)
            for ((target, allowed) in queue.getAsJsonObject("stops").entrySet()) {
                val stopped = entry.stopped(canceled = target == "Canceled")
                val eligible = allowed.asJsonArray.any { it.asString == state }
                assertEquals("$target / $state", target.takeIf { eligible }, stopped?.state)
                if (stopped != null) assertEquals(entry.progress, stopped.progress)
            }
            for (row in queue.rows("actions")) {
                val action = actions.getValue(row.text("id"))
                val accepted = action.targets(listOf(entry)).isNotEmpty()
                assertEquals("$action / $state", state in row.strings("from"), accepted)
                if (!accepted) continue
                val next = action.replacement(entry)
                assertEquals("$action / $state", row["to"].takeUnless { it.isJsonNull }?.asString, next?.state)
                if (next != null) {
                    assertEquals(entry.progress, next.progress)
                    assertEquals(entry.uri, next.uri)
                    assertEquals(if (next.state == "Queued") 1L else 0L, next.runGeneration)
                }
            }
        }
    }

    private fun JsonObject.head() = text("head").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun audioHeaderBoundaries() {
        val audio = load("audio").asJsonObject
        for (row in audio.rows("signatures")) {
            val id = row.text("id")
            val head = row.head()
            assertTrue(id, when (id) {
                "ncm" -> NcmDecoder.isNcm(head)
                "kwm", "kwm-zero" -> KwmDecoder.isKwm(head)
                "xm" -> XmDecoder.isXm(head)
                "kgm", "vpr" -> KgmDecoder.isKgm(head)
                else -> error("Unknown signature $id")
            })
            for (size in head.indices) {
                assertFalse("$id prefix $size", EncryptedAudio.isEncrypted("probe.bin", head.copyOf(size)))
            }
            assertTrue(id, EncryptedAudio.isEncrypted("probe.bin", head))
            assertTrue(id, EncryptedAudio.isEncrypted("probe.bin", head + byteArrayOf(0, 1)))
            head[0] = (head[0].toInt() xor 1).toByte()
            assertFalse(id, EncryptedAudio.isEncrypted("probe.bin", head))
        }
        for (row in audio.rows("routing")) {
            assertEquals(row.text("id"), row["expected"].asBoolean, EncryptedAudio.isEncrypted(row.text("file"), row.head()))
        }
    }

    private fun read(document: JsonObject) = PortableBackup.read(document.toString().byteInputStream())
    private fun write(data: PortableBackupData): JsonElement {
        val output = ByteArrayOutputStream()
        PortableBackup.write(output, data)
        return JsonParser.parseString(output.toString("UTF-8"))
    }

    @Test fun backupRoundTrip() {
        for (expected in load("backup").asJsonObject.rows("documents")) {
            val backup = read(expected)
            val links = expected.getAsJsonObject("links")
            assertEquals(links.strings("pending"), backup.pending)
            assertEquals(links.strings("completed"), backup.completed)
            assertEquals(expected, write(backup))
        }
    }

    @Test fun rejectInvalidBackup() {
        val backup = load("backup").asJsonObject
        for (row in backup.rows("invalid")) {
            val document = backup.document(row["base"].asInt).deepCopy()
            val path = row.text("path").split('.')
            val parent = path.dropLast(1).fold(document) { obj, key -> obj.getAsJsonObject(key) }
            if (row.has("value")) parent.add(path.last(), row["value"]) else assertNotNull(parent.remove(path.last()))
            assertThrows(row.text("id"), IllegalArgumentException::class.java) { read(document) }
        }
    }

    @Test fun exportOnlyPortableFieldsAndPublicLinks() {
        val backup = load("backup").asJsonObject
        val expected = backup.document(2)
        val raw = expected.deepCopy().apply { add("links", backup["importLinks"]) }
        val imported = read(raw)
        assertEquals(expected, write(imported))
        val settings = imported.settings
        val rows = backup.rows("exportTasks").mapIndexed { index, row ->
            task(row.text("state"), row.text("url")).copy(id = index.toString())
        }
        for (template in backup.strings("unsafeTemplates")) {
            val data = PortableBackup.create(settings.copy(fileNameTemplate = template), rows)
            assertEquals(template, expected, write(data))
        }
    }
}
