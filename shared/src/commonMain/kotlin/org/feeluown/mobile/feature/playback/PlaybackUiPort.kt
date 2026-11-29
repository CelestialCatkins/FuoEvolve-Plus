package org.feeluown.mobile

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

private val EMPTY_FEEDBACK_FLOW: StateFlow<String?> = MutableStateFlow(null)
private val EMPTY_DOWNLOAD_MANAGER_FLOW: StateFlow<DownloadManagerUiState> =
    MutableStateFlow(DownloadManagerUiState())
private val EMPTY_BATCH_DOWNLOAD_STATE: StateFlow<BatchDownloadRunState> =
    MutableStateFlow(BatchDownloadRunState())
private val EMPTY_PLAYLIST_TARGET_PICKER_FLOW: StateFlow<PlaylistTargetPickerUiState> =
    MutableStateFlow(PlaylistTargetPickerUiState())
private val EMPTY_ARTIST_TARGET_PICKER_FLOW: StateFlow<ArtistTargetPickerUiState> =
    MutableStateFlow(ArtistTargetPickerUiState())

data class PlaylistTargetPickerUiState(
    val track: MusicTrack? = null,
    val targetType: PlaylistTargetType = PlaylistTargetType.Provider,
    val showSwitcher: Boolean = true,
    val providerTargets: List<ProviderPlaylist> = emptyList(),
    val providerError: String? = null,
    val localError: String? = null,
)

data class ArtistTargetPickerUiState(
    val track: MusicTrack? = null,
    val targets: List<TrackArtistTarget> = emptyList(),
)

/** Rich playback presentation that intentionally stays outside the narrow PlaybackSession API. */
interface PlaybackPresentationPort {
    val currentTrack: MusicTrack?
    val resolvedSource: ResolvedPlaybackSource?
        get() = null
    val playbackParts: List<PlaybackPart>
    val currentPartIndex: Int
    val lyricFontSize: LyricFontSize
    val themeMode: ThemeMode
    val dynamicCoverColorEnabled: Boolean
    val waveformAnimationDisabled: Boolean
        get() = false
    val audioQuality: String?
    val audioFormatInfo: AudioFormatInfo?
    val audioDecoderInfo: AudioDecoderInfo?

    fun seekTo(positionMs: Long)
}

/** Download state/actions used by player UI and the download-manager feature. */
interface DownloadActionPort {
    val downloadStates: Map<String, DownloadState>
    val managerState: StateFlow<DownloadManagerUiState>
        get() = EMPTY_DOWNLOAD_MANAGER_FLOW

    fun download(track: MusicTrack)
    fun deleteDownload(track: MusicTrack)

    /** Track ids already present in the download record store (FR-5.5 主判定). */
    val downloadedTrackIds: Set<String>
        get() = emptySet()

    /** Configured download root shown in the batch download sheet (FR-10). */
    val downloadRootLabel: String
        get() = DEFAULT_DOWNLOAD_ROOT_PATH

    /** Progress/state of the running batch job (FR-9). */
    val batchDownloadState: StateFlow<BatchDownloadRunState>
        get() = EMPTY_BATCH_DOWNLOAD_STATE

    /** FR-7/FR-8: dispatches a batch download for [tracks]. */
    fun startBatchDownload(tracks: List<MusicTrack>, mode: BatchDownloadMode, folderLabel: String?, note: String?) = Unit

    fun cancelBatchDownload() = Unit
    fun retryFailedBatchDownload() = Unit
    fun dismissBatchDownloadSummary() = Unit
    fun pause(taskId: String) = Unit
    fun resume(taskId: String) = Unit
    fun retry(taskId: String) = Unit
    fun deleteTask(taskId: String, deleteFile: Boolean) = Unit
    fun dismissQueueFeedback(feedback: String) = Unit
}

/** Playlist mutations and target-picker state used by playback and feature surfaces. */
interface PlaylistActionPort {
    val feedback: StateFlow<String?>
        get() = EMPTY_FEEDBACK_FLOW
    val targetPickerState: StateFlow<PlaylistTargetPickerUiState>
        get() = EMPTY_PLAYLIST_TARGET_PICKER_FLOW

    fun canAddTrackToPlaylist(track: MusicTrack): Boolean
    fun canAddTrackToProviderPlaylist(track: MusicTrack): Boolean = false
    fun canAddTrackToLocalPlaylist(track: MusicTrack): Boolean = false
    fun openPlaylistTargetPicker(track: MusicTrack)
    fun closePlaylistTargetPicker() = Unit
    fun playlistProviderName(track: MusicTrack): String = track.providerName ?: track.source
    fun selectPlaylistTargetType(type: PlaylistTargetType) = Unit
    fun addTrackToProviderPlaylist(playlist: ProviderPlaylist) = Unit
    fun addTrackToLocalPlaylist(playlist: LocalPlaylist) = Unit
    fun canRemoveTrackFromSelectedPlaylist(track: MusicTrack): Boolean
    fun removeTrackFromSelectedPlaylist(track: MusicTrack)
    fun dismissFeedback(feedback: String) = Unit
}

/** Provider-backed track navigation, artist-picker state and dislike actions. */
interface ProviderTrackActionPort {
    val artistTargetPickerState: StateFlow<ArtistTargetPickerUiState>
        get() = EMPTY_ARTIST_TARGET_PICKER_FLOW
    val feedback: StateFlow<String?>
        get() = EMPTY_FEEDBACK_FLOW

    fun openTrackArtist(track: MusicTrack)
    fun closeArtistTargetPicker() = Unit
    fun openArtistTarget(target: TrackArtistTarget) = Unit
    fun openTrackAlbum(track: MusicTrack)
    fun openOriginalTrackDetail(track: MusicTrack)
    fun canSetSongDisliked(track: MusicTrack): Boolean
    fun setSongDisliked(track: MusicTrack)
    fun dismissFeedback(feedback: String) = Unit
}

/** Local-library actions surfaced from now playing. */
interface LocalMusicActionPort {
    fun openLocalMetadataEditor(track: MusicTrack)
}
