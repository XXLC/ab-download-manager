package ir.amirab.downloader.downloaditem.ytdlp

import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.destination.DownloadDestination
import ir.amirab.downloader.downloaditem.DownloadJob
import ir.amirab.downloader.downloaditem.DownloadJobExtraConfig
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.IDownloadItem
import ir.amirab.downloader.utils.ExceptionUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Tải bằng yt-dlp. Tạm dừng là dừng tiến trình, tiếp tục là chạy lại (yt-dlp tự nối tiếp từ tệp `.part`).
 * Tự động tiếp tục (auto-resume) tối đa [downloadManager.settings.ytDlpMaxRetryCount] lần (mặc định 5)
 * sau mỗi [downloadManager.settings.ytDlpRetryDelaySeconds] giây (mặc định 5s) khi gặp lỗi tạm thời,
 * và không tự thử lại khi không tìm thấy tệp thực thi yt-dlp.
 */
class YtDlpDownloadJob(
    override val downloadItem: YtDlpDownloadItem,
    downloadManager: DownloadManager,
    private val client: YtDlpClient,
) : DownloadJob(
    downloadManager = downloadManager,
) {
    private val listDb by downloadManager::dlListDb

    private lateinit var destination: YtDlpDestination
    private val itemSaveLock = Mutex()
    private val downloadedBytes = AtomicLong(0)
    @Volatile
    private var lastSavedDownloadItem: YtDlpDownloadItem? = null

    init {
        scope.coroutineContext.job.invokeOnCompletion {
            clearSessionCookies()
        }
    }

    override fun getDestination(): DownloadDestination = destination

    override suspend fun actualBoot() {
        initializeDestination()
    }

    override fun initializeDestination() {
        destination = YtDlpDestination(
            outputFile = downloadManager.calculateOutputFile(downloadItem),
            tempDirectory = downloadManager.downloadDataFolder.resolve(id.toString()),
        )
    }

    override suspend fun resume() {
        if (!_isDownloadActive.compareAndSet(false, true)) {
            return
        }
        // Đặt trạng thái Resuming đồng bộ ngay lập tức để ManualDownloadQueue.canActivateJob()
        // không thấy nhầm IDLE và gọi resume() lần nữa khi nhiều video được bấm Download liên tiếp.
        _status.update { DownloadJobStatus.Resuming }
        val activeScope = newScopeBasedOn(scope).also { activeDownloadScope = it }
        activeScope.launch {
            boot()
            var isFirstAttempt = true
            var retryCount = 0

            while (true) {
                onDownloadResuming(isFirstAttempt = isFirstAttempt)
                try {
                    destination.prepareDestinationFolder()
                    val cookiesFile = prepareCookiesFile()
                    var started = false
                    val finalFile = try {
                        client.download(createRequest(cookiesFile)) { progress ->
                            downloadedBytes.set(progress.downloadedBytes)
                            // contentLength là ước lượng từ lúc kiểm tra link, nới ra để phần trăm không vượt 100%
                            if (downloadItem.contentLength > 0 && progress.downloadedBytes > downloadItem.contentLength) {
                                downloadItem.contentLength = progress.downloadedBytes
                            }
                            if (!started) {
                                started = true
                                markAsDownloading()
                            }
                        }
                    } finally {
                        deleteCookiesFileOnDisk()
                    }
                    adoptActualOutputName(finalFile)
                    onDownloadFinished()
                    return@launch
                } catch (e: Exception) {
                    if (ExceptionUtils.isNormalCancellation(e)) {
                        // pause() is already in charge of this
                        return@launch
                    }
                    val maxRetries = downloadManager.settings.ytDlpMaxRetryCount.coerceAtLeast(0)
                    val retryDelayMs = downloadManager.settings.ytDlpRetryDelaySeconds.coerceAtLeast(1) * 1_000L
                    val canRetry = YtDlpErrorClassifier.isTransient(e) && retryCount < maxRetries
                    if (canRetry) {
                        retryCount++
                        isFirstAttempt = false
                        _status.update { DownloadJobStatus.Retrying(retryDelayMs) }
                        delay(retryDelayMs)
                        continue
                    }
                    // pause() cancels this scope, so it must run from the main one
                    scope.launch { pause(e) }
                    return@launch
                }
            }
        }
    }

    private suspend fun markAsDownloading() {
        downloadItem.status = DownloadStatus.Downloading
        if (downloadItem.startTime == null) {
            downloadItem.startTime = System.currentTimeMillis()
        }
        saveState()
        onDownloadResumed()
    }

    private suspend fun prepareCookiesFile(): File? {
        val raw = downloadItem.cookiesTxt
        val file = destination.cookiesFile
        return withContext(Dispatchers.IO) {
            if (!raw.isNullOrBlank()) {
                file.parentFile?.mkdirs()
                try {
                    file.writeText(raw, Charsets.UTF_8)
                    file
                } catch (e: Throwable) {
                    runCatching { file.delete() }
                    throw e
                }
            } else {
                if (file.exists()) {
                    file.delete()
                }
                null
            }
        }
    }

    private fun deleteCookiesFileOnDisk() {
        if (::destination.isInitialized) {
            runCatching { destination.cookiesFile.delete() }
        }
    }

    private fun clearSessionCookies() {
        downloadItem.cookiesTxt = null
        deleteCookiesFileOnDisk()
    }

    private fun createRequest(cookiesFile: File?): YtDlpDownloadRequest {
        val output = destination.outputFile
        // Giới hạn số luồng mặc định cho yt-dlp (tối đa 8) để khi tải nhiều video cùng lúc không
        // mở quá nhiều kết nối đồng thời tới YouTube, vẫn tôn trọng cấu hình riêng trên từng mục tải.
        val connections = downloadItem.preferredConnectionCount
            ?: downloadManager.settings.defaultThreadCount.coerceIn(1, MAX_DEFAULT_CONNECTIONS)
        return YtDlpDownloadRequest(
            link = downloadItem.link,
            preset = downloadItem.preset,
            outputDirectory = output.parentFile,
            tempDirectory = destination.tempDirectory,
            cacheDirectory = destination.cacheDirectory,
            resultFile = destination.resultFile,
            cookiesFile = cookiesFile,
            baseName = destination.baseName,
            connections = connections,
            speedLimit = downloadItem.speedLimit,
        )
    }

    /**
     * yt-dlp có thể chọn đuôi khác dự kiến, cập nhật tên để item trỏ đúng tệp mà chính yt-dlp báo
     * (không dò theo tên trong thư mục để khỏi nhận nhầm tệp cũ hay tệp của lượt tải khác).
     */
    private fun adoptActualOutputName(finalFile: File?) {
        if (finalFile == null || finalFile.canonicalFile == destination.outputFile) return
        if (finalFile.canonicalFile.parentFile != destination.outputFile.parentFile) return
        downloadItem.name = finalFile.name
        initializeDestination()
    }

    override suspend fun pause(throwable: Throwable) {
        boot()
        if (status.value == DownloadJobStatus.Finished) {
            return
        }
        activeDownloadScope?.coroutineContext?.job?.cancelAndJoin()
        activeDownloadScope = null
        clearSessionCookies()
        onDownloadCanceled(throwable)
    }

    override suspend fun reset() {
        pause()
        clearSessionCookies()
        destination.cleanUpJunkFiles()
        destination.deleteOutputFile()
        downloadedBytes.set(0)
        downloadItem.contentLength = IDownloadItem.LENGTH_UNKNOWN
        downloadItem.status = DownloadStatus.Added
        downloadItem.startTime = null
        downloadItem.completeTime = null
        saveState()
        downloadManager.onDownloadItemChange(downloadItem)
    }

    override fun getDownloadedSize(): Long {
        return if (isDownloadActive.value) {
            downloadedBytes.get()
        } else {
            destination.sizeOnDisk()
        }
    }

    override fun onDownloadFinishedBeforeSave() {
        downloadItem.contentLength = destination.outputFile.length()
        clearSessionCookies()
    }

    override suspend fun actualSaveState() {
        itemSaveLock.withLock {
            if (lastSavedDownloadItem != downloadItem) {
                listDb.update(downloadItem)
                lastSavedDownloadItem = downloadItem.copy()
            }
        }
    }

    override suspend fun actualRestoreState() {
        itemSaveLock.withLock {
            lastSavedDownloadItem?.let {
                downloadItem.applyFrom(it)
            }
        }
    }

    override suspend fun changeConfig(
        updater: (IDownloadItem) -> Unit,
        extraConfig: DownloadJobExtraConfig?,
    ): IDownloadItem {
        boot()
        val previousItem = downloadItem.copy()
        val newItem = previousItem.copy().apply(updater)
        val previousDestination = downloadManager.calculateOutputFile(previousItem)
        val newDestination = downloadManager.calculateOutputFile(newItem)
        val shouldUpdateDestination = previousDestination != newDestination
        // dữ liệu tải dở của link hoặc preset cũ không dùng lại được cho link hoặc preset mới
        val partialDataInvalidated = previousItem.link != newItem.link ||
                previousItem.formatPreset != newItem.formatPreset
        val needsRestart = isDownloadActive.value && (
                shouldUpdateDestination ||
                        partialDataInvalidated ||
                        previousItem.preferredConnectionCount != newItem.preferredConnectionCount ||
                        previousItem.speedLimit != newItem.speedLimit
                )
        if (needsRestart) {
            pause()
        }
        if (partialDataInvalidated) {
            destination.cleanUpJunkFiles()
            downloadedBytes.set(0)
        }
        if (shouldUpdateDestination) {
            destination.moveOutput(newDestination)
        }
        downloadItem.applyFrom(newItem)
        if (shouldUpdateDestination) {
            initializeDestination()
        }
        saveState()
        if (needsRestart) {
            resume()
        }
        return downloadItem
    }

    override fun reloadSettings() {
        // thread count is read when yt-dlp starts, nothing to apply live
    }

    override suspend fun extraConfigsReceived(config: DownloadJobExtraConfig) {
        // yt-dlp has no extra config
    }

    private companion object {
        const val MAX_DEFAULT_CONNECTIONS = 8
    }
}
