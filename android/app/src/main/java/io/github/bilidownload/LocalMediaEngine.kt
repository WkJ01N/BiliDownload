package io.github.bilidownload

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

internal class LocalMediaWorker(val archive: File, private val process: Process) : AutoCloseable {
    private val writer = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val reader = process.inputStream.bufferedReader(Charsets.UTF_8)
    val isAlive get() = process.isAlive

    override fun close() {
        // Closing a buffered stream takes the same lock held by a blocked readLine or flush.
        if (process.isAlive) process.destroyForcibly()
        runCatching { writer.close() }
        runCatching { reader.close() }
    }

    private suspend fun <T> interruptiblePipe(block: CoroutineScope.() -> T): T = coroutineScope {
        val done = AtomicBoolean(false)
        val monitor = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!done.get()) process.destroyForcibly()
            }
        }
        try {
            ensureActive()
            block().also { ensureActive() }
        } catch (e: IOException) {
            ensureActive()
            throw e
        } finally {
            done.set(true)
            monitor.cancel()
        }
    }

    suspend fun awaitReady(timeoutMs: Long = 15_000L): Boolean = withTimeoutOrNull(timeoutMs) {
        interruptiblePipe {
            val readyLine = reader.readLine() ?: return@interruptiblePipe false
            JSONObject(readyLine).optBoolean("ready", false)
        }
    } == true

    suspend fun request(request: JSONObject, error: (String) -> BiliException): JSONObject = interruptiblePipe {
        writer.write(request.toString())
        writer.newLine()
        writer.flush()
        while (true) {
            ensureActive()
            val event = JSONObject(reader.readLine() ?: throw IOException("Worker EOF"))
            if (event.has("error")) throw error(event.getString("error"))
            event.optJSONObject("result")?.let { return@interruptiblePipe it }
        }
        @Suppress("UNREACHABLE_CODE")
        throw error("Engine")
    }
}

internal class LocalMediaEngine(
    private val context: Context,
    private val requireArchive: (Boolean) -> File = { BiliApplication.components.requireArchive(it) },
    private val testDiagnostics: ((String) -> Unit)? = null
) {
    private val slots = Semaphore(4)
    private val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    private val ytDlpCacheDir = File(context.cacheDir, "yt-dlp-cache")
    private val workerMutex = Mutex()
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Ownership and idle shutdown are serialized by workerMutex.
    private var worker: LocalMediaWorker? = null
    private var idleJob: Job? = null

    fun taskDirectory(id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(context.cacheDir, "downloads/$id")
    }

    companion object {
        private val runtimeLock = Any()
        private val generatedRuntimeName = Regex("\\d+-\\d+|preparing")

        private fun currentRuntime(context: Context): File {
            val payload = File(context.applicationInfo.nativeLibraryDir, "libpython.zip.so")
            val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            return File(context.noBackupFilesDir, "media-engine/$version-${payload.length()}")
        }

        fun pruneObsoleteRuntimes(context: Context) = synchronized(runtimeLock) {
            val runtime = currentRuntime(context)
            val roots = listOf(runtime.parentFile!!, File(context.codeCacheDir, "media-engine"))
            roots.filterNot { Files.isSymbolicLink(it.toPath()) }.forEach { root ->
                root.listFiles()?.filter { it != runtime && generatedRuntimeName.matches(it.name) }
                    ?.forEach(::deleteComponentFiles)
            }
        }
    }

    private fun prepareRuntime(): File = synchronized(runtimeLock) {
        val payload = File(nativeDir, "libpython.zip.so")
        val ready = currentRuntime(context)
        val cache = ready.parentFile!!
        if (File(ready, "bridge.py").isFile && File(ready, "xpost.py").isFile && File(ready, "usr/etc/tls/cert.pem").isFile) return@synchronized ready
        if (ready.exists()) check(ready.deleteRecursively())
        val staging = File(cache, "preparing")
        staging.deleteRecursively()
        check(staging.mkdirs()) { "Cannot create runtime directory" }
        try {
            unpackPython(payload, staging)
            for (script in listOf("bridge.py", "xpost.py")) {
                context.assets.open("engine/$script").use { input ->
                    File(staging, script).outputStream().use { input.copyTo(it) }
                }
            }
            check(File(staging, "usr/etc/tls/cert.pem").isFile)
            check(staging.renameTo(ready)) { "Cannot publish runtime" }
        } finally {
            if (staging.exists()) staging.deleteRecursively()
        }
        ready
    }

    private fun configureEnvironment(env: MutableMap<String, String>, home: File, diagnostics: File?) {
        ytDlpCacheDir.mkdirs()
        env["PYTHONHOME"] = home.path
        env["LD_LIBRARY_PATH"] = File(home, "lib").path
        env["SSL_CERT_FILE"] = File(home, "etc/tls/cert.pem").path
        env["TMPDIR"] = context.cacheDir.path
        env["HOME"] = context.noBackupFilesDir.path
        env["YT_DLP_CACHE_DIR"] = ytDlpCacheDir.path
        if (diagnostics != null) env["BILIDOWNLOAD_TEST_DIAGNOSTICS"] = "1"
    }

    private fun killWorker() {
        idleJob?.cancel()
        idleJob = null
        val old = worker
        worker = null
        old?.close()
    }

    private fun scheduleIdleShutdown() {
        idleJob?.cancel()
        idleJob = workerScope.launch {
            delay(90_000L)
            workerMutex.withLock {
                if (idleJob === coroutineContext.job) killWorker()
            }
        }
    }

    private suspend fun ensureWorker(archive: File, error: (String) -> BiliException): LocalMediaWorker {
        idleJob?.cancel()
        idleJob = null
        worker?.takeIf { it.isAlive && it.archive == archive }?.let { return it }
        killWorker()
        val runtime = prepareRuntime()
        currentCoroutineContext().ensureActive()
        val home = File(runtime, "usr")
        val builder = ProcessBuilder(
            File(nativeDir, "libpython.so").path, "-B", "-s", "-X", "utf8",
            File(runtime, "bridge.py").path, archive.absolutePath, File(nativeDir, "libqjs.so").path, "--worker",
        )
            .directory(context.cacheDir)
            .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
        configureEnvironment(builder.environment(), home, null)
        val next = LocalMediaWorker(archive, builder.start())
        try {
            if (!next.awaitReady()) throw error("Engine")
            worker = next
            return next
        } catch (e: CancellationException) {
            throw e
        } catch (e: BiliException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw error("Engine")
        } finally {
            if (worker !== next) next.close()
        }
    }

    suspend fun warmUp() = withContext(Dispatchers.IO) {
        runCatching {
            if (!BiliApplication.components.state.value.ready) return@runCatching
            val archive = requireArchive(false)
            workerMutex.withLock {
                currentCoroutineContext().ensureActive()
                ensureWorker(archive) { BiliException("") }
                scheduleIdleShutdown()
            }
        }
        Unit
    }

    private suspend fun runWithWorker(
        request: JSONObject,
        archive: File,
        error: (String) -> BiliException,
    ): JSONObject = workerMutex.withLock {
        currentCoroutineContext().ensureActive()
        val current = ensureWorker(archive, error)
        try {
            current.request(request, error)
        } catch (e: BiliException) {
            throw e
        } catch (e: CancellationException) {
            killWorker()
            throw e
        } catch (_: Exception) {
            killWorker()
            currentCoroutineContext().ensureActive()
            throw error("Engine")
        } finally {
            if (worker === current) scheduleIdleShutdown()
        }
    }

    suspend fun run(request: JSONObject, directory: File?, progress: (Float) -> Unit, transfer: DownloadTransfer? = null,
                    error: (String) -> BiliException): JSONObject {
        val x = request.optString("platform") == "x"
        val archive = requireArchive(x)
        if (request.optString("op") != "fetch" && testDiagnostics == null) {
            return runWithWorker(request, archive, error)
        }
        return slots.withPermit {
            runProcess(request, archive, directory, progress, transfer, error)
        }
    }

    private suspend fun runProcess(
        request: JSONObject,
        archive: File,
        directory: File?,
        progress: (Float) -> Unit,
        transfer: DownloadTransfer?,
        error: (String) -> BiliException
    ): JSONObject {
        val diagnostics = testDiagnostics?.let { File.createTempFile("runtime-diagnostics-", ".log", context.cacheDir) }
        return try {
            val runtime = prepareRuntime()
            currentCoroutineContext().ensureActive()
            val home = File(runtime, "usr")
            val builder = ProcessBuilder(File(nativeDir, "libpython.so").path, "-B", "-s", "-X", "utf8",
                File(runtime, "bridge.py").path, archive.absolutePath, File(nativeDir, "libqjs.so").path)
                .directory(directory ?: context.cacheDir)
                .redirectError(ProcessBuilder.Redirect.to(diagnostics ?: File("/dev/null")))
            configureEnvironment(builder.environment(), home, diagnostics)
            val rateFile = if (transfer != null && directory != null) File(directory, ".bilidownload-rate") else null
            val initialLimit = transfer?.speedLimitKbPerSecond ?: 0
            if (rateFile != null) {
                rateFile.writeText(initialLimit.toString(), Charsets.US_ASCII)
                request.put("taskSpeedLimitKbPerSecond", initialLimit)
            }
            val process = builder.start()
            try {
                coroutineScope {
                    // Killing the child releases a pipe blocked in readLine, including on metadata timeout.
                    val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { process.destroyForcibly() }
                    }
                    val rateUpdates = if (rateFile != null && transfer != null) launch(Dispatchers.IO) {
                        var previousLimit = initialLimit
                        while (isActive) {
                            delay(100)
                            val limit = transfer.speedLimitKbPerSecond
                            if (limit != previousLimit) {
                                try {
                                    rateFile.writeText(limit.toString(), Charsets.US_ASCII)
                                    previousLimit = limit
                                } catch (_: IOException) { }
                            }
                        }
                    } else null
                    try {
                        ensureActive()
                        process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(request.toString()); it.newLine() }
                        var result: JSONObject? = null
                        process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                            lines.forEach { line ->
                                ensureActive()
                                val event = JSONObject(line)
                                if (event.has("error")) throw error(event.getString("error"))
                                if (event.has("progress")) progress(event.getDouble("progress").toFloat().coerceIn(0f, 1f))
                                if (transfer != null && event.has("transferBytes")) {
                                    val remaining = if (event.isNull("remainingBytes")) null else event.getLong("remainingBytes")
                                    transfer.report(event.getLong("transferBytes"), remaining)
                                }
                                event.optJSONObject("result")?.let { result = it }
                            }
                        }
                        ensureActive()
                        if (process.waitFor() != 0) throw error("Engine")
                        result ?: throw error("Engine")
                    } finally {
                        rateUpdates?.cancel()
                        cancellation.cancel()
                    }
                }
            } finally {
                if (process.isAlive) process.destroyForcibly()
                process.waitFor()
            }
        } catch (e: BiliException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            testDiagnostics?.invoke(e.toString())
            throw error("Engine")
        } finally {
            diagnostics?.let {
                it.reader().use { reader ->
                    val buffer = CharArray(4096)
                    val size = reader.read(buffer)
                    if (size > 0) testDiagnostics?.invoke(String(buffer, 0, size))
                }
                it.delete()
            }
        }
    }
}

// The signed APK supplies a ZIP containing the runtime and same-directory shared library aliases.
// java.util.zip does not expose Unix mode bits. In this pinned runtime every alias is a short file
// of the form usr/lib/lib*.so[.version] whose entire content is another such library's filename.
internal fun unpackPython(payload: File, destination: File) {
    val root = destination.canonicalFile
    val soName = Regex("""lib[A-Za-z0-9_.+-]+\.so(?:\.[A-Za-z0-9_.+-]+)?""")
    val aliases = mutableMapOf<File, String>()
    ZipFile(payload).use { zip ->
        for (entry in zip.entries()) {
            val name = entry.name.removeSuffix("/")
            require((name == "usr" || name.startsWith("usr/")) &&
                name.split('/').none { it.isEmpty() || it == "." || it == ".." } && '\\' !in name)
            val file = File(root, name).canonicalFile
            require(file.toPath().startsWith(root.toPath()))
            if (entry.isDirectory) {
                check(file.mkdirs() || file.isDirectory)
                continue
            }
            check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
            zip.getInputStream(entry).use { input ->
                if (file.parentFile == File(root, "usr/lib") && soName.matches(file.name) && entry.size in 1L..128L) {
                    val target = input.readBytes().toString(Charsets.US_ASCII)
                    require(soName.matches(target) && zip.getEntry("usr/lib/$target") != null)
                    aliases[file] = target
                } else {
                    file.outputStream().use { out -> check(input.copyTo(out) == entry.size) }
                }
            }
        }
    }
    for (alias in aliases.keys) {
        var target = alias
        val seen = mutableSetOf<File>()
        while (target in aliases) {
            require(seen.add(target)) { "Cyclic library alias" }
            target = File(target.parentFile, aliases.getValue(target))
        }
        require(target.isFile) { "Missing library target" }
        // The linker needs the same ELF under each SONAME. Hard links also keep
        // the extracted directory free of symbolic links during cleanup.
        try {
            Files.createLink(alias.toPath(), target.toPath())
        } catch (_: IOException) {
            Files.copy(target.toPath(), alias.toPath())
        }
    }
}
