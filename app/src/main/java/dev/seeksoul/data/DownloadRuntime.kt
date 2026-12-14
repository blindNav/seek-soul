package dev.seeksoul.data

import dev.seeksoul.slsk.Connection
import dev.seeksoul.slsk.RetryPolicy
import kotlinx.coroutines.Job
import java.util.concurrent.ConcurrentHashMap

/**
 * What is running for each download right now (its contact request, start timer, transfer token
 * and file connection), and the one way a download fails. Shared by the scheduler, the offer
 * handler and the receiver.
 */
internal class DownloadRuntime(private val list: DownloadList, private val now: () -> Long) {
    val contactJobs = ConcurrentHashMap<Long, Job>()
    val startTimeouts = ConcurrentHashMap<Long, Job>()
    /** The uploader's transfer token for a download that was offered (id -> user, token). */
    val transferTokens = ConcurrentHashMap<Long, Pair<String, Int>>()
    val liveConnections = ConcurrentHashMap<Long, Connection>()
    /** When each queued download last heard its place in the uploader's queue (System.nanoTime()). */
    val placeReplies = ConcurrentHashMap<Long, Long>()

    /** Stops asking the user for [id]: its contact request, its start timer and its transfer token. */
    fun stopRequests(id: Long) {
        contactJobs.remove(id)?.cancel()
        startTimeouts.remove(id)?.cancel()
        transferTokens.remove(id)
    }

    /** Closes [id]'s file connection. Call after its status changed, so the receiver doesn't report a failure. */
    fun closeConnection(id: Long) {
        liveConnections.remove(id)?.close()
    }

    /**
     * Marks a download as failed. Returns the failed item, or null when it was not failed.
     *
     * @param retry the cause may pass by itself (user offline, connection dropped): try again later,
     *   after the waits in [RetryPolicy], until they are used up.
     * @param madeProgress bytes arrived before the failure, so earlier failed tries no longer count.
     * @param only fail only when the download is still in this state.
     */
    fun fail(
        id: Long,
        reason: String,
        retry: Boolean = false,
        madeProgress: Boolean = false,
        /** Fails it only from these states: a late event must not undo a pause, a cancel or a finished file. */
        from: Set<DownloadStatus> = DownloadStatus.PAUSABLE,
    ): DownloadItem? {
        // Read first: once the download shows as failed, a retry may already set new ones.
        val token = transferTokens[id]
        val timeout = startTimeouts[id]
        val failed = list.mutate(id) {
            if (it.status !in from) return@mutate it
            val used = if (madeProgress) 0 else it.attempts
            val wait = if (retry) RetryPolicy.nextDelayMs(used) else null
            it.copy(
                status = DownloadStatus.FAILED, error = reason, placeInQueue = null,
                attempts = if (wait != null) used + 1 else used,
                retryAt = wait?.let { w -> now() + w },
            )
        } ?: return null
        if (token != null) transferTokens.remove(id, token)
        if (timeout != null && startTimeouts.remove(id, timeout)) timeout.cancel()
        placeReplies.remove(id)
        AppLog.w(
            "Download failed: ${failed.username} ${failed.name}: $reason" +
                if (failed.retryAt != null) " (retry ${failed.attempts} scheduled)" else "",
        )
        return failed
    }
}
