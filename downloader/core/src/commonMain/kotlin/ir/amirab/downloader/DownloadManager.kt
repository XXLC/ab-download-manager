package ir.amirab.downloader

import arrow.core.Some
import ir.amirab.downloader.db.IDownloadListDb
import ir.amirab.downloader.db.IDownloadPartListDb
import ir.amirab.downloader.downloaditem.*
import ir.amirab.downloader.downloaditem.contexts.DuplicateRemoval
import ir.amirab.downloader.downloaditem.contexts.RemovedBy
import ir.amirab.downloader.downloaditem.DownloadJobStatus
import ir.amirab.downloader.downloaditem.DownloadStatus
import ir.amirab.downloader.downloaditem.contexts.ResumingInfo
import ir.amirab.downloader.utils.DuplicateFilterByPath
import ir.amirab.downloader.utils.EmptyFileCreator
import ir.amirab.downloader.utils.FileNameUtil
import ir.amirab.downloader.utils.OnDuplicateStrategy.*
import ir.amirab.util.FileNameValidator
import ir.amirab.util.PathValidator
import ir.amirab.util.suspendGuardedEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ir.amirab.downloader.utils.speedlimiter.SpeedLimiter
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class DownloadManager(
    val dlListDb: IDownloadListDb,
    val partListDb: IDownloadPartListDb,
    val settings: DownloadSettings,
    val emptyFileCreator: EmptyFileCreator,
    private val downloaderRegistry: DownloaderRegistry,
    val downloadDataFolder: File
) : DownloadManagerMinimalControl {

    val scope = CoroutineScope(SupervisorJob())

    private val bootGuard = suspendGuardedEntry()
    suspend fun awaitBoot() {
        bootGuard.awaitDone()
    }

    //make ready to resume download
    suspend fun boot() {
        bootGuard.action {
            createJobForPendingDownloads()
        }
    }

    private val contextContainer = ContextProvider()

    private suspend fun createJobForPendingDownloads() {
        dlListDb.getAll().filter {
            it.status != DownloadStatus.Completed
        }.forEach {
            createJob(it).boot()
        }
    }

    @Volatile
    var downloadJobs = listOf<DownloadJob>()
        private set

    private val dbAddSync = Mutex()

    suspend fun addDownload(
        props: NewDownloadItemProps
    ): Long {
        val newItem = props.downloadItem
        val onDuplicateStrategy = props.onDuplicateStrategy
        val context = props.context
        val extraConfig = props.extraConfig
        newItem.validateItem()
        require(PathValidator.isValidPath(newItem.folder)) { "folder of new download is not valid: ${newItem.folder}" }
        require(PathValidator.canWriteToThisPath(newItem.folder)) { "can't write to this new download's folder: ${newItem.folder}" }
        require(FileNameValidator.isValidFileName(newItem.name)) { "name of new download is not valid: ${newItem.name}" }
//        thisLogger().info("adding download")
        val job = dbAddSync.withLock {
            val allDownloads = dlListDb.getAll()
            val duplicateFinder = DuplicateFilterByPath(File(newItem.folder, newItem.name))
            val foundItems = allDownloads.filter(duplicateFinder::isDuplicate)
            var removedItems = emptyList<IDownloadItem>()
            if (foundItems.isNotEmpty()) {
                when (onDuplicateStrategy) {
                    AddNumbered -> {
                        //we do nothing here instead we increment file name after all if necessary
                    }

                    OverrideDownload -> {
                        foundItems.forEach {
                            deleteDownload(it.id, { true }, RemovedBy(DuplicateRemoval))
                        }
                        removedItems = foundItems
                    }

                    Abort -> {
                        error("Aborting add download that already exists")
                    }
                }
            }

            val name = FileNameUtil.numberedIfExists(
                File(newItem.folder, newItem.name)
            ).first { candidateNewFile ->
                val withSameDestination = allDownloads
                    .filter { it !in removedItems }
                    .find {
                        it.name == candidateNewFile.name && it.folder == candidateNewFile.parent
                    }
                withSameDestination == null
            }.name

            val id = dlListDb.getLastId() + 1
            val dateAdded = newItem.dateAdded
                .takeIf { it != 0L }
                ?: System.currentTimeMillis()

            val downloadItem = newItem.copy(
                id = Some(id),
                name = Some(name),
                dateAdded = Some(dateAdded),
                startTime = Some(null),
                completeTime = Some(null),
                status = Some(DownloadStatus.Added)
            )
            dlListDb.add(downloadItem)
            createJob(downloadItem)
                .apply { boot() }
                .apply {
                    extraConfig?.let {
                        extraConfigsReceived(it)
                    }
                }
        }
        contextContainer.setContext(job.id, context)
        onDownloadAdded(job.downloadItem)
//        thisLogger().info("this download added $downloadItem")
//        println("download created ${job.id}")
        return job.id
    }

    private val jobModificationLock = Any()

    private fun getJobsSnapshot(): List<DownloadJob> = synchronized(jobModificationLock) {
        downloadJobs
    }

    private fun getOrCreateJob(downloadItem: IDownloadItem): Pair<DownloadJob, Boolean> {
        synchronized(jobModificationLock) {
            downloadJobs.find { it.id == downloadItem.id }?.let { return it to false }
            val job = downloaderRegistry.createJob(
                downloadItem,
                this,
            )
            downloadJobs = downloadJobs + job
            return job to true
        }
    }

    private fun createJob(downloadItem: IDownloadItem): DownloadJob {
        return getOrCreateJob(downloadItem).first
    }

    suspend fun deleteDownload(
        id: Long,
        alsoRemoveFile: (IDownloadItem) -> Boolean,
        context: DownloadItemContext = EmptyContext,
    ) {
        kotlin.runCatching { pause(id) }
        val itemToDelete = dlListDb.getById(id) ?: return
        val (job, created) = getOrCreateJob(itemToDelete)
        if (created) {
            job.boot()
        }
        // at this point: job will be created (and booted) if it was not created before
        contextContainer.updateContext(id) { it + context }
        job.downloadRemoved(
            removeOutputFile = if (itemToDelete.status == DownloadStatus.Completed) {
                alsoRemoveFile(itemToDelete)
            } else {
                // always remove file if download is not finished!
                true
            },
        )
        deleteJob(job.id)
        dlListDb.remove(itemToDelete)
        partListDb.removeParts(id)
        listOfJobsEvents.tryEmit(
            DownloadManagerEvents.OnJobRemoved(itemToDelete, contextContainer.getContext(id))
        )
        contextContainer.removeContext(id)
    }

    private fun deleteJob(
        id: Long,
    ) {
        val jobToDelete = synchronized(jobModificationLock) {
            val found = downloadJobs.find { it.id == id }
            if (found != null) {
                downloadJobs = downloadJobs.minusElement(found)
            }
            found
        }
        jobToDelete?.close()
    }

    suspend fun pause(id: Long, context: DownloadItemContext = EmptyContext) {
        val job = getDownloadJob(id) ?: return
        contextContainer.updateContext(id) { it + context }
        job.pause()
    }

    suspend fun resume(id: Long, context: DownloadItemContext = EmptyContext) {
        val job = getDownloadJob(id) ?: dlListDb.getById(id)?.let { getOrCreateJob(it).first }
        job?.let {
            contextContainer.updateContext(id) { it + context }
            it.resume()
        }
    }

    suspend fun reset(id: Long, context: DownloadItemContext = EmptyContext) {
        val job = getDownloadJob(id) ?: dlListDb.getById(id)?.let { getOrCreateJob(it).first }
        job?.let {
            contextContainer.updateContext(id) { it + context }
            it.reset()
        }
    }

    private fun getDownloadJob(id: Long): DownloadJob? {
        return synchronized(jobModificationLock) {
            downloadJobs.find { it.id == id }
        }
    }

    suspend fun getDownloadList(): List<IDownloadItem> {
        return dlListDb.getAll()
    }

    fun onDownloadResuming(downloadItem: IDownloadItem, resumeInfo: ResumingInfo) {
        contextContainer.updateContext(downloadItem.id) { it + resumeInfo }
        listOfJobsEvents.tryEmit(
            DownloadManagerEvents.OnJobStarting(
                downloadItem,
                contextContainer.getContext(downloadItem.id)
            )
        )
    }

    fun onDownloadResumed(downloadItem: IDownloadItem) {
        listOfJobsEvents.tryEmit(
            DownloadManagerEvents.OnJobStarted(
                downloadItem,
                contextContainer.getContext(downloadItem.id)
            )
        )
    }

    fun onDownloadAdded(downloadItem: IDownloadItem) {
        listOfJobsEvents.tryEmit(
            DownloadManagerEvents.OnJobAdded(
                downloadItem,
                contextContainer.getContext(downloadItem.id)
            )
        )
    }

    fun onDownloadCanceled(downloadItem: IDownloadItem, throwable: Throwable) {
        listOfJobsEvents.tryEmit(
            DownloadManagerEvents.OnJobCanceled(
                downloadItem,
                contextContainer.getContext(downloadItem.id),
                throwable,
            )
        )
    }

    fun onDownloadFinished(downloadItem: IDownloadItem) {
        scope.launch {
            listOfJobsEvents.tryEmit(
                DownloadManagerEvents.OnJobCompleted(
                    downloadItem,
                    contextContainer.getContext(downloadItem.id)
                )
            )
            deleteJob(downloadItem.id)
        }
    }

    fun onDownloadItemChange(downloadItem: IDownloadItem) {
        scope.launch {
            listOfJobsEvents.tryEmit(
                DownloadManagerEvents.OnJobChanged(
                    downloadItem,
                    contextContainer.getContext(downloadItem.id)
                )
            )
        }
    }

    override suspend fun startJob(id: Long, context: DownloadItemContext) {
        resume(id, context)
    }

    override suspend fun stopJob(id: Long, context: DownloadItemContext) {
        pause(id, context)
    }

    override fun canActivateJob(id: Long): Boolean {
        val job = getDownloadJob(id)
        val status = job?.status?.value
        return status is DownloadJobStatus.CanBeResumed
    }

    suspend fun stopAll(
        context: DownloadItemContext = EmptyContext,
    ) {
        getJobsSnapshot().filter {
            it.status.value is DownloadJobStatus.IsActive
        }.map {
            scope.async {
                pause(it.id, context)
            }
        }.awaitAll()
    }

    fun getActiveCount(): Int {
        return getJobsSnapshot().count {
            it.status.value is DownloadJobStatus.IsActive
        }
    }

    fun calculateOutputFile(downloadItem: IDownloadItem): File {
        return File(downloadItem.folder, downloadItem.name)
    }

    fun getJobStatusOf(id: Long): DownloadJobStatus? {
        return getDownloadJob(id)?.status?.value
    }

    override val listOfJobsEvents: MutableSharedFlow<DownloadManagerEvents> =
        MutableSharedFlow(extraBufferCapacity = 64)

    //global speed limiter
    internal val speedLimiter = SpeedLimiter()
    fun limitGlobalSpeed(bytePerSecond: Long) {
        speedLimiter.bytesPerSecond(bytePerSecond)
    }

    fun reloadSetting() {
        for (downloadJob in getJobsSnapshot()) {
            downloadJob.reloadSettings()
        }
    }

    suspend fun updateDownloadItem(
        id: Long,
        downloadJobExtraConfig: DownloadJobExtraConfig?,
        updater: (IDownloadItem) -> Unit,
    ) {
        val existing = getDownloadJob(id)
        val (job, wasCreated) = if (existing != null) {
            existing to false
        } else {
            val item = dlListDb.getById(id) ?: return
            getOrCreateJob(item)
        }
        val updated = job.changeConfig(updater, downloadJobExtraConfig)
        if (wasCreated && updated.status == DownloadStatus.Completed) {
            deleteJob(job.id)
        }
        onDownloadItemChange(updated)
    }

}

private class ContextProvider {
    val contexts = ConcurrentHashMap<Long, DownloadItemContext>()
    fun getContext(id: Long): DownloadItemContext {
        return contexts[id] ?: EmptyContext
    }

    fun setContext(id: Long, context: DownloadItemContext) {
        if (context == EmptyContext) {
            removeContext(id)
            return
        }
        contexts[id] = context
    }

    fun removeContext(id: Long) {
        contexts.remove(id)
    }

    fun updateContext(id: Long, block: (DownloadItemContext) -> DownloadItemContext) {
        contexts.compute(id) { _, existing ->
            val updated = block(existing ?: EmptyContext)
            updated.takeUnless { it == EmptyContext }
        }
    }
}
