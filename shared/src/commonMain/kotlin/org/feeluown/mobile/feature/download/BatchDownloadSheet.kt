package org.feeluown.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlin.math.abs

/**
 * Playlist/chart batch download entry (FR-1). Presents the two download modes, the "任意下载"
 * selection surface (swipe/interval/click, quantity trim, downloaded filter, reverse selection)
 * and the running job progress plus final summary (FR-9).
 */
@Composable
fun BatchDownloadDialog(
    playlistTitle: String,
    tracks: List<MusicTrack>,
    downloads: DownloadActionPort,
    onDismiss: () -> Unit,
) {
    val runState by downloads.batchDownloadState.collectAsState()
    val downloadedIds = downloads.downloadedTrackIds
    val rootLabel = downloads.downloadRootLabel
    var mode by remember(playlistTitle) { mutableStateOf<BatchDownloadMode?>(null) }
    var selection by remember(playlistTitle) {
        mutableStateOf(selectionOf(tracks, downloadedIds))
    }
    var quantityText by remember(playlistTitle) { mutableStateOf("10") }

    LaunchedEffect(tracks, downloadedIds) {
        selection = selection.withDownloaded(downloadedIds)
    }

    Dialog(
        onDismissRequest = { if (!runState.running) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("下载歌单", style = MaterialTheme.typography.titleMedium)
                        Text(
                            playlistTitle.ifBlank { "歌单" },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (runState.running) {
                        TextButton(onClick = { downloads.cancelBatchDownload() }) { Text("取消下载") }
                    } else {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                when {
                    runState.running || runState.summary != null -> BatchDownloadProgressSection(
                        state = runState,
                        onRetry = { downloads.retryFailedBatchDownload() },
                        onDismissSummary = {
                            downloads.dismissBatchDownloadSummary()
                            onDismiss()
                        },
                    )

                    mode == null -> BatchDownloadModePicker(
                        trackCount = tracks.size,
                        downloadedCount = selection.downloadedCount,
                        rootLabel = rootLabel,
                        playlistTitle = playlistTitle,
                        onPick = { picked ->
                            if (picked == BatchDownloadMode.Full) {
                                val folder = BatchDownloadNaming.sanitizeFolderName(playlistTitle)
                                downloads.startBatchDownload(
                                    tracks = tracks,
                                    mode = BatchDownloadMode.Full,
                                    folderLabel = folder,
                                    note = "全部下载：跳过已下载歌曲，同名目录复用",
                                )
                            } else {
                                mode = picked
                            }
                        },
                    )

                    else -> BatchDownloadSelectionSection(
                        selection = selection,
                        quantityText = quantityText,
                        onQuantityChange = { quantityText = it },
                        onSelectionChange = { selection = it },
                        onConfirm = {
                            val selected = selection.selectedTracks
                            if (selected.isNotEmpty()) {
                                downloads.startBatchDownload(
                                    tracks = selected,
                                    mode = BatchDownloadMode.Custom,
                                    folderLabel = null,
                                    note = null,
                                )
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun selectionOf(
    tracks: List<MusicTrack>,
    downloadedIds: Set<String>,
): BatchDownloadSelection<MusicTrack> = BatchDownloadSelection(
    candidates = tracks.map { track ->
        BatchDownloadCandidate(
            track = track,
            key = track.id,
            title = track.title.ifBlank { "未知歌曲" },
            subtitle = listOf(track.artists, track.album).filter { it.isNotBlank() }.joinToString(" · "),
            downloaded = track.id in downloadedIds,
        )
    },
)

@Composable
private fun BatchDownloadModePicker(
    trackCount: Int,
    downloadedCount: Int,
    rootLabel: String,
    playlistTitle: String,
    onPick: (BatchDownloadMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "共 $trackCount 首，其中 $downloadedCount 首已下载",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ModeCard(
            title = "任意下载",
            description = "手动挑选歌曲，直接保存到下载根目录 $rootLabel（不建歌单子目录）",
            onClick = { onPick(BatchDownloadMode.Custom) },
        )
        ModeCard(
            title = "全部下载",
            description = "下载全部歌曲到 $rootLabel/${BatchDownloadNaming.sanitizeFolderName(playlistTitle)}，自动跳过已下载",
            onClick = { onPick(BatchDownloadMode.Full) },
        )
    }
}

@Composable
private fun ModeCard(title: String, description: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Filled.Download, contentDescription = null)
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

@Composable
private fun BatchDownloadSelectionSection(
    selection: BatchDownloadSelection<MusicTrack>,
    quantityText: String,
    onQuantityChange: (String) -> Unit,
    onSelectionChange: (BatchDownloadSelection<MusicTrack>) -> Unit,
    onConfirm: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            selection.scopeHint,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(
                selected = selection.hideDownloaded,
                onClick = { onSelectionChange(selection.setHideDownloaded(!selection.hideDownloaded)) },
                label = { Text("隐藏已下载") },
            )
            FilterChip(
                selected = false,
                onClick = { onSelectionChange(selection.invertSelection()) },
                label = { Text("反向选择") },
            )
            FilterChip(
                selected = false,
                onClick = { onSelectionChange(selection.clearSelection()) },
                label = { Text("清空") },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = quantityText,
                onValueChange = { onQuantityChange(it.filter(Char::isDigit).take(4)) },
                singleLine = true,
                label = { Text("数量 N") },
                modifier = Modifier.width(120.dp),
            )
            OutlinedButton(
                onClick = {
                    val n = quantityText.toIntOrNull() ?: 0
                    onSelectionChange(selection.selectFirst(n))
                },
            ) { Text("前 N 首") }
            OutlinedButton(
                onClick = {
                    val n = quantityText.toIntOrNull() ?: 0
                    onSelectionChange(selection.selectLast(n))
                },
            ) { Text("后 N 首") }
        }
        selection.notice?.let { notice ->
            Text(
                notice,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            "滑动歌曲可选中并建立区间锚点，再滑动另一首即选中闭区间；单击切换单曲选中",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val visible = selection.visibleCandidates
        if (visible.isEmpty()) {
            Text(
                "当前没有可下载的歌曲（可能已全部下载）",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 16.dp),
            )
        } else {
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 380.dp)) {
                items(visible, key = { it.key }) { candidate ->
                    BatchSelectionRow(
                        candidate = candidate,
                        selected = selection.isSelected(candidate.key),
                        anchor = selection.isAnchor(candidate.key),
                        onSwipe = { onSelectionChange(selection.swipe(candidate.key)) },
                        onClick = { onSelectionChange(selection.click(candidate.key)) },
                    )
                    HorizontalDivider()
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "已选 ${selection.selectedCount} 首",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onConfirm, enabled = selection.selectedCount > 0) {
                Text("开始下载")
            }
        }
    }
}

@Composable
private fun BatchSelectionRow(
    candidate: BatchDownloadCandidate<MusicTrack>,
    selected: Boolean,
    anchor: Boolean,
    onSwipe: () -> Unit,
    onClick: () -> Unit,
) {
    var reward by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .pointerInput(candidate.key) {
                var total = 0f
                detectHorizontalDragGestures(
                    onHorizontalDrag = { _, delta -> total += delta },
                    onDragEnd = {
                        if (abs(total) > 60f) {
                            reward = !reward
                            onSwipe()
                        }
                        total = 0f
                    },
                    onDragCancel = { total = 0f },
                )
            }
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.size(22.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (selected) {
                    Icon(
                        Icons.Filled.Check,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                candidate.title,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                candidate.subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (anchor) {
            Text(
                "锚点",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (candidate.downloaded) {
            Text(
                "已下载",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun BatchDownloadProgressSection(
    state: BatchDownloadRunState,
    onRetry: () -> Unit,
    onDismissSummary: () -> Unit,
) {
    val summary = state.summary
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state.running) {
            Text(
                "正在下载 ${state.finishedCount}/${state.totalCount}",
                style = MaterialTheme.typography.titleSmall,
            )
            LinearProgressIndicator(
                progress = {
                    if (state.totalCount == 0) 0f else state.finishedCount.toFloat() / state.totalCount
                },
                modifier = Modifier.fillMaxWidth(),
            )
            state.folderLabel?.let {
                Text(
                    "目标目录：$it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            state.note?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (summary != null) {
            Text("下载摘要", style = MaterialTheme.typography.titleSmall)
            Text(
                "成功 ${summary.succeeded} 首 / 跳过已下载 ${summary.skipped} 首 / 失败 ${summary.failed} 首" +
                    if (summary.cancelled > 0) " / 已取消 ${summary.cancelled} 首" else "",
                style = MaterialTheme.typography.bodySmall,
            )
            summary.folderLabel?.let {
                Text(
                    "目标目录：$it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            summary.note?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        val failures = state.failedItems
        if (failures.isNotEmpty()) {
            Text("失败列表", style = MaterialTheme.typography.labelMedium)
            LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)) {
                items(failures, key = { it.key }) { item ->
                    Text(
                        "${item.title} · ${item.failureReason ?: "下载失败"}（重试 ${item.attempts} 次）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (failures.isNotEmpty() && !state.running) {
                TextButton(onClick = onRetry) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("重试失败项")
                }
            }
            if (!state.running) {
                TextButton(onClick = onDismissSummary) { Text("完成") }
            }
        }
    }
}

/** Small dialog shown when a batch job needs attention but the sheet is closed. */
@Composable
fun BatchDownloadSummaryAlert(state: BatchDownloadRunState, onDismiss: () -> Unit) {
    val summary = state.summary ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量下载完成") },
        text = {
            Text(
                "成功 ${summary.succeeded} 首 / 跳过已下载 ${summary.skipped} 首 / 失败 ${summary.failed} 首" +
                    if (summary.cancelled > 0) " / 已取消 ${summary.cancelled} 首" else "",
            )
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("知道了") } },
    )
}
