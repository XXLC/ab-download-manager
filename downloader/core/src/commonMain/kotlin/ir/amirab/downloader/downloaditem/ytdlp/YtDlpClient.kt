package ir.amirab.downloader.downloaditem.ytdlp

import ir.amirab.downloader.connection.IResponseInfo
import java.io.File
import java.io.IOException

/**
 * Cầu nối tới yt-dlp. Phần chạy tiến trình nằm ở desktopMain vì cần API JDK mà Android không có.
 */
interface YtDlpClient {
    /** Phiên bản yt-dlp đang cài, hoặc null nếu không tìm thấy yt-dlp. */
    suspend fun installedVersion(): String?

    /** Lấy thông tin video mà không tải. */
    suspend fun fetchInfo(link: String, preset: YtDlpPreset): YtDlpMediaInfo

    /** Lấy thông tin video có kèm cookie Netscape tạm (tương thích ngược với các cài đặt cũ). */
    suspend fun fetchInfo(
        link: String,
        preset: YtDlpPreset,
        cookiesTxt: String?,
    ): YtDlpMediaInfo = fetchInfo(link, preset)

    /**
     * Tải và chạy đến khi xong. Hủy coroutine sẽ dừng yt-dlp (kèm cả tiến trình con).
     * [onProgress] nhận tổng số byte đã tải của mọi luồng (video + audio) cộng dồn.
     * Trả về tệp cuối cùng mà yt-dlp báo, hoặc null nếu không đọc được.
     */
    suspend fun download(
        request: YtDlpDownloadRequest,
        onProgress: suspend (YtDlpProgress) -> Unit,
    ): File?
}

data class YtDlpMediaInfo(
    val title: String,
    val durationSeconds: Double?,
    val sizeBytes: Long?,
)

data class YtDlpProgress(
    val downloadedBytes: Long,
)

data class YtDlpDownloadRequest(
    val link: String,
    val preset: YtDlpPreset,
    val outputDirectory: File,
    /** thư mục riêng của lượt tải này cho tệp tạm và tệp dở của yt-dlp */
    val tempDirectory: File,
    /** tệp để yt-dlp ghi đường dẫn kết quả cuối cùng vào, nằm trong [tempDirectory] */
    val resultFile: File,
    /** tên tệp không có phần mở rộng, yt-dlp sẽ tự thêm đuôi theo [preset] */
    val baseName: String,
    val connections: Int,
    /** byte/giây, 0 là không giới hạn */
    val speedLimit: Long,
    /** thư mục cache riêng của lượt tải này để tránh xung đột khóa tệp cache giữa các tiến trình yt-dlp chạy song song */
    val cacheDirectory: File = tempDirectory.resolve("cache"),
    /** tệp cookies Netscape tạm nếu lượt tải cần cookie (ví dụ Bilibili), null nếu không dùng */
    val cookiesFile: File? = null,
)

open class YtDlpException(message: String, cause: Throwable? = null) : IOException(message, cause)

class YtDlpNotFoundException(message: String) : YtDlpException(message)

/**
 * Phân loại lỗi yt-dlp tạm thời (mạng/TLS/proxy/timeout/403/429/5xx/fragment) để chỉ tự thử lại khi có ích,
 * tránh lặp lại các lỗi vĩnh viễn như video đã xóa, riêng tư, link không hợp lệ hoặc định dạng không tồn tại.
 */
object YtDlpErrorClassifier {
    private val permanentMarkers = listOf(
        "unsupported url",
        "is not a valid url",
        "invalid url",
        "video unavailable",
        "private video",
        "this video is private",
        "this video has been removed",
        "removed by the uploader",
        "account associated with this video has been terminated",
        "members-only",
        "sign in to confirm",
        "requested format is not available",
        "no video formats found",
        "premieres in",
        "live event will begin",
        "copyright claim",
        "geoblocked",
        "not available in your country",
        "http error 404",
        "http error 410",
        "404: not found",
        "410: gone",
        "no such file or directory",
    )

    private val transientMarkers = listOf(
        "timed out",
        "timeout",
        "did not answer within",
        "connection reset",
        "connection refused",
        "connection aborted",
        "connection closed",
        "broken pipe",
        "unexpected eof",
        "recv failure",
        "ssl",
        "tls",
        "handshake",
        "temporary failure",
        "name resolution",
        "unable to download",
        "incomplete read",
        "fragment",
        "retrying",
        "giving up after",
        "http error 403",
        "http error 408",
        "http error 429",
        "http error 5",
        "500: internal server error",
        "502: bad gateway",
        "503: service unavailable",
        "504: gateway timeout",
        "server error",
        "bad gateway",
        "service unavailable",
        "too many requests",
        "rate limit",
        "try again",
        "network",
        "socket",
        "proxy",
        "read error",
        "errno",
        "winerror",
        "curl:",
    )

    fun isTransient(error: Throwable): Boolean {
        if (error is YtDlpNotFoundException || error is IllegalArgumentException || error is SecurityException) {
            return false
        }
        val msg = error.message?.lowercase().orEmpty()
        if (permanentMarkers.any { msg.contains(it) }) {
            return false
        }
        if (transientMarkers.any { msg.contains(it) }) {
            return true
        }
        val cause = error.cause
        if (cause != null && cause !== error && isTransient(cause)) {
            return true
        }
        return error !is YtDlpException && error is IOException
    }
}

data class YtDlpResponseInfo(
    val mediaInfo: YtDlpMediaInfo,
) : IResponseInfo {
    override val isSuccessFul: Boolean get() = true
    override val requiresAuth: Boolean get() = false
    override val requireBasicAuth: Boolean get() = false
    override val resumeSupport: Boolean get() = true
    override val isWebPage: Boolean get() = false
    override val unsuccessFullException: Throwable? get() = null
}
