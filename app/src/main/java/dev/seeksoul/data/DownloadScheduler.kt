package dev.seeksoul.data

import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.SessionEndedException
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Decides when waiting downloads are asked for: in list order, within the "downloads at once"
 * limit, after a login, when a retry time comes, and again when an uploader seems to have lost
 * its queue.
 */
internal class DownloadScheduler(
    private val client: SoulseekClient,
    private val list: DownloadList,
    private val rt: DownloadRuntime,
    private val scope: CoroutineScope,
    private val requeueIntervalMs: Long,
    private val placeReplyWaitMs: Long,
    private val now: () -> Long,
) {
    /** The "downloads at once" limit in use (0 = no limit). */
    @Volatile var maxActive = 0
        private set

    fun start(limit: Flow<Int>) {
        scope.launch {
            client.state.collect { state ->
                when {
                    state is ConnectionState.LoggedIn -> schedule()
                    // Reconnecting by itself: what is being arranged through the server waits for
                    // the login, but transfers already running don't need the server and go on.
                    state is ConnectionState.Connecting || (state is ConnectionState.Error && state.retryable) ->
                        pauseActive(keepTransfers = true)
                    // Disconnected by the user, or a final error: everything stops.
                    else -> pauseActive(keepTransfers = false)
                }
            }
        }
        scope.launch {
            limit.collect {
                maxActive = it
                schedule()
            }
        }
        scope.launch {
            while (true) {
                delay(RETRY_TICK_MS)
                retryDue()
            }
        }
        scope.launch {
            while (true) {
                delay(requeueIntervalMs)
                requeueQueued()
            }
        }
    }

    /**
     * Asks for waiting downloads in list order, as long as the limit allows. All of them are marked
     * "contacting" in one change of the list (queueing a whole discography is one update, not one
     * per file), before any request goes out, so a download is never asked for twice.
     */
    @Synchronized
    fun schedule() {
        if (!client.isLoggedIn) return
        val marked = ArrayList<DownloadItem>()
        list.update { items ->
            marked.clear() // the update can run more than once
            val limit = maxActive
            var busy = items.count { it.inFlight }
            var out: MutableList<DownloadItem>? = null
            for (i in items.indices) {
                val item = items[i]
                if (item.status != DownloadStatus.WAITING) continue
                if (limit > 0 && busy >= limit) break
                val m = item.copy(status = DownloadStatus.CONNECTING)
                (out ?: items.toMutableList().also { out = it })[i] = m
                marked += m
                busy++
            }
            out ?: items
        }
        marked.forEach(::contact)
    }

    /** Asks [item]'s user to queue it. */
    private fun contact(item: DownloadItem) {
        val id = item.id
        rt.contactJobs.remove(id)?.cancel()
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                // Paused or cancelled before this job was registered (so its stop found nothing to cancel).
                if (list.get(id)?.status != DownloadStatus.CONNECTING) return@launch
                client.queueDownload(item.username, item.filename)
                ensureActive() // replaced by a newer request while the message went out
                list.transition(id, DownloadStatus.CONNECTING) { it.copy(status = DownloadStatus.QUEUED) }
                delay(3_000)
                runCatching { client.requestPlaceInQueue(item.username, item.filename) }
            } catch (e: CancellationException) {
                throw e // replaced by a newer request or shut down: not the user's fault
            } catch (e: SessionEndedException) {
                // Not the user's fault either: wait for the next login (unless the state change did that already).
                list.transition(id, DownloadStatus.CONNECTING) { it.copy(status = DownloadStatus.WAITING) }
            } catch (e: Exception) {
                AppLog.w("Could not reach ${item.username}", e.cause ?: e)
                rt.fail(id, "${item.username} is offline or unreachable", retry = true, from = setOf(DownloadStatus.CONNECTING))
            }
        }
        rt.contactJobs[id] = job
        job.invokeOnCompletion { rt.contactJobs.remove(id, job) }
        job.start()
    }

    /** The server connection is gone: what was in flight waits for the next login. */
    private fun pauseActive(keepTransfers: Boolean) {
        fun stops(item: DownloadItem) = item.inFlight && item.status != DownloadStatus.SAVING &&
            !(keepTransfers && item.status == DownloadStatus.DOWNLOADING)
        list.value.filter(::stops).forEach { item ->
            rt.stopRequests(item.id)
            val stopped = list.mutate(item.id) { if (stops(it)) it.copy(status = DownloadStatus.WAITING, placeInQueue = null) else it }
            // Only if it was stopped: it may have just started downloading, which goes on.
            // After the status change, so the receiver doesn't report a failure.
            if (stopped != null) rt.closeConnection(item.id)
        }
    }

    /** Puts failed downloads back in the queue when their retry time has come. */
    fun retryDue() {
        if (!client.isLoggedIn) return
        val time = now()
        list.value.filter { it.status == DownloadStatus.FAILED && it.retryAt != null && it.retryAt <= time }.forEach { due ->
            list.transition(due.id, DownloadStatus.FAILED) {
                it.copy(status = DownloadStatus.WAITING, error = null, retryAt = null, placeInQueue = null)
            }
        }
    }

    /**
     * Checks the downloads that wait in a user's queue. An uploader that restarted has lost its
     * queue and would never send the file, so each one is asked for its place first. A download
     * that gets no answer is requested again. When the user can't be reached at all, its downloads
     * fail and are retried later.
     */
    fun requeueQueued() {
        if (!client.isLoggedIn) return
        list.value.filter { it.status == DownloadStatus.QUEUED }.groupBy { it.username }.forEach { (user, queued) ->
            scope.launch(Dispatchers.IO) {
                fun stillQueued(item: DownloadItem) = list.get(item.id)?.status == DownloadStatus.QUEUED
                val asked = System.nanoTime()
                try {
                    for (item in queued) if (stillQueued(item)) client.requestPlaceInQueue(user, item.filename)
                    delay(placeReplyWaitMs)
                    for (item in queued) {
                        val reply = rt.placeReplies[item.id]
                        if (!stillQueued(item) || (reply != null && reply - asked >= 0)) continue
                        client.queueDownload(user, item.filename)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SessionEndedException) {
                    // The state change sets them waiting for the next login.
                } catch (e: Exception) {
                    // One failed connection is enough: don't dial the user once per file.
                    AppLog.w("Could not reach $user about queued downloads", e.cause ?: e)
                    queued.forEach { rt.fail(it.id, "$user went offline", retry = true, from = setOf(DownloadStatus.QUEUED)) }
                }
            }
        }
    }

    fun refreshQueuePositions() {
        list.value.filter { it.status == DownloadStatus.QUEUED }.forEach { item ->
            scope.launch(Dispatchers.IO) { runCatching { client.requestPlaceInQueue(item.username, item.filename) } }
        }
    }

    companion object {
        const val RETRY_TICK_MS = 15_000L
    }
}
