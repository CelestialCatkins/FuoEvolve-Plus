package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

enum class BatchDownloadMode {
    /** FR-8: no playlist sub-folder, songs go straight into the configured download root. */
    Custom,

    /** FR-7: root + playlist/chart sub-folder, skips already downloaded songs. */
    Full,
}

enum class BatchDownloadItemStatus {
    Pending,

    /** Song already handed to the download queue, waiting for its turn (enqueue-first). */
    Queued,
    Downloading,
    Completed,
    Skipped,
    Failed,
    Cancelled,
}

data class BatchDownloadItemState(
    val key: String,
    val title: String,
    val status: BatchDownloadItemStatus = BatchDownloadItemStatus.Pending,
    val attempts: Int = 0,
    val failureReason: String? = null,
) {
    val isTerminal: Boolean
        get() = status in setOf(
            BatchDownloadItemStatus.Completed,
            BatchDownloadItemStatus.Skipped,
            BatchDownloadItemStatus.Failed,
            BatchDownloadItemStatus.Cancelled,
        )
}

data class BatchDownloadSummary(
    val total: Int = 0,
    val succeeded: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    val folderLabel: String? = null,
    val note: String? = null,
)

data class BatchDownloadRunState(
    val running: Boolean = false,
    val mode: BatchDownloadMode? = null,
    val folderLabel: String? = null,
    val items: List<BatchDownloadItemState> = emptyList(),
    val summary: BatchDownloadSummary? = null,
    val note: String? = null,
    val cancelled: Boolean = false,
    /** True while the runner backs off because the provider throttled us. */
    val throttled: Boolean = false,
) {
    val totalCount: Int get() = items.size
    val finishedCount: Int get() = items.count { it.isTerminal }
    val queuedCount: Int get() = items.count { it.status == BatchDownloadItemStatus.Queued }
    val failedItems: List<BatchDownloadItemState> get() = items.filter { it.status == BatchDownloadItemStatus.Failed }
    val hasWork: Boolean get() = items.isNotEmpty()
}

/**
 * Download-queue capability required by the batch runner.
 *
 * The runner only *enqueues*: the queue resolves the playback URL itself when the song reaches the
 * front, which keeps a whole playlist from firing hundreds of resolve requests at once.
 */
interface BatchDownloadQueuePort {
    val states: StateFlow<Map<String, DownloadState>>

    /** Puts the song into the download queue (no playback URL resolution yet). */
    suspend fun enqueueQueued(track: MusicTrack, folder: String?)

    /** FR-7 同名目录冲突: true when the target sub-folder already holds files. */
    suspend fun downloadFolderExists(folder: String): Boolean = false
}

/**
 * Enqueue-first playlist batch download.
 *
 * Every song is first put into the download queue and only then downloaded by the queue workers, so
 * payload resolution is paced by the queue instead of being fired for the whole playlist upfront.
 * On top of that a light pacing gate and a provider-throttle circuit breaker keep the app out of the
 * `code=405 操作频繁` window that used to fail most of a large playlist.
 */
class BatchDownloadRunner(
    private val port: BatchDownloadQueuePort,
    private val scope: CoroutineScope,
    private val concurrency: () -> Int = { 1 },
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryBaseDelayMillis: Long = DEFAULT_RETRY_BASE_DELAY_MS,
    /** Minimum spacing between two queue insertions, so the queue never starts them all at once. */
    private val enqueueIntervalMillis: Long = DEFAULT_ENQUEUE_INTERVAL_MS,
    private val maxThrottleWaits: Int = DEFAULT_MAX_THROTTLE_WAITS,
) {
    private val mutableState = MutableStateFlow(BatchDownloadRunState())
    val state: StateFlow<BatchDownloadRunState> = mutableState.asStateFlow()

    private var job: Job? = null
    private var cancelled = false
    private var lastTracks: List<MusicTrack> = emptyList()
    private var lastFolder: String? = null

    private val enqueueGate = Mutex()
    private val clock: TimeSource = TimeSource.Monotonic
    private var lastEnqueueAt: TimeMark? = null
    private var cooldownStartedAt: TimeMark? = null
    private var cooldownDuration: Duration = Duration.ZERO
    private var throttleStreak = 0

    fun start(
        tracks: List<MusicTrack>,
        mode: BatchDownloadMode,
        folderLabel: String?,
        note: String? = null,
        skipDownloaded: Boolean = true,
        alreadyDownloadedKeys: Set<String> = emptySet(),
    ) {
        if (mutableState.value.running) return
        if (tracks.isEmpty()) return
        cancelled = false
        throttleStreak = 0
        cooldownStartedAt = null
        cooldownDuration = Duration.ZERO
        lastEnqueueAt = null
        lastTracks = tracks
        lastFolder = folderLabel
        val items = tracks.map { track ->
            val skip = skipDownloaded && track.id in alreadyDownloadedKeys
            BatchDownloadItemState(
                key = track.id,
                title = track.title.ifBlank { "未知歌曲" },
                status = if (skip) BatchDownloadItemStatus.Skipped else BatchDownloadItemStatus.Pending,
            )
        }
        mutableState.value = BatchDownloadRunState(
            running = true,
            mode = mode,
            folderLabel = folderLabel,
            items = items,
            note = note,
        )
        job = scope.launch {
            try {
                dispatch(tracks, folderLabel)
            } catch (cancellation: CancellationException) {
                // User cancellation is a normal outcome, never a per-song failure.
                markRemainingCancelled()
                publishSummary(note = CANCELLED_NOTE)
                throw cancellation
            } catch (failure: Throwable) {
                mutableState.value = mutableState.value.copy(
                    running = false,
                    items = mutableState.value.items.map { item ->
                        if (item.isTerminal) item else item.copy(
                            status = BatchDownloadItemStatus.Failed,
                            failureReason = failure.message ?: failure::class.simpleName ?: "批量下载中断",
                        )
                    },
                )
                publishSummary()
            }
        }
    }

    /** Stops dispatching new tasks; already completed work is preserved (FR-9). */
    fun cancel() {
        if (!mutableState.value.running) return
        cancelled = true
        job?.cancel()
        job = null
        markRemainingCancelled()
        publishSummary(note = CANCELLED_NOTE)
    }

    /** Re-dispatches only the failed songs (FR-9 部分成功重试). */
    fun retryFailed() {
        if (mutableState.value.running) return
        val failedKeys = mutableState.value.failedItems.mapTo(mutableSetOf()) { it.key }
        val tracks = lastTracks.filter { it.id in failedKeys }
        if (tracks.isEmpty()) return
        val mode = mutableState.value.mode ?: BatchDownloadMode.Full
        start(
            tracks = tracks,
            mode = mode,
            folderLabel = lastFolder,
            note = "正在重试 ${tracks.size} 首失败歌曲",
            skipDownloaded = false,
        )
    }

    fun dismissSummary() {
        if (mutableState.value.running) return
        mutableState.value = mutableState.value.copy(summary = null)
    }

    private suspend fun dispatch(tracks: List<MusicTrack>, folderLabel: String?) = coroutineScope {
        val queue = Channel<Int>(Channel.UNLIMITED)
        tracks.indices.forEach { queue.trySend(it) }
        queue.close()
        val workers = concurrency().coerceIn(1, 3).coerceAtMost(tracks.size.coerceAtLeast(1))
        repeat(workers) {
            launch {
                for (index in queue) {
                    if (cancelled) {
                        updateItem(index) { it.copy(status = BatchDownloadItemStatus.Cancelled) }
                        continue
                    }
                    val item = mutableState.value.items.getOrNull(index) ?: continue
                    if (item.status != BatchDownloadItemStatus.Pending) continue
                    processOne(index, tracks[index], folderLabel)
                }
            }
        }
    }

    private suspend fun processOne(index: Int, track: MusicTrack, folderLabel: String?) {
        var lastReason: String? = null
        var attempt = 0
        var throttleWaits = 0
        while (!cancelled && attempt < maxAttempts && throttleWaits <= maxThrottleWaits) {
            val enqueued = runCatching {
                awaitEnqueueSlot()
                port.enqueueQueued(track, folderLabel)
            }
            if (enqueued.isFailure) {
                val reason = enqueued.exceptionOrNull()
                if (reason is CancellationException) throw reason
                attempt += 1
                lastReason = reason?.message ?: "加入下载队列失败"
                updateItem(index) { it.copy(attempts = attempt, failureReason = lastReason) }
                if (attempt < maxAttempts) delay(backoffMillis(attempt))
                continue
            }
            updateItem(index) { it.copy(status = BatchDownloadItemStatus.Queued, attempts = attempt) }
            when (val terminal = awaitTerminal(track.id)) {
                is DownloadState.Downloaded -> {
                    updateItem(index) {
                        it.copy(
                            status = BatchDownloadItemStatus.Completed,
                            attempts = attempt,
                            failureReason = null,
                        )
                    }
                    return
                }

                is DownloadState.Failed -> {
                    val message = terminal.message.ifBlank { "下载失败" }
                    if (isThrottleMessage(message) && throttleWaits < maxThrottleWaits) {
                        throttleWaits += 1
                        val wait = registerThrottle()
                        lastReason = "上游限流：$message（已暂停 ${wait.inWholeSeconds} 秒后重新入队）"
                        updateItem(index) {
                            it.copy(status = BatchDownloadItemStatus.Pending, failureReason = lastReason)
                        }
                        continue
                    }
                    lastReason = message
                }

                else -> lastReason = "下载超时或被中断"
            }
            attempt += 1
            updateItem(index) {
                it.copy(status = BatchDownloadItemStatus.Pending, attempts = attempt, failureReason = lastReason)
            }
            if (attempt < maxAttempts) delay(backoffMillis(attempt))
        }
        updateItem(index) {
            it.copy(
                status = if (cancelled) BatchDownloadItemStatus.Cancelled else BatchDownloadItemStatus.Failed,
                failureReason = lastReason ?: "下载失败",
            )
        }
    }

    /** Spaces queue insertions and waits out any active throttle cooldown. */
    private suspend fun awaitEnqueueSlot() = enqueueGate.withLock {
        awaitCooldown()
        val sinceLast = lastEnqueueAt?.let { it.elapsedNow() }
        if (sinceLast != null && sinceLast < enqueueIntervalMillis.milliseconds) {
            delay((enqueueIntervalMillis.milliseconds - sinceLast).inWholeMilliseconds)
        }
        lastEnqueueAt = clock.markNow()
    }

    private suspend fun awaitCooldown() {
        while (true) {
            val start = cooldownStartedAt ?: return
            val remaining = cooldownDuration - start.elapsedNow()
            if (remaining <= Duration.ZERO) {
                cooldownStartedAt = null
                mutableState.value = mutableState.value.copy(throttled = false)
                return
            }
            delay(remaining.inWholeMilliseconds.coerceAtLeast(1))
        }
    }

    /** Registers an upstream throttle and returns how long the whole batch pauses for. */
    private suspend fun registerThrottle(): Duration {
        throttleStreak = (throttleStreak + 1).coerceAtMost(THROTTLE_BACKOFF_MILLIS.size)
        val backoff = THROTTLE_BACKOFF_MILLIS[throttleStreak - 1].milliseconds
        cooldownStartedAt = clock.markNow()
        cooldownDuration = backoff
        mutableState.value = mutableState.value.copy(
            throttled = true,
            note = "音乐平台提示请求过于频繁，已自动放缓下载节奏（等待 ${backoff.inWholeSeconds} 秒）",
        )
        return backoff
    }

    private fun backoffMillis(attempt: Int): Long =
        retryBaseDelayMillis * (1L shl (attempt - 1).coerceIn(0, 4))

    private suspend fun awaitTerminal(trackId: String): DownloadState? = withTimeoutOrNull(TRACK_TIMEOUT_MS) {
        port.states.first { states ->
            val current = states[trackId]
            current is DownloadState.Downloaded || current is DownloadState.Failed
        }[trackId]
    }

    private fun markRemainingCancelled() {
        mutableState.value = mutableState.value.copy(
            running = false,
            cancelled = true,
            throttled = false,
            items = mutableState.value.items.map { item ->
                if (item.isTerminal) item else item.copy(status = BatchDownloadItemStatus.Cancelled)
            },
        )
    }

    private fun updateItem(index: Int, transform: (BatchDownloadItemState) -> BatchDownloadItemState) {
        val current = mutableState.value
        val item = current.items.getOrNull(index) ?: return
        val next = transform(item)
        if (next == item) return
        mutableState.value = current.copy(
            items = current.items.toMutableList().also { it[index] = next },
        )
    }

    private fun publishSummary(note: String? = null) {
        val current = mutableState.value
        val summary = BatchDownloadSummary(
            total = current.items.size,
            succeeded = current.items.count { it.status == BatchDownloadItemStatus.Completed },
            skipped = current.items.count { it.status == BatchDownloadItemStatus.Skipped },
            failed = current.items.count { it.status == BatchDownloadItemStatus.Failed },
            cancelled = current.items.count { it.status == BatchDownloadItemStatus.Cancelled },
            folderLabel = current.folderLabel,
            note = note ?: current.note,
        )
        mutableState.value = current.copy(running = false, throttled = false, summary = summary)
    }

    private fun finishRun() {
        if (mutableState.value.running) publishSummary()
    }

    init {
        // Finishing is driven by the dispatch coroutine; this keeps summaries accurate for
        // callers that poll [state] instead of collecting it.
        scope.launch {
            state.collect { current ->
                if (current.running && current.hasWork && current.finishedCount == current.totalCount) {
                    finishRun()
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val DEFAULT_RETRY_BASE_DELAY_MS = 900L

        /** ~1.2s between queue insertions keeps providers out of their burst-throttle window. */
        const val DEFAULT_ENQUEUE_INTERVAL_MS = 1200L
        const val DEFAULT_MAX_THROTTLE_WAITS = 5

        const val CANCELLED_NOTE = "批量下载已取消：已完成的下载保留，未开始的歌曲标记为已取消"

        /** Growing cooldown applied to the whole batch once the provider throttles us. */
        val THROTTLE_BACKOFF_MILLIS = longArrayOf(15_000L, 30_000L, 60_000L, 120_000L)

        const val TRACK_TIMEOUT_MS = 10 * 60 * 1000L

        val THROTTLE_HINTS = listOf(
            "操作频繁",
            "请求过于频繁",
            "频繁",
            "code=405",
            "code=-460",
            "too many requests",
            "rate limit",
            "429",
            "throttl",
        )

        fun isThrottleMessage(message: String): Boolean {
            val normalized = message.lowercase()
            return THROTTLE_HINTS.any { normalized.contains(it.lowercase()) }
        }
    }
}
