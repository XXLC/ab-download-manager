package ir.amirab.downloader.downloaditem.ytdlp

import ir.amirab.downloader.DownloadManager
import ir.amirab.downloader.DownloadManagerEvents
import ir.amirab.downloader.DownloadSettings
import ir.amirab.downloader.DownloaderRegistry
import ir.amirab.downloader.NewDownloadItemProps
import ir.amirab.downloader.connection.proxy.Proxy
import ir.amirab.downloader.connection.proxy.ProxyStrategy
import ir.amirab.downloader.connection.proxy.ProxyStrategyProvider
import ir.amirab.downloader.connection.proxy.ProxyType
import ir.amirab.downloader.db.IDownloadListDb
import ir.amirab.downloader.db.IDownloadPartListDb
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.EmptyContext
import ir.amirab.downloader.downloaditem.IDownloadItem
import ir.amirab.downloader.part.Parts
import ir.amirab.downloader.queue.ManualDownloadQueue
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.downloader.utils.IDiskStat
import ir.amirab.downloader.utils.OnDuplicateStrategy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class YtDlpConcurrencyAndQueueTest {

    private class InMemoryDownloadListDb : IDownloadListDb {
        private val items = ConcurrentHashMap<Long, IDownloadItem>()
        private val lastId = AtomicInteger(0)

        override suspend fun getAll(): List<IDownloadItem> = items.values.toList()
        override suspend fun getById(id: Long): IDownloadItem? = items[id]
        override suspend fun add(item: IDownloadItem) {
            items[item.id] = item
            lastId.updateAndGet { maxOf(it, item.id.toInt()) }
        }

        override suspend fun update(item: IDownloadItem) {
            items[item.id] = item
        }

        override suspend fun remove(item: IDownloadItem) {
            items.remove(item.id)
        }

        override suspend fun removeById(itemId: Long) {
            items.remove(itemId)
        }

        override suspend fun getLastId(): Long = lastId.get().toLong()
    }

    private class InMemoryPartListDb : IDownloadPartListDb {
        private val parts = ConcurrentHashMap<Long, Parts>()
        override suspend fun getParts(id: Long): Parts? = parts[id]
        override suspend fun setParts(id: Long, parts: Parts) {
            this.parts[id] = parts
        }

        override suspend fun clear() = parts.clear()
        override suspend fun removeParts(id: Long) {
            parts.remove(id)
        }
    }

    private fun createHarness(
        client: YtDlpClient,
        settings: DownloadSettings = DownloadSettings(defaultThreadCount = 32, maxDownloadRetryCount = 2),
        maxConcurrent: Int = 3,
    ): Triple<DownloadManager, ManualDownloadQueue, File> {
        val tempRoot = Files.createTempDirectory("abdm-ytdlp-test").toFile()
        val dataFolder = File(tempRoot, "data").apply { mkdirs() }
        val registry = DownloaderRegistry().apply {
            add(YtDlpDownloader(client))
        }
        val manager = DownloadManager(
            dlListDb = InMemoryDownloadListDb(),
            partListDb = InMemoryPartListDb(),
            settings = settings,
            emptyFileCreator = EmptyFileCreator(
                diskStat = object : IDiskStat {
                    override fun getRemainingSpace(path: File): Long = Long.MAX_VALUE
                },
                useSparseFile = { false },
            ),
            downloaderRegistry = registry,
            downloadDataFolder = dataFolder,
        )
        val queueScope = CoroutineScope(SupervisorJob())
        val queue = ManualDownloadQueue(manager, queueScope)
        runBlocking {
            manager.boot()
            queue.boot()
            queue.setMaxConcurrent(maxConcurrent)
        }
        return Triple(manager, queue, tempRoot)
    }

    private suspend fun DownloadManager.addYtDlp(outputDir: File, index: Int): Long {
        val item = YtDlpDownloadItem(
            id = -1,
            folder = outputDir.path,
            name = "video-$index.mp4",
            link = "https://www.youtube.com/watch?v=testVideo00$index",
            contentLength = 1024L,
        )
        return addDownload(
            NewDownloadItemProps(
                downloadItem = item,
                onDuplicateStrategy = OnDuplicateStrategy.AddNumbered,
                extraConfig = null,
                context = EmptyContext,
            )
        )
    }

    @Test
    fun multipleYtDlpDownloadsRunConcurrentlyWithIsolatedTempAndCacheDirs() = runBlocking {
        val activeCount = AtomicInteger(0)
        val maxObservedConcurrent = AtomicInteger(0)
        val allThreeStarted = CompletableDeferred<Unit>()
        val allowFinish = CompletableDeferred<Unit>()
        val capturedRequests = CopyOnWriteArrayList<YtDlpDownloadRequest>()

        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset, cookiesTxt: String?) =
                YtDlpMediaInfo(link, 10.0, 1024L)
            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                capturedRequests.add(request)
                val nowActive = activeCount.incrementAndGet()
                maxObservedConcurrent.updateAndGet { maxOf(it, nowActive) }
                onProgress(YtDlpProgress(256L))
                if (nowActive == 3) {
                    allThreeStarted.complete(Unit)
                }
                allowFinish.await()
                activeCount.decrementAndGet()
                val out = File(request.outputDirectory, "${request.baseName}.mp4")
                out.writeBytes(ByteArray(512))
                return out
            }
        }

        val (manager, queue, tempRoot) = createHarness(client, maxConcurrent = 3)
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val ids = (1..3).map { manager.addYtDlp(outDir, it) }
            ids.forEach { queue.resume(it) }

            withTimeout(5_000) { allThreeStarted.await() }
            assertEquals(3, maxObservedConcurrent.get(), "All 3 yt-dlp jobs should run concurrently")
            assertEquals(3, capturedRequests.map { it.tempDirectory.canonicalPath }.toSet().size)
            assertEquals(3, capturedRequests.map { it.cacheDirectory.canonicalPath }.toSet().size)
            assertTrue(capturedRequests.all { it.connections == 8 }, "Default connections should be capped at 8")

            allowFinish.complete(Unit)
            withTimeout(5_000) {
                while (manager.getDownloadList().any { it.status != DownloadStatus.Completed }) {
                    kotlinx.coroutines.delay(50)
                }
            }
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun excessDownloadsWaitInQueueAndStartInOrderWhenSlotFrees() = runBlocking {
        val activeCount = AtomicInteger(0)
        val maxObservedConcurrent = AtomicInteger(0)
        val startOrder = CopyOnWriteArrayList<String>()
        val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset, cookiesTxt: String?) =
                YtDlpMediaInfo(link, 10.0, 1024L)
            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                val now = activeCount.incrementAndGet()
                maxObservedConcurrent.updateAndGet { maxOf(it, now) }
                startOrder.add(request.baseName)
                onProgress(YtDlpProgress(128L))
                gates.computeIfAbsent(request.baseName) { CompletableDeferred() }.await()
                activeCount.decrementAndGet()
                val out = File(request.outputDirectory, "${request.baseName}.mp4")
                out.writeBytes(ByteArray(256))
                return out
            }
        }

        val (manager, queue, tempRoot) = createHarness(client, maxConcurrent = 1)
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val ids = (1..3).map { manager.addYtDlp(outDir, it) }
            ids.forEach { queue.resume(it) }

            withTimeout(5_000) {
                while (startOrder.size < 1) kotlinx.coroutines.delay(25)
            }
            assertEquals(listOf("video-1"), startOrder.toList())
            assertEquals(listOf(ids[1], ids[2]), queue.pendingItems.value)

            // Finish video-1 -> video-2 should start automatically
            gates.computeIfAbsent("video-1") { CompletableDeferred() }.complete(Unit)
            withTimeout(5_000) {
                while (startOrder.size < 2) kotlinx.coroutines.delay(25)
            }
            assertEquals(listOf("video-1", "video-2"), startOrder.toList())

            // Finish video-2 -> video-3 should start automatically
            gates.computeIfAbsent("video-2") { CompletableDeferred() }.complete(Unit)
            withTimeout(5_000) {
                while (startOrder.size < 3) kotlinx.coroutines.delay(25)
            }
            gates.computeIfAbsent("video-3") { CompletableDeferred() }.complete(Unit)

            withTimeout(5_000) {
                while (manager.getDownloadList().any { it.status != DownloadStatus.Completed }) {
                    kotlinx.coroutines.delay(50)
                }
            }
            assertEquals(1, maxObservedConcurrent.get(), "Concurrency must respect maxConcurrent=1")
            assertEquals(listOf("video-1", "video-2", "video-3"), startOrder.toList())
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun transientErrorRetriesAutomaticallyAndNotFoundFailsImmediately() = runBlocking {
        val attempts = AtomicInteger(0)
        val attemptTimes = CopyOnWriteArrayList<Long>()
        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset, cookiesTxt: String?) =
                YtDlpMediaInfo(link, 10.0, 1024L)
            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                if (request.baseName == "video-2") {
                    throw YtDlpNotFoundException("yt-dlp not found")
                }
                if (request.baseName == "video-3") {
                    attempts.incrementAndGet()
                    throw YtDlpException("ERROR: persistent failure")
                }
                attemptTimes.add(System.currentTimeMillis())
                if (attemptTimes.size < 3) {
                    onProgress(YtDlpProgress(100L))
                    throw YtDlpException("ERROR: HTTP Error 403: Forbidden")
                }
                val out = File(request.outputDirectory, "${request.baseName}.mp4")
                out.writeBytes(ByteArray(300))
                return out
            }
        }

        // Verify defaults are 5 retries and 5s delay
        val defaultSettings = DownloadSettings()
        assertEquals(5, defaultSettings.ytDlpMaxRetryCount)
        assertEquals(5, defaultSettings.ytDlpRetryDelaySeconds)

        val (manager, queue, tempRoot) = createHarness(
            client = client,
            settings = DownloadSettings(ytDlpMaxRetryCount = 2, ytDlpRetryDelaySeconds = 1),
            maxConcurrent = 2,
        )
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val retryId = manager.addYtDlp(outDir, 1)
            val missingId = manager.addYtDlp(outDir, 2)
            val exhaustId = manager.addYtDlp(outDir, 3)

            queue.resume(missingId)
            withTimeout(5_000) {
                manager.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCanceled && it.downloadItem.id == missingId }
                    .first()
            }
            assertEquals(DownloadStatus.Error, manager.dlListDb.getById(missingId)?.status)

            // Fails twice then succeeds on 3rd attempt (initial + 2 retries, 1s delay each)
            queue.resume(retryId)
            withTimeout(10_000) {
                while (manager.dlListDb.getById(retryId)?.status != DownloadStatus.Completed) {
                    kotlinx.coroutines.delay(50)
                }
            }
            assertEquals(3, attemptTimes.size, "Should succeed after 2 configured retries")
            assertTrue(attemptTimes[1] - attemptTimes[0] >= 900L, "Retry delay should respect ytDlpRetryDelaySeconds")

            // Persistent failure stops after initial attempt + 2 retries = 3 attempts total
            queue.resume(exhaustId)
            withTimeout(10_000) {
                manager.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCanceled && it.downloadItem.id == exhaustId }
                    .first()
            }
            assertEquals(3, attempts.get(), "Should attempt 1 initial + 2 retries then stop with Error")
            assertEquals(DownloadStatus.Error, manager.dlListDb.getById(exhaustId)?.status)
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun temporaryCookiesFileIsProvidedDuringDownloadAndWipedOnCompletion() = runBlocking {
        var seenCookiesContent: String? = null
        var seenCookiesFile: File? = null
        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset, cookiesTxt: String?) =
                YtDlpMediaInfo(link, 10.0, 1024L)

            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                seenCookiesFile = request.cookiesFile
                seenCookiesContent = request.cookiesFile?.takeIf { it.isFile }?.readText(Charsets.UTF_8)
                onProgress(YtDlpProgress(256L))
                val out = File(request.outputDirectory, "${request.baseName}.mp4")
                out.writeBytes(ByteArray(256))
                return out
            }
        }

        val (manager, queue, tempRoot) = createHarness(client, maxConcurrent = 1)
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val sampleCookie = "# Netscape HTTP Cookie File\n.bilibili.com\tTRUE\t/\tTRUE\t0\tSESSDATA\tabc123\n"
            val id = manager.addDownload(
                NewDownloadItemProps(
                    downloadItem = YtDlpDownloadItem(
                        id = -1,
                        folder = outDir.path,
                        name = "bili-video.mp4",
                        link = "https://www.bilibili.com/video/BV1GJ411x7h7",
                        contentLength = 1024L,
                        cookiesTxt = sampleCookie,
                    ),
                    onDuplicateStrategy = OnDuplicateStrategy.AddNumbered,
                    extraConfig = null,
                    context = EmptyContext,
                )
            )
            queue.resume(id)
            withTimeout(5_000) {
                while (manager.dlListDb.getById(id)?.status != DownloadStatus.Completed) {
                    kotlinx.coroutines.delay(50)
                }
            }
            assertEquals(sampleCookie, seenCookiesContent)
            assertTrue(seenCookiesFile?.exists() == false, "Temp cookies file must be deleted after completion")
            val savedItem = manager.dlListDb.getById(id) as YtDlpDownloadItem
            assertEquals(null, savedItem.cookiesTxt, "Cookies must not remain persisted after completion")
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun processYtDlpClientResolvesProxyStrategiesToCliArgs() {
        val directClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.Direct
                }
            }
        )
        assertEquals("", directClient.resolveProxyArg("https://www.pornhub.com/view_video.php?viewkey=abc"))

        val httpClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.ManualProxy(
                        Proxy(ProxyType.HTTP, "127.0.0.1", 7890, "user name", "p@ss")
                    )
                }
            }
        )
        assertEquals(
            "http://user%20name:p%40ss@127.0.0.1:7890",
            httpClient.resolveProxyArg("https://www.pornhub.com/view_video.php?viewkey=abc"),
        )

        val socksClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.ManualProxy(
                        Proxy(ProxyType.SOCKS, "127.0.0.1", 10808, null, null)
                    )
                }
            }
        )
        assertEquals(
            "socks5://127.0.0.1:10808",
            socksClient.resolveProxyArg("https://www.pornhub.com/view_video.php?viewkey=abc"),
        )
    }
}
