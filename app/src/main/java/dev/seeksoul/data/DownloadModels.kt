package dev.seeksoul.data

import dev.seeksoul.slsk.SavePath

enum class DownloadStatus(val label: String, val active: Boolean) {
    WAITING("Waiting for connection", true),
    CONNECTING("Contacting user", true),
    QUEUED("Queued by user", true),
    STARTING("Starting", true),
    DOWNLOADING("Downloading", true),
    /** Received in full; being checked and copied to the download folder. Can't be paused. */
    SAVING("Saving", true),
    COMPLETED("Completed", false),
    FAILED("Failed", false),
    CANCELLED("Cancelled", false),
    /** Stopped by the user; the partial file is kept so it can resume. */
    PAUSED("Paused", false),
    ;

    companion object {
        /** Can still be offered by its uploader (not yet transferring). */
        val OFFERABLE = setOf(WAITING, CONNECTING, QUEUED, STARTING)
        /** What the user can pause: everything in flight except a file that is already being saved. */
        val PAUSABLE = OFFERABLE + DOWNLOADING
        /** Can be tried again (by hand, or by queueing the same file again). */
        val RETRYABLE = setOf(FAILED, CANCELLED, PAUSED)
        /** What the user can cancel: anything not finished (a file being saved is deleted again). */
        val CANCELLABLE = entries.toSet() - COMPLETED - CANCELLED
    }
}

/** Result of checking a finished file (FLAC integrity / fake-FLAC detection). */
data class FileCheck(val state: State, val summary: String) {
    enum class State { CHECKING, OK, WARNING, DAMAGED }
}

enum class MoveTo { TOP, UP, DOWN, BOTTOM }

/**
 * One entry of the download list. Live transfer progress is not in here (see
 * [DownloadManager.progressOf]): [bytes] is what was received when the status last changed.
 */
data class DownloadItem(
    val id: Long,
    val username: String,
    /** Full remote path. */
    val filename: String,
    val size: Long,
    val status: DownloadStatus,
    val bytes: Long = 0,
    val placeInQueue: Int? = null,
    val error: String? = null,
    val savedUri: String? = null,
    val check: FileCheck? = null,
    /** The remote folder the user chose to download (an album), when the file came with a folder. */
    val baseFolder: String? = null,
    /** Automatic retries used since the last manual retry or the last transfer that made progress. */
    val attempts: Int = 0,
    /** When a failed download is tried again by itself (epoch ms); null = it is not. */
    val retryAt: Long? = null,
) {
    /** In the user's queue: waiting, in progress or paused. */
    val inQueue: Boolean get() = status.active || status == DownloadStatus.PAUSED
    /** Uses one of the "downloads at once" slots. */
    val inFlight: Boolean get() = status.active && status != DownloadStatus.WAITING
    val isFlac: Boolean get() = name.endsWith(".flac", ignoreCase = true)
    val name: String get() = filename.substringAfterLast('\\').substringAfterLast('/')
    val folderName: String get() = filename.substringBeforeLast('\\', "").substringAfterLast('\\')
    /** Folders to save under, below the download folder: "Album", or "Album" and "CD1". */
    val saveFolders: List<String> get() = SavePath.folders(filename, baseFolder)
    val progress: Float get() = fraction(bytes, size)
    /** "user\0path", as search results key the same file. */
    val key: String get() = "$username\u0000$filename"

    companion object {
        fun fraction(bytes: Long, size: Long): Float = if (size > 0) (bytes.toFloat() / size).coerceIn(0f, 1f) else 0f
    }
}

/** Live progress of a running transfer. */
data class DownloadProgress(val bytes: Long, val speedBps: Long)
