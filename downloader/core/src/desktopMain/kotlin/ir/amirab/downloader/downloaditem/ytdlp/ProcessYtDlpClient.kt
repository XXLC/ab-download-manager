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

    override suspend fun fetchInfo(link: String, preset: YtDlpPreset): YtDlpMediaInfo {
        return fetchInfo(link, preset, cookiesTxt = null)
    }

    override suspend fun fetchInfo(
        link: String,
        preset: YtDlpPreset,
        cookiesTxt: String?,
    ): YtDlpMediaInfo {
        val (exe, freshPath) = locateYtDlpWithPath()
        var tempCookieFile: File? = null
        try {
            if (!cookiesTxt.isNullOrBlank()) {
                tempCookieFile = withContext(Dispatchers.IO) {
                    val created = Files.createTempFile("abdm-ytdlp-cookies-", ".txt").toFile()
                    try {
                        created.writeText(cookiesTxt, Charsets.UTF_8)
                        created
                    } catch (e: Throwable) {
                        runCatching { created.delete() }
                        throw e
                    }
                }
            }
            val proxyCandidates = resolveProxyCandidates(link)
            val output = runWithProxyFallbacks(proxyCandidates) { candidate ->
                val command = buildList {
                    add(exe.path)
                    addAll(listOf("-J", "--no-playlist", "--no-warnings", "--no-cache-dir"))
                    addAll(listOf("--extractor-retries", "3"))
                    appendProxyCliArg(candidate)
                    if (tempCookieFile != null) {
                        addAll(listOf("--cookies", tempCookieFile.path))
                    }
                    addAll(preset.ytDlpArgs)
                    add("--")
                    add(link)
                }
                runToEndWithRetry(command, freshPath = freshPath, proxyCandidate = candidate)
            }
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
        val proxyCandidates = resolveProxyCandidates(request.link)
        return runWithProxyFallbacks(proxyCandidates) { candidate ->
            val command = buildList {
                add(exe.path)
                addAll(listOf("--newline", "--no-playlist", "--no-warnings", "--no-mtime"))
                addAll(listOf("--cache-dir", request.cacheDirectory.path))
                appendProxyCliArg(candidate)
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
                val process = startProcess(command, freshPath, candidate)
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
            withContext(Dispatchers.IO) { readFinalFile(request.resultFile) }
        }
    }

    private fun readFinalFile(resultFile: File): File? {
        return runCatching {
            resultFile.readLines().lastOrNull { it.isNotBlank() }?.trim()?.let(::File)
        }.getOrNull()
    }

    private suspend fun <T> runWithProxyFallbacks(
        candidates: List<ProxyCandidate>,
        block: suspend (ProxyCandidate?) -> T,
    ): T {
        if (candidates.isEmpty()) {
            return block(null)
        }
        var lastError: Exception? = null
        for ((index, candidate) in candidates.withIndex()) {
            try {
                return block(candidate)
            } catch (e: Exception) {
                if (ExceptionUtils.isNormalCancellation(e) || !YtDlpErrorClassifier.isTransient(e)) {
                    throw e
                }
                lastError = e
                if (index == candidates.lastIndex) {
                    throw e
                }
            }
        }
        throw lastError ?: YtDlpException("All proxy candidates failed")
    }

    private suspend fun runToEndWithRetry(
        command: List<String>,
        freshPath: String,
        proxyCandidate: ProxyCandidate? = null,
    ): String {
        var attempt = 0
        while (true) {
            try {
                return runToEnd(command, freshPath = freshPath, proxyCandidate = proxyCandidate)
            } catch (e: Exception) {
                if (ExceptionUtils.isNormalCancellation(e) || !YtDlpErrorClassifier.isTransient(e)) {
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
        proxyCandidate: ProxyCandidate? = null,
    ): String = coroutineScope {
        val process = startProcess(command, freshPath, proxyCandidate)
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

    private suspend fun startProcess(
        command: List<String>,
        freshPath: String,
        proxyCandidate: ProxyCandidate? = null,
    ): Process = withContext(Dispatchers.IO) {
        val builder = ProcessBuilder(command)
        val env = builder.environment()
        // PATH của app có thể cũ (vừa cài yt-dlp/ffmpeg/deno bằng winget) nên nạp lại từ hệ thống
        env[pathVariableName(builder)] = freshPath
        applyProxyEnvironment(env, proxyCandidate)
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

    internal sealed interface ProxyCandidate {
        data object Direct : ProxyCandidate
        data class ProxyUrl(
            val url: String,
            val hasCredentials: Boolean,
        ) : ProxyCandidate
    }

    internal fun resolveProxyCandidates(link: String): List<ProxyCandidate> {
        val provider = proxyStrategyProvider() ?: return emptyList()
        return when (val strategy = provider.getProxyStrategyFor(link)) {
            ProxyStrategy.Direct -> listOf(ProxyCandidate.Direct)
            is ProxyStrategy.ManualProxy -> listOf(
                ProxyCandidate.ProxyUrl(
                    url = formatManualProxy(strategy.proxy),
                    hasCredentials = !strategy.proxy.username.isNullOrEmpty() || !strategy.proxy.password.isNullOrEmpty(),
                )
            )
            ProxyStrategy.UseSystem -> {
                val selector = systemProxySelectorProvider()?.getSystemProxySelector()
                    ?: ProxySelector.getDefault()
                selectJavaProxies(selector, link)
            }
            is ProxyStrategy.ByScript -> {
                val selector = autoConfigurableProxyProvider()?.getAutoConfigurableProxy(strategy.scriptPath)
                selectJavaProxies(selector, link)
            }
        }
    }

    internal fun MutableList<String>.appendProxyCliArg(candidate: ProxyCandidate?) {
        when (candidate) {
            null -> Unit
            ProxyCandidate.Direct -> addAll(listOf("--proxy", ""))
            is ProxyCandidate.ProxyUrl -> {
                // Không truyền URL chứa username/password qua argv để tránh lộ thông tin xác thực trong danh sách tiến trình
                if (!candidate.hasCredentials) {
                    addAll(listOf("--proxy", candidate.url))
                }
            }
        }
    }

    internal fun applyProxyEnvironment(env: MutableMap<String, String>, candidate: ProxyCandidate?) {
        if (candidate == null) return
        // Xóa các biến môi trường proxy kế thừa để lựa chọn DIRECT hoặc proxy chỉ định không bị ghi đè
        val proxyKeys = env.keys.filter { key ->
            PROXY_ENV_KEYS.any { it.equals(key, ignoreCase = true) }
        }
        proxyKeys.forEach { env.remove(it) }

        if (candidate is ProxyCandidate.ProxyUrl && candidate.hasCredentials) {
            env["HTTP_PROXY"] = candidate.url
            env["HTTPS_PROXY"] = candidate.url
            env["ALL_PROXY"] = candidate.url
            env["http_proxy"] = candidate.url
            env["https_proxy"] = candidate.url
            env["all_proxy"] = candidate.url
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

    private fun selectJavaProxies(selector: ProxySelector?, link: String): List<ProxyCandidate> {
        if (selector == null) return emptyList()
        val uri = runCatching { URI(link) }.getOrNull() ?: return emptyList()
        val selected = runCatching { selector.select(uri) }.getOrNull().orEmpty()
        return selected.mapNotNull { javaProxy ->
            when (javaProxy.type()) {
                Proxy.Type.DIRECT -> ProxyCandidate.Direct
                Proxy.Type.HTTP -> {
                    val addr = javaProxy.address() as? InetSocketAddress ?: return@mapNotNull null
                    ProxyCandidate.ProxyUrl("http://${formatHost(addr.hostString)}:${addr.port}", hasCredentials = false)
                }
                Proxy.Type.SOCKS -> {
                    val addr = javaProxy.address() as? InetSocketAddress ?: return@mapNotNull null
                    ProxyCandidate.ProxyUrl("socks5://${formatHost(addr.hostString)}:${addr.port}", hasCredentials = false)
                }
                null -> null
            }
        }.distinct()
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
        val PROXY_ENV_KEYS = listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY")
    }
}
