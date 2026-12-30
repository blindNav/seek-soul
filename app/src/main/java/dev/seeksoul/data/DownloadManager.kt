package dev.seeksoul.data

import android.annotation.SuppressLint
import android.content.Context
import dev.seeksoul.slsk.SavePath
import dev.seeksoul.slsk.SoulseekClient
import dev.seeksoul.slsk.flac.FlacIntegrity
import dev.seeksoul.slsk.flac.FlacReport
import dev.seeksoul.slsk.flac.SpectrumVerdict
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * The download list and everything that moves its downloads along. The work is split up:
 * - [DownloadList]: the list, guarded status changes, live progress;
 * - [DownloadStore]: saving and loading the list;
 * - [DownloadScheduler]: when each waiting download is asked for;
 * - [OfferHandler]: what uploaders tell us (offers, queue places, refusals);
 * - [TransferReceiver]: receiving, saving and checking a file.
 */
class DownloadManager(
    context: Context,
    client: SoulseekClient,
    settings: SettingsRepository,
    saver: FileSaver,
    scope: CoroutineScope,
    /** Where the download list is saved (tests pass a temp file). */
    store: File = File(context.filesDir, "downloads.json"),
    /** Unfinished downloads; excluded from backups. */
    partials: File = File(context.noBackupFilesDir, "partials"),
    /** How often downloads waiting in a user's queue are checked, see [requeueQueued]. */
    requeueIntervalMs: Long = REQUEUE_INTERVAL_MS,
    /** How long an uploader gets to say that a download is still in its queue. */
    placeReplyWaitMs: Long = PLACE_REPLY_WAIT_MS,
    /** Free bytes on the storage that holds unfinished downloads. */
    freeSpace: () -> Long = { usableBytes(partials) },
    now: () -> Long = System::currentTimeMillis,
) {
    private val storage = DownloadStore(store, scope)
    private val parts = PartFiles(partials)
    private val list = DownloadList(storage.load().map(::withPartBytes), scope)
    /** Never below an id already in the list, even if the clock went back or ids ran ahead of it. */
    private val ids = AtomicLong(maxOf(System.currentTimeMillis(), list.value.maxOfOrNull { it.id } ?: 0L))
    private val rt = DownloadRuntime(list, now)
    private val scheduler = DownloadScheduler(client, list, rt, scope, requeueIntervalMs, placeReplyWaitMs, now)
    private val offers = OfferHandler(context, client, settings, list, rt, parts, scope, freeSpace)
    private val receiver = TransferReceiver(context, settings, saver, list, rt, parts, scope)

    /** Emits after every save of the list (status changes, adds, removes); used for auto-sync. */
    val savedVersion: StateFlow<Long> get() = storage.savedVersion
    val items: StateFlow<List<DownloadItem>> get() = list.items
    /** Keys ("user\0path") of every file in the list. Changes only when files are added or removed. */
    val keys: StateFlow<Set<String>> get() = list.keys
    /** Downloads in flight or waiting. */
    val activeCount: StateFlow<Int> get() = list.activeCount
    /** Changes whenever a running transfer reports progress (about twice a second each). */
    val progressTicks: StateFlow<Long> get() = list.progressTicks
    /** Live bytes and speed of a running transfer. */
    fun progressOf(id: Long): StateFlow<DownloadProgress> = list.progressOf(id)
    /** Bytes received so far, live while downloading. */
    fun bytesNow(item: DownloadItem): Long = list.bytesNow(item)
    /** The list with live progress folded in: what is saved and backed up. */
    fun snapshot(): List<DownloadItem> = list.snapshot()

    /**
     * Progress is saved only when a status changes, so after the app was closed mid-download the
     * saved count is behind: the partial file says how much is really here.
     */
    private fun withPartBytes(item: DownloadItem): DownloadItem {
        if (item.status == DownloadStatus.COMPLETED || item.status == DownloadStatus.CANCELLED) return item
        val n = parts.of(item).length() // 0 when there is none
        return if (n == 0L || n > item.size || n == item.bytes) item else item.copy(bytes = n)
    }

    /** The "downloads at once" limit the manager is using now (0 = no limit); for tests. */
    internal val activeLimit: Int get() = scheduler.maxActive

    init {
        partials.mkdirs()
        list.onSave = storage::requestSave
        list.onStatusChange = scheduler::schedule
        storage.start(list::snapshot)
        client.fileConnectionHandler = receiver::onFileConnection
        scope.launch { client.peerEvents.collect(offers::onPeerEvent) }
        scheduler.start(settings.settings.map { it.maxActiveDownloads }.distinctUntilChanged())
        // A check interrupted by the app closing is simply dropped; "Check file" runs it again.
        list.update { all -> all.map { if (it.check?.state == FileCheck.State.CHECKING) it.copy(check = null) else it } }
    }

    fun enqueue(username: String, filename: String, size: Long, baseFolder: String? = null) {
        enqueueAll(username, listOf(filename to size), baseFolder)
    }

    /**
     * Queues several files at once (e.g. a whole folder). Returns how many were newly added.
     * Files already in the list are not added again; failed, cancelled and paused ones are retried.
     *
     * @param baseFolder the remote folder the user chose, so files from its subfolders (CD1, Scans)
     *   are saved below one album folder. See [SavePath.folders].
     */
    fun enqueueAll(username: String, files: List<Pair<String, Long>>, baseFolder: String? = null): Int {
        val again = LinkedHashSet<Long>()
        var added = 0
        list.update { all ->
            again.clear() // the update can run more than once
            val known = HashMap<String, DownloadItem>()
            all.forEach { if (it.username == username) known[it.filename] = it }
            val fresh = ArrayList<DownloadItem>()
            val freshIds = HashSet<Long>()
            for ((name, size) in files) {
                val existing = known[name]
                if (existing == null) {
                    val item = DownloadItem(ids.incrementAndGet(), username, name, size, DownloadStatus.WAITING, baseFolder = baseFolder)
                    known[name] = item
                    fresh += item
                    freshIds += item.id
                } else if (existing.id !in freshIds && existing.status in DownloadStatus.RETRYABLE) {
                    again += existing.id
                }
            }
            added = fresh.size
            all + fresh
        }
        again.forEach(::retry)
        if (added > 0) {
            storage.requestSave()
            scheduler.schedule()
        }
        return added
    }

    fun retry(id: Long) {
        list.transition(id, *DownloadStatus.RETRYABLE.toTypedArray()) {
            it.copy(status = DownloadStatus.WAITING, error = null, placeInQueue = null, check = null, attempts = 0, retryAt = null)
        }
    }

    /** Stops a download but keeps what was received, so [resume] continues where it stopped. */
    fun pause(id: Long) {
        list.transition(id, *DownloadStatus.PAUSABLE.toTypedArray(), f = ::paused) ?: return
        stop(id)
    }

    private fun paused(item: DownloadItem) = item.copy(status = DownloadStatus.PAUSED, placeInQueue = null)

    private fun resumed(item: DownloadItem) = item.copy(status = DownloadStatus.WAITING, error = null)

    /** Ends what runs for a paused download. After the status change, so the receiver doesn't report a failure. */
    private fun stop(id: Long) {
        rt.stopRequests(id)
        rt.closeConnection(id)
    }

    fun resume(id: Long) {
        list.transition(id, DownloadStatus.PAUSED, f = ::resumed)
    }

    /** All at once: pausing one by one would start the next waiting download each time a place gets free. */
    fun pauseAll() = list.transitionAll(DownloadStatus.PAUSABLE, ::paused).forEach { stop(it.id) }

    fun resumeAll() {
        list.transitionAll(setOf(DownloadStatus.PAUSED), ::resumed)
    }

    /**
     * Moves a queued item. The queue order decides which waiting download is requested next when
     * "downloads at once" is limited (and after a reconnect). Finished items keep their place.
     */
    fun move(id: Long, to: MoveTo) {
        list.update { all ->
            val queue = all.filter { it.inQueue }.toMutableList()
            val from = queue.indexOfFirst { it.id == id }
            if (from < 0) return@update all
            val target = when (to) {
                MoveTo.TOP -> 0
                MoveTo.UP -> (from - 1).coerceAtLeast(0)
                MoveTo.DOWN -> (from + 1).coerceAtMost(queue.lastIndex)
                MoveTo.BOTTOM -> queue.lastIndex
            }
            if (target == from) return@update all
            queue.add(target, queue.removeAt(from))
            // Put queue items back into the queue's slots, in their new order.
            val it = queue.iterator()
            all.map { item -> if (item.inQueue) it.next() else item }
        }
        storage.requestSave()
        scheduler.schedule()
    }

    /** Checks a finished FLAC file again (e.g. after the check was interrupted). */
    fun recheck(id: Long) = receiver.recheck(id)

    fun cancel(id: Long) {
        // Guarded: a menu opened on a file that finished meanwhile must not mark it cancelled.
        val item = list.transition(id, *DownloadStatus.CANCELLABLE.toTypedArray()) {
            it.copy(status = DownloadStatus.CANCELLED, retryAt = null, bytes = 0) // its partial file goes
        } ?: return
        rt.stopRequests(id)
        receiver.cancelCheck(id)
        rt.closeConnection(id)
        rt.placeReplies.remove(id)
        parts.of(item).delete()
    }

    fun remove(id: Long) {
        val item = list.get(id) ?: return
        if (item.status.active) cancel(id)
        receiver.cancelCheck(id)
        rt.placeReplies.remove(id)
        parts.of(item).delete()
        list.update { all -> all.filterNot { it.id == id } }
        list.forgetProgress(id)
        storage.requestSave()
    }

    fun clearFinished() {
        list.update { all -> all.filter { it.inQueue || it.status == DownloadStatus.FAILED } }
        storage.requestSave()
    }

    fun refreshQueuePositions() = scheduler.refreshQueuePositions()

    /** Puts failed downloads back in the queue when their retry time has come. */
    internal fun retryDue() = scheduler.retryDue()

    /** Checks the downloads that wait in a user's queue; see [DownloadScheduler.requeueQueued]. */
    internal fun requeueQueued() = scheduler.requeueQueued()

    /**
     * Merges items from a backup. Entries already in the list (same user + file) are kept as they are;
     * restored in-flight entries come back as WAITING and are re-requested on login.
     */
    fun restore(items: List<DownloadItem>): Int {
        var added = 0
        list.update { current ->
            val known = current.mapTo(HashSet()) { it.username to it.filename }
            val fresh = items.filter { (it.username to it.filename) !in known }
                .map { it.copy(id = ids.incrementAndGet(), placeInQueue = null) }
            added = fresh.size
            current + fresh
        }
        storage.requestSave()
        scheduler.schedule()
        return added
    }

    companion object {
        const val START_TIMEOUT_MS = 60_000L
        const val REQUEUE_INTERVAL_MS = 5 * 60_000L
        const val PLACE_REPLY_WAIT_MS = 30_000L
        const val RETRY_TICK_MS = DownloadScheduler.RETRY_TICK_MS
        const val SAVE_DEBOUNCE_MS = DownloadStore.SAVE_DEBOUNCE_MS
        /** Kept free on top of what the downloads need. */
        const val SPACE_MARGIN_BYTES = 32L * 1024 * 1024

        /**
         * Bytes that are free on [dir]'s storage now. Deliberately not
         * StorageManager.getAllocatableBytes(): it adds cache space that is freed through
         * allocateBytes(), which the transfer does not call.
         */
        @SuppressLint("UsableSpace")
        fun usableBytes(dir: File): Long = dir.usableSpace

        /**
         * True when the finished file is copied onto the same storage as the unfinished one:
         * the default Music folder, or a picked folder on the phone's own storage.
         */
        fun copiedOnSameStorage(treeUri: String?): Boolean =
            treeUri == null || (treeUri.contains("com.android.externalstorage.documents") && treeUri.contains("primary%3A"))

        fun toFileCheck(r: FlacReport): FileCheck {
            val state = when (r.integrity) {
                is FlacIntegrity.Ok -> when (r.spectrum?.kind) {
                    SpectrumVerdict.Kind.LIKELY_LOSSY, SpectrumVerdict.Kind.POSSIBLY_LOSSY,
                    SpectrumVerdict.Kind.UPSAMPLED -> FileCheck.State.WARNING
                    else -> FileCheck.State.OK
                }
                else -> FileCheck.State.DAMAGED
            }
            return FileCheck(state, r.summary)
        }

        fun toJson(items: List<DownloadItem>): JSONArray = DownloadStore.toJson(items)
        fun fromJson(arr: JSONArray): List<DownloadItem> = DownloadStore.fromJson(arr)
    }
}
