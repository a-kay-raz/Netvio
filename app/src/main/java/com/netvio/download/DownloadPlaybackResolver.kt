package com.netvio.download

import java.io.File

/**
 * Resolves a completed download to what should actually play, so a missing
 * or emptied local file is reported to the user instead of silently falling
 * back to the online stream while still labelled "Offline".
 */
object DownloadPlaybackResolver {

    sealed interface Resolution {
        /** Local file is present; [subtitleFile] is a sidecar next to it, if any. */
        data class Ready(
            val file: File,
            val subtitleFile: File?,
            val subtitleUrl: String?,
            val subtitleLabel: String?
        ) : Resolution

        /** Download record exists but its file is gone/empty. */
        data class MissingFile(
            val item: DownloadItem,
            val warningMessage: String
        ) : Resolution
    }

    private val subtitleExtensions = listOf("srt", "vtt", "ass", "ssa", "ttml")

    /**
     * @param downloadDir directory scanned for the file when the recorded
     * path no longer matches (same fallback the player used before).
     */
    fun resolve(item: DownloadItem, downloadDir: File?): Resolution {
        var localFile = item.localFilePath?.let { File(it) }
        if (localFile != null && localFile.isDirectory) {
            val index = File(localFile, "index.m3u8")
            if (index.exists()) localFile = index
        }
        if (!isPlayable(localFile) && downloadDir != null) {
            val safeId = DownloadEngine.sanitizeFileId(item.id)
            val candidate = downloadDir.listFiles()?.firstOrNull { f ->
                (f.name.contains(item.id, ignoreCase = true) ||
                    f.name.contains(safeId, ignoreCase = true)) &&
                    !f.name.endsWith(".part") &&
                    (if (f.isDirectory) File(f, "index.m3u8").exists() else f.length() > 0L)
            }
            if (candidate != null) {
                localFile = if (candidate.isDirectory) File(candidate, "index.m3u8") else candidate
            }
        }

        val file = localFile
        if (!isPlayable(file) || file == null) {
            return Resolution.MissingFile(
                item = item,
                warningMessage = "Downloaded file for \"${item.title}\" is missing. " +
                    "It may have been deleted — streaming online instead."
            )
        }

        val sidecar = findSidecarSubtitle(file)
            ?: item.subtitleLocalPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
        return Resolution.Ready(
            file = file,
            subtitleFile = sidecar,
            subtitleUrl = sidecar?.let { android.net.Uri.fromFile(it).toString() }
                ?: item.subtitleUrl,
            subtitleLabel = item.subtitleLabel
                ?: sidecar?.nameWithoutExtension
        )
    }

    private fun isPlayable(file: File?): Boolean {
        if (file == null || !file.exists()) return false
        return if (file.isDirectory) File(file, "index.m3u8").exists() else file.length() > 0L
    }

    /** Same-basename subtitle next to the video, else any subtitle in its folder. */
    fun findSidecarSubtitle(videoFile: File): File? {
        val dir = videoFile.parentFile ?: return null
        val base = videoFile.nameWithoutExtension
        for (ext in subtitleExtensions) {
            val exact = File(dir, "$base.$ext")
            if (exact.exists() && exact.length() > 0L) return exact
        }
        // HLS downloads keep segments in a folder; a subtitle in that folder
        // or its parent belongs to this download.
        val candidates = listOfNotNull(dir, dir.parentFile).flatMap { d ->
            d.listFiles()?.filter { f ->
                f.isFile && f.length() > 0L &&
                    f.extension.lowercase() in subtitleExtensions &&
                    (f.nameWithoutExtension.startsWith(base) || base.startsWith(f.nameWithoutExtension))
            }.orEmpty()
        }
        return candidates.maxByOrNull { it.length() }
    }
}
