package ir.amirab.downloader.downloaditem.ytdlp

import ir.amirab.downloader.connection.proxy.AutoConfigurableProxyProvider
import ir.amirab.downloader.connection.proxy.ProxyStrategy
import ir.amirab.downloader.connection.proxy.ProxyStrategyProvider
import ir.amirab.downloader.connection.proxy.ProxyType
import ir.amirab.downloader.connection.proxy.SystemProxySelectorProvider
import ir.amirab.downloader.utils.ExceptionUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * Chạy yt-dlp như một tiến trình con. Cần `yt-dlp` (và `ffmpeg` để ghép video + audio) trong PATH,
 * hoặc đặt biến môi trường `ABDM_YTDLP` trỏ thẳng tới tệp thực thi.
 */
class ProcessYtDlpClient(
    private val proxyStrategyProvider: () -> ProxyStrategyProvider? = { null },
    private val systemProxySelectorProvider: () -> SystemProxySelectorProvider? = { null },
    private val autoConfigurableProxyProvider: () -> AutoConfigurableProxyProvider? = { null },
) : YtDlpClient {

    override suspend fun installedVersion(): String? {
        val (exe, freshPath) = withContext(Dispatchers.IO) { YtDlpLocator.locateWithPath() } ?: return null
        return runToEnd(listOf(exe.path, "--version"), freshPath = freshPath).trim().ifEmpty { null }
    }

    override suspend fun fetchInfo(
        link: String,
        preset: YtDlpPreset,
        cookiesTxt: String?,
    ): YtDlpMediaInfo {
        val (exe, freshPath) = locateYtDlpWithPath()
        val tempCookieFile = if (!cookiesTxt.isNullOrBlank()) {
            withContext(Dispatchers.IO) {
                Files.createTempFile("abdm-ytdlp-cookies-", ".txt").toFile().apply {
                    writeText(cookiesTxt, Charsets.UTF_8)
                }
            }
        } else {
            null
        }
        try {
            val proxyArg = resolveProxyArg(link)
            val command = buildList {
                add(exe.path)
                addAll(listOf("-J", "--no-playlist", "--no-warnings", "--no-cache-dir"))
                addAll(listOf("--extractor-retries", "3"))
                if (proxyArg != null) {
                    addAll(listOf("--proxy", proxyArg))
                }
                if (tempCookieFile != null) {
                    addAll(listOf("--cookies", tempCookieFile.path))
                }
                addAll(preset.ytDlpArgs)
                add("--")
                add(link)
            }
            val output = runToEndWithRetry(command, freshPath = freshPath)
            val json = Json.parseToJsonElement(output).jsonObject
            val title = json.string("title") ?: json.string("id") ?: link
            return YtDlpMediaInfo(
                title = title,
                durationSeconds = json.number("duration"),
                sizeBytes = estimateSize(json),
            )
        } finally {
            tempCookieFile?.let { file ->
                runCatching { file.delete() }
            }
        }
    }

    override suspend fun download(
        request: YtDlpDownloadRequest,
        onProgress: suspend (YtDlpProgress) -> Unit,
    ): File? {
        val (exe, freshPath) = locateYtDlpWithPath()
        // % trong tên phải được escape vì yt-dlp coi toàn bộ -o là mẫu định dạng
        val template = request.baseName.replace("%", "%%") + ".%(ext)s"
        withContext(Dispatchers.IO) {
            request.tempDirectory.mkdirs()
            request.cacheDirectory.mkdirs()
            request.resultFile.delete()
        }
        val proxyArg = resolveProxyArg(request.link)
        val command = buildList {
            add(exe.path)
            addAll(listOf("--newline", "--no-playlist", "--no-warnings", "--no-mtime"))
            addAll(listOf("--cache-dir", request.cacheDirectory.path))
            if (proxyArg != null) {
                addAll(listOf("--proxy", proxyArg))
            }
            if (request.cookiesFile != null && request.cookiesFile.isFile) {
                addAll(listOf("--cookies", request.cookiesFile.path))
            }
            addAll(listOf("--retries", "10", "--fragment-retries", "10", "--extractor-retries", "3", "--file-access-retries", "5"))
            addAll(listOf("--progress-template", "download:$PROGRESS_PREFIX%(progress.downloaded_bytes)s"))
            addAll(listOf("-N", request.connections.coerceAtLeast(1).toString()))
            if (request.speedLimit > 0) {
                addAll(listOf("--limit-rate", request.speedLimit.toString()))
            }
            addAll(request.preset.ytDlpArgs)
            // tệp dở và tệp tạm nằm riêng trong thư mục của lượt tải, tệp hoàn chỉnh mới được chuyển ra thư mục đích
            addAll(listOf("-P", "home:${request.outputDirectory.path}"))
            addAll(listOf("-P", "temp:${request.tempDirectory.path}"))
            addAll(listOf("-o", template))
            // yt-dlp tự ghi đường dẫn tệp cuối cùng để khỏi phải đoán theo tên trong thư mục
            addAll(listOf("--print-to-file", "after_move:filepath", request.resultFile.path))
            add("--")
            add(request.link)
        }
        coroutineScope {
            val process = startProcess(command, freshPath)
            val (stderr, stderrThread) = drainStderr(process)
            val reader = launch(Dispatchers.IO) {
                var finishedStreamsBytes = 0L
                var lastCurrent = 0L
                process.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val current = parseProgress(line) ?: continue
                        // downloaded_bytes bắt đầu lại từ 0 mỗi khi chuyển sang luồng khác (video -> audio)
                        if (current < lastCurrent) {
                            finishedStreamsBytes += lastCurrent
                        }
                        lastCurrent = current
                        onProgress(YtDlpProgress(finishedStreamsBytes + current))
                    }
                }
            }
            try {
                reader.join()
                val exitCode = withContext(Dispatchers.IO) {
                    val code = process.waitFor()
                    runCatching { stderrThread.join(STDERR_JOIN_TIMEOUT_MS) }
                    code
                }
                if (exitCode != 0) {
                    throw YtDlpException(errorMessage(exitCode, stderr))
                }
            } finally {
                // khi bị hủy thì phải giết tiến trình để reader đang chặn ở readLine thoát ra được
                killTree(process)
            }
        }
        return withContext(Dispatchers.IO) { readFinalFile(request.resultFile) }
    }

    private fun readFinalFile(resultFile: File): File? {
        return runCatching {
            resultFile.readLines().lastOrNull { it.isNotBlank() }?.trim()?.let(::File)
        }.getOrNull()
    }

    private suspend fun runToEndWithRetry(
        command: List<String>,
        freshPath: String,
    ): String {
        var attempt = 0
        while (true) {
            try {
                return runToEnd(command, freshPath = freshPath)
            } catch (e: Exception) {
                if (ExceptionUtils.isNormalCancellation(e) || e is YtDlpNotFoundException) {
                    throw e
                }
                if (attempt >= FETCH_INFO_MAX_RETRIES) {
                    throw e
                }
                attempt++
                delay(FETCH_INFO_RETRY_DELAY_MS)
            }
        }
    }

    /**
     * Chạy lệnh ngắn (lấy thông tin, phiên bản) và trả về stdout. Việc đọc chạy ở coroutine con để hủy
     * hoặc quá hạn thì [killTree] trong finally giải phóng được lần đọc đang chặn, tiến trình không bị bỏ lại.
     */
    private suspend fun runToEnd(
        command: List<String>,
        freshPath: String,
        timeoutMs: Long = METADATA_TIMEOUT_MS,
    ): String = coroutineScope {
        val process = startProcess(command, freshPath)
        val (stderr, stderrThread) = drainStderr(process)
        try {
            withTimeout(timeoutMs) {
                val output = async(Dispatchers.IO) {
                    process.inputStream.bufferedReader().readText()
                }
                val text = output.await()
                val exitCode = withContext(Dispatchers.IO) {
                    val code = process.waitFor()
                    runCatching { stderrThread.join(STDERR_JOIN_TIMEOUT_MS) }
                    code
                }
                if (exitCode != 0) {
                    throw YtDlpException(errorMessage(exitCode, stderr))
                }
                text
            }
        } catch (e: TimeoutCancellationException) {
            throw YtDlpException("yt-dlp did not answer within ${timeoutMs / 1000}s", e)
        } finally {
            killTree(process)
        }
    }

    private suspend fun startProcess(command: List<String>, freshPath: String): Process = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(command)
        // PATH của app có thể cũ (vừa cài yt-dlp/ffmpeg/deno bằng winget) nên nạp lại từ hệ thống
        builder.environment()[pathVariableName(builder)] = freshPath
        try {
            builder.start()
        } catch (e: Exception) {
            throw YtDlpException("Can't start yt-dlp: ${e.localizedMessage}", e)
        }
    }

    private fun pathVariableName(builder: ProcessBuilder): String {
        return builder.environment().keys.firstOrNull { it.equals("PATH", ignoreCase = true) } ?: "PATH"
    }

    private fun drainStderr(process: Process): Pair<ConcurrentLinkedDeque<String>, Thread> {
        val lastLines = ConcurrentLinkedDeque<String>()
        val thread = Thread {
            runCatching {
                process.errorStream.bufferedReader().forEachLine {
                    if (it.isNotBlank()) {
                        lastLines.addLast(it)
                        while (lastLines.size > STDERR_LINES_TO_KEEP) lastLines.pollFirst()
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "yt-dlp-stderr"
            start()
        }
        return lastLines to thread
    }

    private fun errorMessage(exitCode: Int, stderr: Collection<String>): String {
        val reason = stderr.lastOrNull { it.startsWith("ERROR") } ?: stderr.lastOrNull()
        return reason ?: "yt-dlp exited with code $exitCode"
    }

    private fun killTree(process: Process) {
        // yt-dlp.exe (PyInstaller) sinh tiến trình con, giết mỗi tiến trình cha thì tiến trình con vẫn tải tiếp
        runCatching { process.toHandle().descendants().forEach { it.destroyForcibly() } }
        if (process.isAlive) process.destroyForcibly()
    }

    private suspend fun locateYtDlpWithPath(): Pair<File, String> {
        return withContext(Dispatchers.IO) { YtDlpLocator.locateWithPath() }
            ?: throw YtDlpNotFoundException(
                "yt-dlp was not found. Install it (winget install yt-dlp.yt-dlp) or set ABDM_YTDLP to its path."
            )
    }

    private fun parseProgress(line: String): Long? {
        if (!line.startsWith(PROGRESS_PREFIX)) return null
        return line.removePrefix(PROGRESS_PREFIX).trim().toDoubleOrNull()?.toLong()
    }

    private fun estimateSize(json: JsonObject): Long? {
        val streams = json["requested_formats"]?.jsonArray?.map { it.jsonObject } ?: listOf(json)
        val sizes = streams.map { it.number("filesize") ?: it.number("filesize_approx") }
        // chỉ tin tổng khi mọi luồng đều có số liệu
        if (sizes.isEmpty() || sizes.any { it == null }) return null
        return sizes.sumOf { it!! }.toLong().takeIf { it > 0 }
    }

    private fun JsonObject.string(key: String): String? {
        val element: JsonElement = this[key] ?: return null
        return (element as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun JsonObject.number(key: String): Double? {
        return (this[key] as? JsonPrimitive)?.doubleOrNull
    }

    internal fun resolveProxyArg(link: String): String? {
        val provider = proxyStrategyProvider() ?: return null
        return when (val strategy = provider.getProxyStrategyFor(link)) {
            ProxyStrategy.Direct -> ""
            is ProxyStrategy.ManualProxy -> formatManualProxy(strategy.proxy)
            ProxyStrategy.UseSystem -> {
                val selector = systemProxySelectorProvider()?.getSystemProxySelector()
                    ?: ProxySelector.getDefault()
                selectFirstJavaProxy(selector, link)
            }
            is ProxyStrategy.ByScript -> {
                val selector = autoConfigurableProxyProvider()?.getAutoConfigurableProxy(strategy.scriptPath)
                selectFirstJavaProxy(selector, link)
            }
        }
    }

    private fun formatManualProxy(proxy: ir.amirab.downloader.connection.proxy.Proxy): String {
        val scheme = when (proxy.type) {
            ProxyType.HTTP -> "http"
            ProxyType.SOCKS -> "socks5"
        }
        val auth = if (!proxy.username.isNullOrEmpty()) {
            val u = encodeUrlPart(proxy.username)
            val p = encodeUrlPart(proxy.password.orEmpty())
            "$u:$p@"
        } else {
            ""
        }
        val host = formatHost(proxy.host)
        return "$scheme://$auth$host:${proxy.port}"
    }

    private fun selectFirstJavaProxy(selector: ProxySelector?, link: String): String? {
        if (selector == null) return null
        val uri = runCatching { URI(link) }.getOrNull() ?: return null
        val selected = runCatching { selector.select(uri) }.getOrNull().orEmpty()
        val first = selected.firstOrNull { it.type() != Proxy.Type.DIRECT } ?: return null
        val addr = first.address() as? InetSocketAddress ?: return null
        val scheme = when (first.type()) {
            Proxy.Type.HTTP -> "http"
            Proxy.Type.SOCKS -> "socks5"
            Proxy.Type.DIRECT, null -> return null
        }
        val host = formatHost(addr.hostString)
        return "$scheme://$host:${addr.port}"
    }

    private fun formatHost(host: String): String {
        return if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
    }

    private fun encodeUrlPart(value: String): String {
        return URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
    }

    private companion object {
        const val PROGRESS_PREFIX = "ABDM|"
        const val METADATA_TIMEOUT_MS = 60_000L
        const val STDERR_LINES_TO_KEEP = 20
        const val STDERR_JOIN_TIMEOUT_MS = 1_000L
        const val FETCH_INFO_MAX_RETRIES = 2
        const val FETCH_INFO_RETRY_DELAY_MS = 1_500L
    }
}
