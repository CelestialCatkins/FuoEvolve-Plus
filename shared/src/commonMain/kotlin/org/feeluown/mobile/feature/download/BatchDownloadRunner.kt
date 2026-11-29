package org.feeluown.mobile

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
import kotlinx.coroutines.withTimeoutOrNull

enum class BatchDownloadMode {
    /** FR-8: no playlist sub-folder, songs go straight into the configured download root. */
    Custom,

    /** FR-7: root + playlist/chart sub-folder, skips already downloaded songs. */
    Full,
}

enum class BatchDownloadItemStatus {
    Pending,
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
) {
    val totalCount: Int get() = items.size
    val finishedCount: Int get() = items.count { it.isTerminal }
    val failedItems: List<BatchDownloadItemState> get() = items.filter { it.status == BatchDownloadItemStatus.Failed }
    val hasWork: Boolean get() = items.isNotEmpty()
}

/** Repository capability required by the batch download runner (FR-9). */
interface BatchDownloadQueuePort {
    val states: StateFlow<Map<String, DownloadState>>

    suspend fun enqueue(track: MusicTrack, payload: PlaybackPayload, folder: String?): Unit

    /** FR-7 同名目录冲突: true when the target sub-folder already holds files. */
    suspend fun downloadFolderExists(folder: String): Boolean = false
}

/**
 * Dispatches a batch download with bounded concurrency, exponential backoff retries (FR-9),
 * cancellation that stops dispatching new tasks and a final summary with per-track failure reasons.
 */
class BatchDownloadRunner(
    private val port: BatchDownloadQueuePort,
    private val scope: CoroutineScope,
    private val resolvePayload: suspend (MusicTrack) -> PlaybackPayload,
    private val concurrency: () -> Int = { 2 },
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryBaseDelayMillis: Long = DEFAULT_RETRY_BASE_DELAY_MS,
) {
    private val mutableState = MutableStateFlow(BatchDownloadRunState())
    val state: StateFlow<BatchDownloadRunState> = mutableState.asStateFlow()

    private var job: Job? = null
    private var cancelled = false
    private var lastTracks: List<MusicTrack> = emptyList()
    private var lastFolder: String? = null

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
            runCatching { dispatch(tracks, folderLabel) }
                .onFailure { failure ->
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
        val items = mutableState.value.items.map { item ->
            if (item.isTerminal) item else item.copy(status = BatchDownloadItemStatus.Cancelled)
        }
        mutableState.value = mutableState.value.copy(running = false, cancelled = true, items = items)
        publishSummary(note = "批量下载已取消：未开始的歌曲已标记为已取消")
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
        val workers = concurrency().coerceIn(1, 5).coerceAtMost(tracks.size.coerceAtLeast(1))
        repeat(workers) {
            launch {
                for (index in queue) {
                    if (cancelled) {
                        updateItem(index) { it.copy(status = BatchDownloadItemStatus.Cancelled) }
                        continue
                    }
                    val item = mutableState.value.items.getOrNull(index) ?: continue
                    if (item.status != BatchDownloadItemStatus.Pending) continue
                    downloadOne(index, tracks[index], folderLabel)
                }
            }
        }
    }

    private suspend fun downloadOne(index: Int, track: MusicTrack, folderLabel: String?) {
        updateItem(index) { it.copy(status = BatchDownloadItemStatus.Downloading) }
        var lastReason: String? = null
        var attempt = 0
        while (attempt < maxAttempts && !cancelled) {
            attempt += 1
            if (attempt > 1) {
                delay(retryBaseDelayMillis * (1L shl (attempt - 2)))
            }
            val payload = runCatching { resolvePayload(track) }
            if (payload.isFailure) {
                lastReason = payload.exceptionOrNull()?.message ?: "解析播放地址失败"
                updateItem(index) { it.copy(attempts = attempt, failureReason = lastReason) }
                continue
            }
            val enqueued = runCatching { port.enqueue(track, payload.getOrThrow(), folderLabel) }
            if (enqueued.isFailure) {
                lastReason = enqueued.exceptionOrNull()?.message ?: "派发下载任务失败"
                updateItem(index) { it.copy(attempts = attempt, failureReason = lastReason) }
                continue
            }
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

                is DownloadState.Failed -> lastReason = terminal.message
                else -> lastReason = "下载超时或被中断"
            }
            updateItem(index) { it.copy(attempts = attempt, failureReason = lastReason) }
        }
        updateItem(index) {
            it.copy(
                status = if (cancelled) BatchDownloadItemStatus.Cancelled else BatchDownloadItemStatus.Failed,
                failureReason = lastReason ?: "下载失败",
            )
        }
    }

    private suspend fun awaitTerminal(trackId: String): DownloadState? = withTimeoutOrNull(TRACK_TIMEOUT_MS) {
        port.states.first { states ->
            val current = states[trackId]
            current is DownloadState.Downloaded || current is DownloadState.Failed
        }[trackId]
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
        mutableState.value = current.copy(running = false, summary = summary)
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
        const val TRACK_TIMEOUT_MS = 10 * 60 * 1000L
    }
}
