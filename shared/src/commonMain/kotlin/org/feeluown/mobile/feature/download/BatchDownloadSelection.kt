package org.feeluown.mobile

/**
 * Pure, immutable selection state machine behind the playlist/chart "任意下载" flow.
 *
 * The state machine implements the interaction contract documented in the batch-download
 * requirements:
 *
 * - swipe (state 1): select a song and promote it to the interval anchor;
 * - swipe with an existing anchor (state 2): select the closed interval between anchor and target;
 * - click while an anchor exists (state 3): never extend an interval, keep the anchor song selected
 *   but drop its anchor identity;
 * - click on a selected song: deselect only that song (interval neighbours stay selected).
 *
 * Quantity trimming, reverse selection and the downloaded filter all operate on the currently
 * visible (filtered) candidate list, which is exposed as [visibleCandidates].
 */
data class BatchDownloadCandidate<T>(
    val track: T,
    val key: String,
    val title: String,
    val subtitle: String,
    val downloaded: Boolean = false,
)

data class BatchDownloadSelection<T>(
    val candidates: List<BatchDownloadCandidate<T>> = emptyList(),
    val hideDownloaded: Boolean = false,
    val selectedKeys: Set<String> = emptySet(),
    val anchorKey: String? = null,
    val notice: String? = null,
) {
    /** Current visible & selectable set: the full list minus downloaded songs when filtered. */
    val visibleCandidates: List<BatchDownloadCandidate<T>>
        get() = if (hideDownloaded) candidates.filterNot { it.downloaded } else candidates

    val visibleKeys: List<String>
        get() = visibleCandidates.map { it.key }

    val visibleCount: Int
        get() = visibleCandidates.size

    val selectedCount: Int
        get() = visibleCandidates.count { it.key in selectedKeys }

    val downloadedCount: Int
        get() = candidates.count { it.downloaded }

    val hiddenByFilterCount: Int
        get() = if (hideDownloaded) downloadedCount else 0

    val selectedTracks: List<T>
        get() = candidates.filter { it.key in selectedKeys }.map { it.track }

    val scopeHint: String
        get() = buildString {
            append("作用范围：当前可见且可选 ")
            append(visibleCount)
            append(" 首")
            if (hideDownloaded) {
                append("（已隐藏 ")
                append(downloadedCount)
                append(" 首已下载）")
            }
            append(" · 已选 ")
            append(selectedCount)
            append(" 首")
        }

    fun isSelected(key: String): Boolean = key in selectedKeys

    fun isAnchor(key: String): Boolean = anchorKey == key

    /** FR-2.1 / FR-2.2: swipe to select a single song or a closed interval. */
    fun swipe(key: String): BatchDownloadSelection<T> {
        val keys = visibleKeys
        val targetIndex = keys.indexOf(key)
        if (targetIndex < 0) return this
        val anchor = anchorKey
        val anchorIndex = anchor?.let { keys.indexOf(it) } ?: -1
        if (anchor == null || anchorIndex < 0) {
            return copy(
                selectedKeys = selectedKeys + key,
                anchorKey = key,
                notice = "已选中「${titleOf(key)}」，再对另一首滑动可区间选择",
            )
        }
        val from = minOf(anchorIndex, targetIndex)
        val to = maxOf(anchorIndex, targetIndex)
        val range = keys.subList(from, to + 1)
        return copy(
            selectedKeys = selectedKeys + range,
            anchorKey = key,
            notice = "已选中区间 ${range.size} 首（「${titleOf(keys[from])}」→「${titleOf(keys[to])}」）",
        )
    }

    /** FR-2.3 / FR-2.4: click toggles one song and never extends an interval. */
    fun click(key: String): BatchDownloadSelection<T> {
        if (key !in visibleKeys) return this
        val wasSelected = key in selectedKeys
        val nextSelected = if (wasSelected) selectedKeys - key else selectedKeys + key
        val notice = if (wasSelected) {
            "已取消「${titleOf(key)}」"
        } else {
            "已选中「${titleOf(key)}」"
        }
        return copy(
            selectedKeys = nextSelected,
            // An existing anchor keeps its selection but loses its anchor identity (state 3).
            anchorKey = null,
            notice = notice,
        )
    }

    /** FR-3: take the first [count] songs of the visible set. */
    fun selectFirst(count: Int): BatchDownloadSelection<T> {
        val keys = visibleKeys
        if (keys.isEmpty()) return copy(notice = "当前没有可下载的歌曲", anchorKey = null)
        if (count <= 0) return copy(notice = "请输入大于 0 的数量", anchorKey = null)
        val size = count.coerceAtMost(keys.size)
        return copy(
            selectedKeys = keys.take(size).toSet(),
            anchorKey = null,
            notice = "已选中前 $size 首（可见 $visibleCount 首，数量上限 $size）",
        )
    }

    /** FR-3: take the last [count] songs of the visible set. */
    fun selectLast(count: Int): BatchDownloadSelection<T> {
        val keys = visibleKeys
        if (keys.isEmpty()) return copy(notice = "当前没有可下载的歌曲", anchorKey = null)
        if (count <= 0) return copy(notice = "请输入大于 0 的数量", anchorKey = null)
        val size = count.coerceAtMost(keys.size)
        return copy(
            selectedKeys = keys.takeLast(size).toSet(),
            anchorKey = null,
            notice = "已选中后 $size 首（可见 $visibleCount 首，数量上限 $size）",
        )
    }

    /** FR-5: invert selection inside the visible set only. */
    fun invertSelection(): BatchDownloadSelection<T> {
        val keys = visibleKeys
        if (keys.isEmpty()) return copy(notice = "当前没有可下载的歌曲", anchorKey = null)
        return copy(
            selectedKeys = keys.filterNot { it in selectedKeys }.toSet(),
            anchorKey = null,
            notice = "已在当前可见 $visibleCount 首内反向选择（不含被隐藏歌曲）",
        )
    }

    fun selectAllVisible(): BatchDownloadSelection<T> = copy(
        selectedKeys = visibleKeys.toSet(),
        anchorKey = null,
        notice = "已全选当前可见 $visibleCount 首",
    )

    fun clearSelection(): BatchDownloadSelection<T> = copy(
        selectedKeys = emptySet(),
        anchorKey = null,
        notice = "已清空选择",
    )

    /** FR-4: toggle the downloaded filter; the anchor identity is dropped on scope changes. */
    fun setHideDownloaded(hide: Boolean): BatchDownloadSelection<T> = copy(
        hideDownloaded = hide,
        anchorKey = null,
        notice = if (hide) {
            "已隐藏 $downloadedCount 首已下载歌曲，后续操作仅作用于剩余歌曲"
        } else {
            "已显示全部 ${candidates.size} 首歌曲"
        },
    )

    fun withDownloaded(downloadedKeys: Set<String>): BatchDownloadSelection<T> {
        if (candidates.isEmpty()) return this
        val updated = candidates.map { candidate ->
            val downloaded = candidate.key in downloadedKeys
            if (downloaded == candidate.downloaded) candidate else candidate.copy(downloaded = downloaded)
        }
        if (updated == candidates) return this
        return copy(candidates = updated)
    }

    fun withTracks(tracks: List<T>, keyOf: (T) -> String, titleOf: (T) -> String, subtitleOf: (T) -> String): BatchDownloadSelection<T> {
        val downloadedKeys = candidates.filter { it.downloaded }.mapTo(mutableSetOf()) { it.key }
        val next = tracks.map { track ->
            val key = keyOf(track)
            BatchDownloadCandidate(
                track = track,
                key = key,
                title = titleOf(track),
                subtitle = subtitleOf(track),
                downloaded = key in downloadedKeys,
            )
        }
        return copy(candidates = next)
    }

    private fun titleOf(key: String): String =
        candidates.firstOrNull { it.key == key }?.title?.ifBlank { "未知歌曲" } ?: "未知歌曲"
}
