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
import ir.amirab.downloader.connection.proxy.SystemProxySelectorProvider
import ir.amirab.downloader.db.IDownloadListDb
import ir.amirab.downloader.db.IDownloadPartListDb
import ir.amirab.downloader.downloaditem.DownloadJobStatus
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset) =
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
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset) =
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
    fun transientErrorRetriesAutomaticallyAndPermanentErrorsFailImmediately() = runBlocking {
        val transientAttempts = AtomicInteger(0)
        val permanentAttempts = AtomicInteger(0)
        val attemptTimes = CopyOnWriteArrayList<Long>()
        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset) =
                YtDlpMediaInfo(link, 10.0, 1024L)
            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                if (request.baseName == "video-2") {
                    throw YtDlpNotFoundException("yt-dlp not found")
                }
                if (request.baseName == "video-3") {
                    transientAttempts.incrementAndGet()
                    throw YtDlpException("ERROR: curl: (35) Recv failure: Connection was reset")
                }
                if (request.baseName == "video-4") {
                    permanentAttempts.incrementAndGet()
                    throw YtDlpException("ERROR: [youtube] testVideo004: Video unavailable")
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
            val permanentId = manager.addYtDlp(outDir, 4)

            // Subscribe BEFORE resuming to avoid missing fast immediate OnJobCanceled emissions
            val missingCanceled = async(start = CoroutineStart.UNDISPATCHED) {
                manager.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCanceled && it.downloadItem.id == missingId }
                    .first()
            }
            queue.resume(missingId)
            withTimeout(5_000) { missingCanceled.await() }
            assertEquals(DownloadStatus.Error, manager.dlListDb.getById(missingId)?.status)

            val permanentCanceled = async(start = CoroutineStart.UNDISPATCHED) {
                manager.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCanceled && it.downloadItem.id == permanentId }
                    .first()
            }
            queue.resume(permanentId)
            withTimeout(5_000) { permanentCanceled.await() }
            assertEquals(1, permanentAttempts.get(), "Permanent yt-dlp errors must not be retried")
            assertEquals(DownloadStatus.Error, manager.dlListDb.getById(permanentId)?.status)

            // Fails twice with transient 403 then succeeds on 3rd attempt (initial + 2 retries, 1s delay each)
            queue.resume(retryId)
            withTimeout(10_000) {
                while (manager.dlListDb.getById(retryId)?.status != DownloadStatus.Completed) {
                    kotlinx.coroutines.delay(50)
                }
            }
            assertEquals(3, attemptTimes.size, "Should succeed after 2 configured retries")
            assertTrue(attemptTimes[1] - attemptTimes[0] >= 900L, "Retry delay should respect ytDlpRetryDelaySeconds")

            // Transient failure stops after initial attempt + 2 retries = 3 attempts total
            val exhaustCanceled = async(start = CoroutineStart.UNDISPATCHED) {
                manager.listOfJobsEvents
                    .filter { it is DownloadManagerEvents.OnJobCanceled && it.downloadItem.id == exhaustId }
                    .first()
            }
            queue.resume(exhaustId)
            withTimeout(10_000) { exhaustCanceled.await() }
            assertEquals(3, transientAttempts.get(), "Should attempt 1 initial + 2 retries then stop with Error")
            assertEquals(DownloadStatus.Error, manager.dlListDb.getById(exhaustId)?.status)
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun stopAllPausesRetryingJobsAndCookiesAreWipedOnFailureAndNotSerialized() = runBlocking {
        var seenCookiesFile: File? = null
        val enteredRetry = CompletableDeferred<Unit>()
        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset) =
                YtDlpMediaInfo(link, 10.0, 1024L)

            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                seenCookiesFile = request.cookiesFile
                assertTrue(request.cookiesFile?.isFile == true, "Cookies file should exist during active download")
                enteredRetry.complete(Unit)
                throw YtDlpException("ERROR: HTTP Error 503: Service Unavailable")
            }
        }

        val sampleCookie = "# Netscape HTTP Cookie File\n.bilibili.com\tTRUE\t/\tTRUE\t0\tSESSDATA\tsecret123\n"
        val item = YtDlpDownloadItem(
            id = 1,
            folder = ".",
            name = "bili.mp4",
            link = "https://www.bilibili.com/video/BV1GJ411x7h7",
            cookiesTxt = sampleCookie,
        )
        val serialized = Json.encodeToString(item)
        assertFalse(serialized.contains("SESSDATA"), "Session cookies must never be serialized to disk")

        val (manager, queue, tempRoot) = createHarness(
            client = client,
            settings = DownloadSettings(ytDlpMaxRetryCount = 5, ytDlpRetryDelaySeconds = 30),
            maxConcurrent = 1,
        )
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val id = manager.addDownload(
                NewDownloadItemProps(
                    downloadItem = YtDlpDownloadItem(
                        id = -1,
                        folder = outDir.path,
                        name = "bili-retry.mp4",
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
                enteredRetry.await()
                while (manager.getJobStatusOf(id) !is DownloadJobStatus.Retrying) {
                    kotlinx.coroutines.delay(25)
                }
            }
            // Temp file must already be deleted while sleeping in retry delay
            assertFalse(seenCookiesFile?.exists() == true, "Temp cookies file must be removed right after attempt ends")

            // stopAll must pause jobs in Retrying status too and wipe in-memory cookies
            manager.stopAll()
            withTimeout(5_000) {
                while (manager.getJobStatusOf(id) is DownloadJobStatus.IsActive) {
                    kotlinx.coroutines.delay(25)
                }
            }
            val savedItem = manager.dlListDb.getById(id) as YtDlpDownloadItem
            assertEquals(null, savedItem.cookiesTxt, "Cookies must be cleared on pause/stopAll")
            assertFalse(seenCookiesFile?.exists() == true, "Temp cookies file must not remain on disk")
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun concurrentResumesDoNotCreateDuplicateJobs() = runBlocking {
        val startGate = CompletableDeferred<Unit>()
        val client = object : YtDlpClient {
            override suspend fun installedVersion(): String = "test"
            override suspend fun fetchInfo(link: String, preset: YtDlpPreset) =
                YtDlpMediaInfo(link, 10.0, 1024L)

            override suspend fun download(
                request: YtDlpDownloadRequest,
                onProgress: suspend (YtDlpProgress) -> Unit,
            ): File {
                startGate.await()
                val out = File(request.outputDirectory, "${request.baseName}.mp4")
                out.writeBytes(ByteArray(128))
                return out
            }
        }
        val (manager, _, tempRoot) = createHarness(client, maxConcurrent = 2)
        try {
            val outDir = File(tempRoot, "out").apply { mkdirs() }
            val item = YtDlpDownloadItem(
                id = 99L,
                folder = outDir.path,
                name = "concurrent-resume.mp4",
                link = "https://www.youtube.com/watch?v=testVideo099",
                contentLength = 128L,
            )
            // Insert directly into DB without creating job yet, then resume concurrently
            manager.dlListDb.add(item)
            (1..8).map {
                async { manager.resume(99L) }
            }.awaitAll()

            assertEquals(1, manager.downloadJobs.count { it.id == 99L }, "Only one job may exist per download ID")
            startGate.complete(Unit)
            withTimeout(5_000) {
                while (manager.dlListDb.getById(99L)?.status != DownloadStatus.Completed) {
                    kotlinx.coroutines.delay(25)
                }
            }
        } finally {
            manager.scope.cancel()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun processYtDlpClientResolvesProxyOrderCredentialsAndDirectIsolation() {
        val directClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.Direct
                }
            }
        )
        val directCandidates = directClient.resolveProxyCandidates("https://www.pornhub.com/view_video.php?viewkey=abc")
        assertEquals(listOf(ProcessYtDlpClient.ProxyCandidate.Direct), directCandidates)
        val directEnv = mutableMapOf("HTTP_PROXY" to "http://inherited:8080", "https_proxy" to "http://inherited:8080")
        directClient.applyProxyEnvironment(directEnv, directCandidates.first())
        assertTrue(directEnv.isEmpty(), "Inherited proxy env vars must be cleared for Direct")
        val directArgs = mutableListOf<String>()
        with(directClient) { directArgs.appendProxyCliArg(directCandidates.first()) }
        assertEquals(listOf("--proxy", ""), directArgs)

        // Authenticated manual proxy must NOT appear in CLI argv; must be passed via process environment
        val authHttpClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.ManualProxy(
                        Proxy(ProxyType.HTTP, "127.0.0.1", 7890, "user name", "p@ss")
                    )
                }
            }
        )
        val authCandidates = authHttpClient.resolveProxyCandidates("https://www.pornhub.com/view_video.php?viewkey=abc")
        assertEquals(
            listOf(ProcessYtDlpClient.ProxyCandidate.ProxyUrl("http://user%20name:p%40ss@127.0.0.1:7890", hasCredentials = true)),
            authCandidates,
        )
        val authArgs = mutableListOf<String>()
        with(authHttpClient) { authArgs.appendProxyCliArg(authCandidates.first()) }
        assertTrue(authArgs.isEmpty(), "Authenticated proxy credentials must not be exposed in CLI argv")
        val authEnv = mutableMapOf<String, String>()
        authHttpClient.applyProxyEnvironment(authEnv, authCandidates.first())
        assertEquals("http://user%20name:p%40ss@127.0.0.1:7890", authEnv["ALL_PROXY"])

        // System/PAC selector must preserve DIRECT and ordered fallback proxies
        val orderedSelector = object : ProxySelector() {
            override fun select(uri: URI): MutableList<java.net.Proxy> = mutableListOf(
                java.net.Proxy.NO_PROXY,
                java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", 8080)),
                java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("127.0.0.1", 10808)),
            )

            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) = Unit
        }
        val systemClient = ProcessYtDlpClient(
            proxyStrategyProvider = {
                object : ProxyStrategyProvider {
                    override fun getProxyStrategyFor(url: String) = ProxyStrategy.UseSystem
                }
            },
            systemProxySelectorProvider = {
                object : SystemProxySelectorProvider {
                    override fun getSystemProxySelector(): ProxySelector = orderedSelector
                }
            },
        )
        assertEquals(
            listOf(
                ProcessYtDlpClient.ProxyCandidate.Direct,
                ProcessYtDlpClient.ProxyCandidate.ProxyUrl("http://127.0.0.1:8080", hasCredentials = false),
                ProcessYtDlpClient.ProxyCandidate.ProxyUrl("socks5://127.0.0.1:10808", hasCredentials = false),
            ),
            systemClient.resolveProxyCandidates("https://www.pornhub.com/view_video.php?viewkey=abc"),
        )
    }
}
