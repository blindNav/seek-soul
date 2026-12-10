package dev.seeksoul.data

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.util.AtomicFile
import dev.seeksoul.slsk.Connection
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.FileConnection
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.Messages
import dev.seeksoul.slsk.PeerEvent
import dev.seeksoul.slsk.RetryPolicy
import dev.seeksoul.slsk.SavePath
import dev.seeksoul.slsk.SoulseekClient
import dev.seeksoul.slsk.flac.FlacChecker
import dev.seeksoul.slsk.flac.FlacIntegrity
import dev.seeksoul.slsk.flac.FlacReport
import dev.seeksoul.slsk.flac.SpectrumVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class DownloadStatus(val label: String, val active: Boolean) {
    WAITING("Waiting for connection", true),
    CONNECTING("Contacting user", true),
    QUEUED("Queued by user", true),
    STARTING("Starting", true),
    DOWNLOADING("Downloading", true),
    COMPLETED("Completed", false),
    FAILED("Failed", false),
    CANCELLED("Cancelled", false),
    /** Stopped by the user; the partial file is kept so it can resume. */
    PAUSED("Paused", false),
}

/** Result of checking a finished file (FLAC integrity / fake-FLAC detection). */
data class FileCheck(val state: State, val summary: String) {
    enum class State { CHECKING, OK, WARNING, DAMAGED }
}

enum class MoveTo { TOP, UP, DOWN, BOTTOM }

data class DownloadItem(
    val id: Long,
    val username: String,
    /** Full remote path. */
    val filename: String,
    val size: Long,
    val status: DownloadStatus,
    val bytes: Long = 0,
    val speedBps: Long = 0,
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
    val progress: Float get() = if (size > 0) (bytes.toFloat() / size).coerceIn(0f, 1f) else 0f
}

class DownloadManager(
    private val context: Context,
    private val client: SoulseekClient,
    private val settings: SettingsRepository,
    private val saver: FileSaver,
    private val scope: CoroutineScope,
    /** Where the download list is saved (tests pass a temp file). */
    private val store: File = File(context.filesDir, "downloads.json"),
    /** Unfinished downloads; excluded from backups. */
    private val partials: File = File(context.noBackupFilesDir, "partials"),
    /** How often downloads waiting in a user's queue are checked, see [requeueQueued]. */
    private val requeueIntervalMs: Long = REQUEUE_INTERVAL_MS,
    /** How long an uploader gets to say that a download is still in its queue. */
    private val placeReplyWaitMs: Long = PLACE_REPLY_WAIT_MS,
    /** Free bytes on the storage that holds unfinished downloads. */
    private val freeSpace: () -> Long = { usableBytes(partials) },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val ids = AtomicLong(System.currentTimeMillis())

    /** Emits after every save of the list (status changes, adds, removes); used for auto-sync. */
    private val _savedVersion = MutableStateFlow(0L)
    val savedVersion: StateFlow<Long> = _savedVersion.asStateFlow()

    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private val transferTokens = ConcurrentHashMap<Long, Pair<String, Int>>()
    private val contactJobs = ConcurrentHashMap<Long, Job>()
    private val startTimeouts = ConcurrentHashMap<Long, Job>()
    private val liveConnections = ConcurrentHashMap<Long, Connection>()
    /** When each queued download last heard its place in the uploader's queue (System.nanoTime()). */
    private val placeReplies = ConcurrentHashMap<Long, Long>()
    /** One pending "save the list" request; more requests while it waits change nothing. */
    private val saveRequests = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var maxActive = 0
    /** The "downloads at once" limit the manager is using now (0 = no limit); for tests. */
    internal val activeLimit: Int get() = maxActive
    /** One file check at a time: decoding is CPU-heavy. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val checkDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val checkJobs = ConcurrentHashMap<Long, Job>()

    init {
        partials.mkdirs()
        client.fileConnectionHandler = ::onFileConnection
        scope.launch { client.peerEvents.collect(::onPeerEvent) }
        scope.launch {
            client.state.collect { state ->
                // Anything else than "logged in" means the session's connections are gone, also a
                // login that replaces a session (Reconnect).
                if (state is ConnectionState.LoggedIn) schedule() else pauseActive()
            }
        }
        scope.launch {
            settings.settings.map { it.maxActiveDownloads }.distinctUntilChanged().collect {
                maxActive = it
                schedule()
            }
        }
        // Saving: off the caller's thread, and a burst of changes (a whole folder queued) is one write.
        scope.launch(Dispatchers.IO) {
            for (request in saveRequests) {
                save()
                delay(SAVE_DEBOUNCE_MS)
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
        // A check interrupted by the app closing is simply dropped; "Check file" runs it again.
        _items.update { list -> list.map { if (it.check?.state == FileCheck.State.CHECKING) it.copy(check = null) else it } }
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
        val again = ArrayList<Long>()
        var added = 0
        _items.update { list ->
            again.clear()
            val known = HashMap<String, DownloadItem>()
            list.forEach { if (it.username == username) known[it.filename] = it }
            val fresh = ArrayList<DownloadItem>()
            for ((name, size) in files) {
                val existing = known[name]
                if (existing == null) {
                    val item = DownloadItem(ids.incrementAndGet(), username, name, size, DownloadStatus.WAITING, baseFolder = baseFolder)
                    known[name] = item
                    fresh += item
                } else if (existing.id !in again && fresh.none { it.id == existing.id } &&
                    !existing.status.active && existing.status != DownloadStatus.COMPLETED
                ) {
                    again += existing.id
                }
            }
            added = fresh.size
            list + fresh
        }
        again.forEach(::retry)
        if (added > 0) {
            persist()
            schedule()
        }
        return added
    }

    fun retry(id: Long) {
        mutate(id) {
            it.copy(
                status = DownloadStatus.WAITING, error = null, speedBps = 0, placeInQueue = null, check = null,
                attempts = 0, retryAt = null,
            )
        }
        schedule()
    }

    /** Stops a download but keeps what was received, so [resume] continues where it stopped. */
    fun pause(id: Long) {
        if (get(id)?.status?.active != true) return
        contactJobs.remove(id)?.cancel()
        startTimeouts.remove(id)?.cancel()
        transferTokens.remove(id)
        mutate(id) { it.copy(status = DownloadStatus.PAUSED, speedBps = 0, placeInQueue = null) }
        liveConnections.remove(id)?.close() // after the status change, so the receiver doesn't report a failure
    }

    fun resume(id: Long) {
        if (get(id)?.status != DownloadStatus.PAUSED) return
        mutate(id) { it.copy(status = DownloadStatus.WAITING, error = null) }
        schedule()
    }

    fun pauseAll() = _items.value.filter { it.status.active }.forEach { pause(it.id) }

    fun resumeAll() {
        _items.value.filter { it.status == DownloadStatus.PAUSED }.forEach {
            mutate(it.id) { i -> i.copy(status = DownloadStatus.WAITING, error = null) }
        }
        schedule()
    }

    /**
     * Moves a queued item. The queue order decides which waiting download is requested next when
     * "downloads at once" is limited (and after a reconnect). Finished items keep their place.
     */
    fun move(id: Long, to: MoveTo) {
        _items.update { list ->
            val queue = list.filter { it.inQueue }.toMutableList()
            val from = queue.indexOfFirst { it.id == id }
            if (from < 0) return@update list
            val target = when (to) {
                MoveTo.TOP -> 0
                MoveTo.UP -> (from - 1).coerceAtLeast(0)
                MoveTo.DOWN -> (from + 1).coerceAtMost(queue.lastIndex)
                MoveTo.BOTTOM -> queue.lastIndex
            }
            if (target == from) return@update list
            queue.add(target, queue.removeAt(from))
            // Put queue items back into the queue's slots, in their new order.
            val it = queue.iterator()
            list.map { item -> if (item.inQueue) it.next() else item }
        }
        persist()
        schedule()
    }

    /** Checks a finished FLAC file again (e.g. after the check was interrupted). */
    fun recheck(id: Long) {
        val item = get(id) ?: return
        if (item.status == DownloadStatus.COMPLETED && item.isFlac && item.savedUri != null) startCheck(item)
    }

    fun cancel(id: Long) {
        mutate(id) { it.copy(status = DownloadStatus.CANCELLED, speedBps = 0, retryAt = null) }
        contactJobs.remove(id)?.cancel()
        startTimeouts.remove(id)?.cancel()
        checkJobs.remove(id)?.cancel()
        liveConnections.remove(id)?.close()
        transferTokens.remove(id)
        placeReplies.remove(id)
        get(id)?.let { partFile(it).delete() }
    }

    fun remove(id: Long) {
        val item = get(id) ?: return
        if (item.status.active) cancel(id)
        checkJobs.remove(id)?.cancel()
        placeReplies.remove(id)
        partFile(item).delete()
        _items.update { list -> list.filterNot { it.id == id } }
        persist()
    }

    fun clearFinished() {
        _items.update { list -> list.filter { it.inQueue || it.status == DownloadStatus.FAILED } }
        persist()
    }

    fun refreshQueuePositions() {
        _items.value.filter { it.status == DownloadStatus.QUEUED }.forEach { item ->
            scope.launch(Dispatchers.IO) { runCatching { client.requestPlaceInQueue(item.username, item.filename) } }
        }
    }

    // ------------------------------------------------------------------

    /**
     * Asks the user for a waiting download; false when it is no longer waiting. The download is
     * marked "contacting" here, before the request runs, so [schedule] never asks twice and never
     * takes an older request that is still finishing for this one.
     */
    private fun request(id: Long): Boolean {
        contactJobs.remove(id)?.cancel()
        var marked: DownloadItem? = null
        _items.update { list ->
            marked = null // the update can run more than once
            list.map {
                if (it.id == id && it.status == DownloadStatus.WAITING) {
                    it.copy(status = DownloadStatus.CONNECTING).also { m -> marked = m }
                } else it
            }
        }
        val item = marked ?: return false
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                client.queueDownload(item.username, item.filename)
                ensureActive() // replaced by a newer request while the message went out
                mutate(id) { if (it.status == DownloadStatus.CONNECTING) it.copy(status = DownloadStatus.QUEUED) else it }
                delay(3_000)
                runCatching { client.requestPlaceInQueue(item.username, item.filename) }
            } catch (e: CancellationException) {
                throw e // replaced by a newer request or shut down: not the user's fault
            } catch (e: Exception) {
                AppLog.w("Could not reach ${item.username}", e.cause ?: e)
                fail(id, "${item.username} is offline or unreachable", retry = true, only = DownloadStatus.CONNECTING)
            }
        }
        contactJobs[id] = job
        job.invokeOnCompletion { contactJobs.remove(id, job) }
        job.start()
        return true
    }

    /**
     * Requests waiting items in queue order, as long as the "downloads at once" limit allows.
     * Called whenever an item changes state, the order changes, or we log in.
     */
    @Synchronized
    private fun schedule() {
        if (!client.isLoggedIn) return
        val list = _items.value
        val limit = maxActive
        var busy = list.count { it.inFlight }
        for (item in list) {
            if (item.status != DownloadStatus.WAITING) continue
            if (limit > 0 && busy >= limit) break
            if (request(item.id)) busy++
        }
    }

    /** The connection is gone: everything in flight waits for the next login. */
    private fun pauseActive() {
        _items.value.filter { it.inFlight }.forEach { item ->
            contactJobs.remove(item.id)?.cancel()
            startTimeouts.remove(item.id)?.cancel()
            transferTokens.remove(item.id)
            mutate(item.id) { if (it.inFlight) it.copy(status = DownloadStatus.WAITING, speedBps = 0, placeInQueue = null) else it }
            liveConnections.remove(item.id)?.close() // after the status change, so the receiver doesn't report a failure
        }
    }

    /** Puts failed downloads back in the queue when their retry time has come. */
    internal fun retryDue() {
        if (!client.isLoggedIn) return
        val time = now()
        _items.value.filter { it.status == DownloadStatus.FAILED && it.retryAt != null && it.retryAt <= time }.forEach { due ->
            mutate(due.id) {
                if (it.status != DownloadStatus.FAILED) it
                else it.copy(status = DownloadStatus.WAITING, error = null, retryAt = null, speedBps = 0, placeInQueue = null)
            }
        }
    }

    /**
     * Checks the downloads that wait in a user's queue. An uploader that restarted has lost its
     * queue and would never send the file, so each one is asked for its place first. A download
     * that gets no answer is requested again. When the user can't be reached at all, its downloads
     * fail and are retried later ([RetryPolicy]).
     */
    internal fun requeueQueued() {
        if (!client.isLoggedIn) return
        _items.value.filter { it.status == DownloadStatus.QUEUED }.groupBy { it.username }.forEach { (user, list) ->
            scope.launch(Dispatchers.IO) {
                fun stillQueued(item: DownloadItem) = get(item.id)?.status == DownloadStatus.QUEUED
                val asked = System.nanoTime()
                try {
                    for (item in list) if (stillQueued(item)) client.requestPlaceInQueue(user, item.filename)
                    delay(placeReplyWaitMs)
                    for (item in list) {
                        val reply = placeReplies[item.id]
                        if (!stillQueued(item) || (reply != null && reply - asked >= 0)) continue
                        client.queueDownload(user, item.filename)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // One failed connection is enough: don't dial the user once per file.
                    AppLog.w("Could not reach $user about queued downloads", e.cause ?: e)
                    list.forEach { fail(it.id, "$user went offline", retry = true, only = DownloadStatus.QUEUED) }
                }
            }
        }
    }

    private suspend fun onPeerEvent(e: PeerEvent) {
        when (e) {
            is PeerEvent.UploadOffer -> {
                val item = _items.value.firstOrNull {
                    it.username == e.username && it.filename == e.filename &&
                        it.status.active && it.status != DownloadStatus.DOWNLOADING
                }
                if (item == null) {
                    answer(e, allowed = false)
                    return
                }
                val missing = spaceShortfall(item, e.size, copiedOnSameStorage(settings.current().downloadTreeUri))
                if (missing != null) {
                    answer(e, allowed = false)
                    fail(item.id, "Not enough free space: ${Formatter.formatShortFileSize(context, missing)} more needed")
                    return
                }
                transferTokens[item.id] = e.username to e.token
                mutate(item.id) { it.copy(status = DownloadStatus.STARTING, size = e.size, placeInQueue = null) }
                startTimeouts[item.id] = scope.launch {
                    delay(START_TIMEOUT_MS)
                    fail(
                        item.id, "Peer could not open a file connection (both sides may be firewalled)",
                        retry = true, only = DownloadStatus.STARTING,
                    )
                }
                answer(e, allowed = true) {
                    fail(item.id, "Lost connection to ${e.username}", retry = true, only = DownloadStatus.STARTING)
                }
            }
            is PeerEvent.PlaceInQueue -> findActive(e.username, e.filename)?.let { item ->
                placeReplies[item.id] = System.nanoTime()
                mutate(item.id) { it.copy(placeInQueue = e.place) }
            }
            is PeerEvent.UploadDenied -> findActive(e.username, e.filename)?.let {
                fail(it.id, "Denied: ${e.reason}", retry = RetryPolicy.isTransientDenial(e.reason))
            }
            is PeerEvent.UploadFailed -> findActive(e.username, e.filename)?.let {
                if (it.status != DownloadStatus.DOWNLOADING) fail(it.id, "Upload failed on the user's side", retry = true)
            }
        }
    }

    /**
     * Answers an upload offer without holding up the events behind it: reaching the user again
     * can take half a minute, and events that pile up meanwhile would be dropped.
     */
    private fun answer(e: PeerEvent.UploadOffer, allowed: Boolean, onFailure: () -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            try {
                client.answerTransfer(e.username, e.token, allowed, if (allowed) null else "Cancelled")
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    private suspend fun onFileConnection(fc: FileConnection) {
        val id = transferTokens.entries.firstOrNull { it.value == fc.username to fc.transferToken }?.key ?: return
        val item = get(id)?.takeIf { it.status == DownloadStatus.STARTING } ?: return
        startTimeouts.remove(id)?.cancel()
        transferTokens.remove(id)
        placeReplies.remove(id)

        val part = partFile(item)
        var offset = if (part.exists()) part.length() else 0L
        if (offset > item.size) { part.delete(); offset = 0 }

        // Paused, cancelled, removed, or set back to waiting because the connection was lost.
        fun stopped() = get(id)?.status != DownloadStatus.DOWNLOADING

        liveConnections[id] = fc.connection
        try {
            try {
                fc.connection.socket.soTimeout = 60_000
                fc.sendOffset(offset)
                mutate(id) { it.copy(status = DownloadStatus.DOWNLOADING, bytes = offset, error = null) }
                receive(id, fc, part, offset, item.size)
            } catch (e: Exception) {
                if (stopped()) return
                // The partial file is kept, so a retry continues from here.
                val full = e is IOException && e.message?.contains("ENOSPC") == true
                val reason = when {
                    full -> "Storage is full"
                    e is EOFException -> "Connection closed by user"
                    else -> e.message ?: "Transfer interrupted"
                }
                fail(id, reason, retry = !full, madeProgress = part.length() > offset, only = DownloadStatus.DOWNLOADING)
                return
            }

            val imageFormat = ImageFormat.fromExtension(item.name.substringAfterLast('.', ""))
            if (imageFormat != null && !FileSaver.isRealImage(part, imageFormat)) {
                part.delete()
                fail(id, "Not a real image file, deleted for safety")
                return
            }
            val s = settings.current()
            val uri = try {
                saver.save(part, item.name, item.saveFolders, s)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Needs the user (folder access lost, storage full): trying again by itself would not help.
                if (!stopped()) fail(id, e.message ?: "Could not save the file")
                return
            }
            part.delete()
            mutate(id) {
                it.copy(
                    status = DownloadStatus.COMPLETED, bytes = item.size, speedBps = 0, savedUri = uri.toString(),
                    attempts = 0, retryAt = null,
                )
            }
            AppLog.i("Downloaded ${item.name} from ${item.username}")
            if (item.isFlac && s.checkFlac) get(id)?.let(::startCheck)
        } finally {
            liveConnections.remove(id)
        }
    }

    private fun receive(id: Long, fc: FileConnection, part: File, offset: Long, size: Long) {
        val input = fc.connection.input
        val buf = ByteArray(128 * 1024)
        var total = offset
        var lastTick = System.nanoTime()
        var lastBytes = total
        FileOutputStream(part, true).use { out ->
            while (total < size) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), size - total).toInt())
                if (n < 0) throw EOFException()
                out.write(buf, 0, n)
                total += n
                val now = System.nanoTime()
                if (now - lastTick > 500_000_000L) {
                    val speed = (total - lastBytes) * 1_000_000_000L / (now - lastTick)
                    val t = total
                    mutate(id, persist = false) { it.copy(bytes = t, speedBps = speed) }
                    lastTick = now; lastBytes = total
                }
            }
        }
    }

    /**
     * Marks a download as failed.
     *
     * @param retry the cause may pass by itself (user offline, connection dropped): try again later,
     *   after the waits in [RetryPolicy], until they are used up.
     * @param madeProgress bytes arrived before the failure, so earlier failed tries no longer count.
     * @param only fail only when the download is still in this state.
     */
    private fun fail(id: Long, reason: String, retry: Boolean = false, madeProgress: Boolean = false, only: DownloadStatus? = null) {
        // Read first: once the download shows as failed, a retry may already set new ones.
        val token = transferTokens[id]
        val timeout = startTimeouts[id]
        var failed: DownloadItem? = null
        mutate(id) {
            failed = null // the update can run more than once
            if (only != null && it.status != only) return@mutate it
            val used = if (madeProgress) 0 else it.attempts
            val wait = if (retry) RetryPolicy.nextDelayMs(used) else null
            it.copy(
                status = DownloadStatus.FAILED, error = reason, speedBps = 0, placeInQueue = null,
                attempts = if (wait != null) used + 1 else used,
                retryAt = wait?.let { w -> now() + w },
            ).also { f -> failed = f }
        }
        val f = failed ?: return
        if (token != null) transferTokens.remove(id, token)
        if (timeout != null && startTimeouts.remove(id, timeout)) timeout.cancel()
        placeReplies.remove(id)
        AppLog.w("Download failed: ${f.username} ${f.name}: $reason" + if (f.retryAt != null) " (retry ${f.attempts} scheduled)" else "")
    }

    /**
     * Bytes missing to receive [item], or null when there is room. Counts what the transfers
     * already running still need, and the moment at the end when the finished file exists twice.
     */
    private fun spaceShortfall(item: DownloadItem, size: Long, copiedOnSameStorage: Boolean): Long? {
        val others = _items.value
            .filter { it.id != item.id && (it.status == DownloadStatus.STARTING || it.status == DownloadStatus.DOWNLOADING) }
            .sumOf { (it.size - it.bytes).coerceAtLeast(0) }
        val mine = (size - partFile(item).length()).coerceAtLeast(0)
        val needed = others + mine + (if (copiedOnSameStorage) size else 0) + SPACE_MARGIN_BYTES
        return (needed - freeSpace()).takeIf { it > 0 }
    }

    private fun startCheck(item: DownloadItem) {
        val uri = Uri.parse(item.savedUri ?: return)
        checkJobs.remove(item.id)?.cancel()
        mutate(item.id) { it.copy(check = FileCheck(FileCheck.State.CHECKING, "Checking file…")) }
        checkJobs[item.id] = scope.launch(checkDispatcher) {
            val job = coroutineContext[Job]
            val result = try {
                val report = context.contentResolver.openInputStream(uri)?.use { input ->
                    FlacChecker.check(input, isCancelled = { job?.isActive == false })
                } ?: throw IOException("file is gone")
                toFileCheck(report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileCheck(FileCheck.State.WARNING, "Couldn't check the file: ${e.message ?: e.javaClass.simpleName}")
            }
            if (result.state != FileCheck.State.OK) AppLog.w("${item.name}: ${result.summary}")
            mutate(item.id) { it.copy(check = result) }
            checkJobs.remove(item.id, job)
        }
    }

    private fun get(id: Long) = _items.value.firstOrNull { it.id == id }

    private fun findActive(user: String, filename: String) =
        _items.value.firstOrNull { it.username == user && it.filename == filename && it.status.active }

    private fun partFile(item: DownloadItem) =
        File(partials, Messages.md5Hex(item.username + "\u0000" + item.filename) + ".part")

    private fun mutate(id: Long, persist: Boolean = true, f: (DownloadItem) -> DownloadItem) {
        var changedStatus = false
        var changedSaved = false
        _items.update { list ->
            list.map {
                if (it.id == id) {
                    f(it).also { n ->
                        changedStatus = n.status != it.status
                        changedSaved = n.check != it.check || n.retryAt != it.retryAt
                    }
                } else it
            }
        }
        if (persist && (changedStatus || changedSaved)) persist()
        if (changedStatus) schedule()
    }

    // ------------------------------------------------------------------ persistence

    /** Asks for the list to be saved soon. Never blocks: the write happens on an IO thread. */
    private fun persist() {
        saveRequests.trySend(Unit)
    }

    /** Writes the list to a new file and then swaps it in, so a crash mid-write keeps the old list. */
    private fun save() {
        val file = AtomicFile(store)
        var out: FileOutputStream? = null
        try {
            out = file.startWrite()
            out.write(toJson(_items.value).toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            out?.let(file::failWrite)
            AppLog.w("Could not save the download list", e)
        }
        _savedVersion.update { it + 1 }
    }

    private fun load(): List<DownloadItem> {
        val text = try {
            AtomicFile(store).readFully().decodeToString()
        } catch (_: FileNotFoundException) {
            return emptyList()
        } catch (e: IOException) {
            AppLog.w("Could not read the download list", e)
            return emptyList()
        }
        return try {
            fromJson(JSONArray(text))
        } catch (e: JSONException) {
            // Keep the unreadable file: the next save replaces the list.
            runCatching { store.copyTo(File(store.path + ".corrupt"), overwrite = true) }
            AppLog.w("The download list was unreadable; a copy was kept as ${store.name}.corrupt", e)
            emptyList()
        }
    }

    /**
     * Merges items from a backup. Entries already in the list (same user + file) are kept as they are;
     * restored in-flight entries come back as WAITING and are re-requested on login.
     */
    fun restore(items: List<DownloadItem>): Int {
        var added = 0
        _items.update { current ->
            val known = current.mapTo(HashSet()) { it.username to it.filename }
            val fresh = items.filter { (it.username to it.filename) !in known }
                .map { it.copy(id = ids.incrementAndGet(), speedBps = 0, placeInQueue = null) }
            added = fresh.size
            current + fresh
        }
        persist()
        schedule()
        return added
    }

    companion object {
        const val START_TIMEOUT_MS = 60_000L
        const val REQUEUE_INTERVAL_MS = 5 * 60_000L
        const val PLACE_REPLY_WAIT_MS = 30_000L
        const val RETRY_TICK_MS = 15_000L
        const val SAVE_DEBOUNCE_MS = 250L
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

        fun toJson(items: List<DownloadItem>): JSONArray = JSONArray().apply {
            items.forEach { i ->
                put(JSONObject().apply {
                    put("id", i.id); put("user", i.username); put("file", i.filename); put("size", i.size)
                    put("status", i.status.name); put("bytes", i.bytes)
                    i.error?.let { put("error", it) }; i.savedUri?.let { put("uri", it) }
                    i.check?.takeIf { it.state != FileCheck.State.CHECKING }?.let {
                        put("check", it.state.name); put("check_summary", it.summary)
                    }
                    i.baseFolder?.let { put("base", it) }
                    if (i.attempts > 0) put("attempts", i.attempts)
                    i.retryAt?.let { put("retry_at", it) }
                })
            }
        }

        fun fromJson(arr: JSONArray): List<DownloadItem> = (0 until arr.length()).mapNotNull { idx ->
            val o = arr.optJSONObject(idx) ?: return@mapNotNull null
            val status = runCatching { DownloadStatus.valueOf(o.getString("status")) }.getOrDefault(DownloadStatus.FAILED)
            runCatching {
                DownloadItem(
                    id = o.getLong("id"),
                    username = o.getString("user"),
                    filename = o.getString("file"),
                    size = o.getLong("size"),
                    // Anything in flight when the app stopped is re-requested on next login.
                    status = if (status.active) DownloadStatus.WAITING else status,
                    bytes = o.optLong("bytes"),
                    error = o.optString("error").takeIf { it.isNotEmpty() },
                    savedUri = o.optString("uri").takeIf { it.isNotEmpty() },
                    check = runCatching {
                        FileCheck(FileCheck.State.valueOf(o.getString("check")), o.getString("check_summary"))
                    }.getOrNull(),
                    baseFolder = o.optString("base").takeIf { it.isNotEmpty() },
                    attempts = o.optInt("attempts"),
                    retryAt = o.optLong("retry_at").takeIf { it > 0 && status == DownloadStatus.FAILED },
                )
            }.getOrNull()
        }
    }
}
