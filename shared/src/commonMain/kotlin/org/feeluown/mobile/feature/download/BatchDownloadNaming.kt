package org.feeluown.mobile

/**
 * Cross-platform file/folder name normalization for the batch download feature.
 *
 * MediaStore (Android 10+) and plain filesystems both reject a different set of characters, so the
 * shared layer strips everything that is illegal anywhere: `\\ / : * ? " < > |`, control characters,
 * leading/trailing dots and spaces, and Windows reserved device names.
 */
object BatchDownloadNaming {
    const val DEFAULT_FALLBACK_FOLDER = "未命名歌单"
    const val DEFAULT_DOWNLOAD_ROOT = "FeelUOwn"
    const val MAX_FOLDER_LENGTH = 80

    private val illegalChars = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val whitespace = Regex("\\s+")
    private val windowsReserved = Regex(
        "^(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?$",
        RegexOption.IGNORE_CASE,
    )

    /** Sanitizes one path segment; always returns a non-empty, filesystem-safe name. */
    fun sanitizeFolderName(raw: String?, fallback: String = DEFAULT_FALLBACK_FOLDER): String {
        val cleaned = raw.orEmpty()
            .replace(illegalChars, " ")
            .replace(whitespace, " ")
            .trim()
            .trim('.', ' ')
            .take(MAX_FOLDER_LENGTH)
            .trim()
            .trimEnd('.', ' ')
        if (cleaned.isBlank()) return fallback
        if (windowsReserved.matches(cleaned)) return "_$cleaned"
        return cleaned
    }

    /**
     * Sanitizes a user supplied download root. Accepts `A`, `A/B` style relative paths under the
     * platform music directory, rejects absolute paths and `..` traversal, and never returns blank.
     */
    fun sanitizeDownloadRoot(raw: String?): String {
        val segments = raw.orEmpty()
            .replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .map { sanitizeFolderName(it, DEFAULT_DOWNLOAD_ROOT) }
            .take(4)
        val normalized = segments.joinToString("/")
        return normalized.ifBlank { DEFAULT_DOWNLOAD_ROOT }
    }

    /** True when [raw] is already a normalized download root (no illegal characters, no traversal). */
    fun isNormalizedDownloadRoot(raw: String): Boolean = sanitizeDownloadRoot(raw) == raw.trim()

    /** Builds the folder that receives songs for "全部下载": root + playlist name. */
    fun batchTargetLabel(root: String, playlistName: String?): String {
        val safeRoot = sanitizeDownloadRoot(root)
        val safeName = sanitizeFolderName(playlistName)
        return "$safeRoot/$safeName"
    }

    /** File name for a single song, keeping the extension supplied by the provider. */
    fun sanitizeFileName(title: String, artists: String, extension: String): String {
        val safeTitle = sanitizeFolderName(title, "未知歌曲")
        val safeArtists = sanitizeFolderName(artists, "未知歌手")
        val safeExtension = extension.trim().trimStart('.').ifBlank { "mp3" }
        return "$safeTitle - $safeArtists.$safeExtension"
    }
}
