package com.androidcomfy.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicBoolean

enum class JobStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class JobRecord(
    val id: String,
    val type: String,
    val status: JobStatus,
    val prompt: String,
    val width: Int,
    val height: Int,
    val createdAtMs: Long,
    val startedAtMs: Long? = null,
    val finishedAtMs: Long? = null,
    val outputFileName: String? = null,
    val outputUrl: String? = null,
    val mediaStoreUri: String? = null,
    val error: String? = null,
    val progress: GenerationProgress? = null,
)

data class ServerSnapshot(
    val serverRunning: Boolean = false,
    val port: Int = 8188,
    val modelLoaded: Boolean = false,
    val activeBackend: String? = null,
    val activeJobId: String? = null,
    val stage: String? = null,
    val samplePass: Int = 0,
    val completedSteps: Long = 0,
    val totalSteps: Long = 0,
    val queueDepth: Int = 0,
    val lastError: String? = null,
) {
    val isBusy: Boolean
        get() = activeJobId != null
}

data class CancelOutcome(
    val cancelled: Boolean,
    val jobId: String?,
    val detail: String,
)

@OptIn(ExperimentalCoroutinesApi::class)
class GenerationQueue(
    private val engine: SdEngine,
    private val imageStore: ImageStore,
    private val configProvider: () -> SdModelConfig,
    scope: CoroutineScope,
    workerDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1),
    private val onRenderStart: () -> Unit = {},
    private val onRenderFinish: () -> Unit = {},
) {
    private data class QueuedJob(
        val id: String,
        val type: String,
        val request: GenerationRequest,
        val outputFormat: OutputFormat,
        val flashAttnOverride: Boolean?,
        val nThreadsOverride: Int?,
        val deferred: CompletableDeferred<JobRecord>,
        val cancelledBeforeStart: AtomicBoolean = AtomicBoolean(false),
    )

    private val channel = Channel<QueuedJob>(Channel.UNLIMITED)
    private val jobs = ConcurrentHashMap<String, JobRecord>()
    private val queuedMap = ConcurrentHashMap<String, QueuedJob>()
    private val recentIds = ConcurrentLinkedDeque<String>()

    private val _snapshot = MutableStateFlow(ServerSnapshot())
    val snapshot: StateFlow<ServerSnapshot> = _snapshot.asStateFlow()

    init {
        scope.launch(workerDispatcher) {
            for (item in channel) {
                processJob(item)
            }
        }
    }

    fun enqueue(
        type: String,
        request: GenerationRequest,
        outputFormat: OutputFormat = OutputFormat.PNG,
        flashAttnOverride: Boolean? = null,
        nThreadsOverride: Int? = null,
    ): Pair<JobRecord, CompletableDeferred<JobRecord>> {
        validateGenerationRequest(request)
        if (nThreadsOverride != null) {
            require(nThreadsOverride > 0) { "n_threads must be > 0, got $nThreadsOverride" }
        }
        val id = UUID.randomUUID().toString().substring(0, 12)
        val now = System.currentTimeMillis()
        val record = JobRecord(
            id = id,
            type = type,
            status = JobStatus.PENDING,
            prompt = request.prompt,
            width = request.width,
            height = request.height,
            createdAtMs = now,
        )
        val deferred = CompletableDeferred<JobRecord>()
        val queued = QueuedJob(
            id = id,
            type = type,
            request = request,
            outputFormat = outputFormat,
            flashAttnOverride = flashAttnOverride,
            nThreadsOverride = nThreadsOverride,
            deferred = deferred,
        )
        jobs[id] = record
        queuedMap[id] = queued
        trackRecent(id)
        refreshSnapshot()
        channel.trySend(queued)
        return record to deferred
    }

    private suspend fun processJob(item: QueuedJob) {
        queuedMap.remove(item.id)
        if (item.cancelledBeforeStart.get()) {
            val cancelledRecord = (jobs[item.id] ?: return).copy(
                status = JobStatus.CANCELLED,
                finishedAtMs = System.currentTimeMillis(),
                error = "Cancelled while queued",
            )
            jobs[item.id] = cancelledRecord
            refreshSnapshot()
            item.deferred.complete(cancelledRecord)
            return
        }

        val startedAt = System.currentTimeMillis()
        val runningRecord = (jobs[item.id] ?: return).copy(
            status = JobStatus.RUNNING,
            startedAtMs = startedAt,
        )
        jobs[item.id] = runningRecord
        _snapshot.update {
            it.copy(
                activeJobId = item.id,
                stage = "loading",
                samplePass = 0,
                completedSteps = 0,
                totalSteps = 0,
                queueDepth = pendingCount(),
                lastError = null,
            )
        }

        onRenderStart()
        try {
            val effectiveConfig = configProvider().let { base ->
                var cfg = base
                item.flashAttnOverride?.let { fa -> cfg = cfg.copy(flashAttn = fa) }
                item.nThreadsOverride?.let { t -> cfg = cfg.copy(threads = t) }
                cfg
            }
            val image = engine.generate(effectiveConfig, item.request) { progress ->
                jobs.computeIfPresent(item.id) { _, cur -> cur.copy(progress = progress) }
                _snapshot.update {
                    it.copy(
                        modelLoaded = engine.isContextLoaded(),
                        activeBackend = engine.currentBackend(),
                        activeJobId = item.id,
                        stage = progress.stage,
                        samplePass = progress.samplePass,
                        completedSteps = progress.completed,
                        totalSteps = progress.total,
                        queueDepth = pendingCount(),
                    )
                }
            }
            val saved = imageStore.save(item.id, image, item.outputFormat)
            val completedRecord = (jobs[item.id] ?: runningRecord).copy(
                status = JobStatus.COMPLETED,
                finishedAtMs = System.currentTimeMillis(),
                outputFileName = saved.fileName,
                outputUrl = "/outputs/${saved.fileName}",
                mediaStoreUri = saved.mediaStoreUri,
            )
            jobs[item.id] = completedRecord
            _snapshot.update {
                it.copy(
                    modelLoaded = engine.isContextLoaded(),
                    activeBackend = engine.currentBackend(),
                    activeJobId = null,
                    stage = "idle",
                    samplePass = 0,
                    completedSteps = 0,
                    totalSteps = 0,
                    queueDepth = pendingCount(),
                )
            }
            item.deferred.complete(completedRecord)
        } catch (ce: java.util.concurrent.CancellationException) {
            currentCoroutineContext().ensureActive()
            val cancelledRecord = (jobs[item.id] ?: runningRecord).copy(
                status = JobStatus.CANCELLED,
                finishedAtMs = System.currentTimeMillis(),
                error = ce.message ?: "Cancelled",
            )
            jobs[item.id] = cancelledRecord
            _snapshot.update {
                it.copy(
                    modelLoaded = engine.isContextLoaded(),
                    activeBackend = engine.currentBackend(),
                    activeJobId = null,
                    stage = "idle",
                    samplePass = 0,
                    completedSteps = 0,
                    totalSteps = 0,
                    queueDepth = pendingCount(),
                )
            }
            item.deferred.complete(cancelledRecord)
        } catch (t: Throwable) {
            val msg = t.message ?: t::class.java.simpleName
            val failedRecord = (jobs[item.id] ?: runningRecord).copy(
                status = JobStatus.FAILED,
                finishedAtMs = System.currentTimeMillis(),
                error = msg,
            )
            jobs[item.id] = failedRecord
            _snapshot.update {
                it.copy(
                    modelLoaded = engine.isContextLoaded(),
                    activeBackend = engine.currentBackend(),
                    activeJobId = null,
                    stage = "idle",
                    samplePass = 0,
                    completedSteps = 0,
                    totalSteps = 0,
                    queueDepth = pendingCount(),
                    lastError = msg,
                )
            }
            item.deferred.complete(failedRecord)
        } finally {
            onRenderFinish()
        }
    }

    fun cancel(jobId: String?): CancelOutcome {
        if (!jobId.isNullOrBlank()) {
            val pending = queuedMap[jobId]
            if (pending != null && pending.cancelledBeforeStart.compareAndSet(false, true)) {
                jobs.computeIfPresent(jobId) { _, cur ->
                    if (cur.status == JobStatus.PENDING) {
                        cur.copy(status = JobStatus.CANCELLED, error = "Cancelled while queued")
                    } else {
                        cur
                    }
                }
                refreshSnapshot()
                return CancelOutcome(true, jobId, "Queued job cancelled")
            }
            val currentActive = _snapshot.value.activeJobId
            if (currentActive == jobId && engine.isGenerating) {
                engine.cancel()
                return CancelOutcome(true, jobId, "Cancellation requested for active job")
            }
            return CancelOutcome(false, jobId, "Job is not pending or running")
        }

        val currentActive = _snapshot.value.activeJobId
        if (currentActive != null && engine.isGenerating) {
            engine.cancel()
            return CancelOutcome(true, currentActive, "Cancellation requested for active job")
        }
        return CancelOutcome(false, null, "No active job to cancel")
    }

    fun unloadModels(): Boolean {
        val unloaded = engine.unloadModels()
        refreshSnapshot()
        return unloaded
    }

    fun setServerState(running: Boolean, port: Int) {
        _snapshot.update {
            it.copy(
                serverRunning = running,
                port = port,
                modelLoaded = engine.isContextLoaded(),
                activeBackend = engine.currentBackend(),
                queueDepth = pendingCount(),
            )
        }
    }

    fun getJob(id: String): JobRecord? = jobs[id]

    fun activeJob(): JobRecord? = _snapshot.value.activeJobId?.let { jobs[it] }

    fun listJobs(): List<JobRecord> = recentIds.mapNotNull { jobs[it] }

    fun pendingCount(): Int = jobs.values.count { it.status == JobStatus.PENDING }

    private fun refreshSnapshot() {
        _snapshot.update {
            it.copy(
                modelLoaded = engine.isContextLoaded(),
                activeBackend = engine.currentBackend(),
                queueDepth = pendingCount(),
            )
        }
    }

    private fun trackRecent(id: String) {
        recentIds.addFirst(id)
        while (recentIds.size > MAX_RECENT_JOBS) {
            val evicted = recentIds.pollLast() ?: break
            val rec = jobs[evicted]
            if (rec != null && rec.status != JobStatus.PENDING && rec.status != JobStatus.RUNNING) {
                jobs.remove(evicted)
            }
        }
    }

    private companion object {
        const val MAX_RECENT_JOBS = 64
    }
}
