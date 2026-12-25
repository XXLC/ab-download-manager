package ir.amirab.downloader.downloaditem.ytdlp

import java.io.File

internal object YtDlpLocator {
    private const val OVERRIDE_ENV = "ABDM_YTDLP"
    private const val PATH_CACHE_TTL_MS = 5_000L
    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    @Volatile
    private var cachedPath: String? = null
    @Volatile
    private var cachedPathUpdatedAt: Long = 0L

    /**
     * PATH hiện tại của app, cộng thêm PATH hệ thống/người dùng đọc lại từ registry trên Windows.
     * Cache ngắn (5 giây) để khi nhiều lượt tải khởi động cùng lúc không gọi lặp `reg query`,
     * nhưng vẫn nhận ngay nếu người dùng vừa cài yt-dlp/ffmpeg/deno mới.
     */
    fun freshPath(): String {
        val current = System.getenv("PATH").orEmpty()
        if (!isWindows) return current
        val now = System.currentTimeMillis()
        val cached = cachedPath
        if (cached != null && now - cachedPathUpdatedAt < PATH_CACHE_TTL_MS) {
            return cached
        }
        val fresh = listOf(
            readRegistryPath("HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment"),
            readRegistryPath("HKCU\\Environment"),
        )
        val merged = (current.split(File.pathSeparator) + fresh.flatMap { it.split(File.pathSeparator) })
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(File.pathSeparator)
        cachedPath = merged
        cachedPathUpdatedAt = now
        return merged
    }

    fun locate(): File? = locateWithPath()?.first

    fun locateWithPath(): Pair<File, String>? {
        val path = freshPath()
        System.getenv(OVERRIDE_ENV)?.takeIf { it.isNotBlank() }?.let {
            File(it).takeIf(File::isFile)?.let { file -> return file to path }
        }
        val names = if (isWindows) listOf("yt-dlp.exe") else listOf("yt-dlp")
        val exe = path.split(File.pathSeparator)
            .asSequence()
            .filter { it.isNotBlank() }
            .flatMap { dir -> names.map { File(dir, it) } }
            .firstOrNull { it.isFile }
            ?: return null
        return exe to path
    }

    private fun readRegistryPath(key: String): String {
        return runCatching {
            val process = ProcessBuilder("reg", "query", key, "/v", "Path").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().readText()
            process.waitFor()
            // dòng có dạng:    Path    REG_EXPAND_SZ    giá_trị
            val value = Regex("""Path\s+REG_(?:EXPAND_)?SZ\s+(.*)""").find(text)?.groupValues?.get(1)?.trim().orEmpty()
            expandEnvironmentVariables(value)
        }.getOrDefault("")
    }

    private fun expandEnvironmentVariables(value: String): String {
        return Regex("%([^%]+)%").replace(value) { match ->
            System.getenv(match.groupValues[1]) ?: match.value
        }
    }
}
