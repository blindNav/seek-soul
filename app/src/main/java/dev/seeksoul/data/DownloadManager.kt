package dev.seeksoul.data

import android.content.Context
import android.net.Uri
import dev.seeksoul.slsk.Connection
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.FileConnection
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.Messages
import dev.seeksoul.slsk.PeerEvent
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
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
) {
    /** In the user's queue: waiting, in progress or paused. */
    val inQueue: Boolean get() = status.active || status == DownloadStatus.PAUSED
    /** Uses one of the "downloads at once" slots. */
    val inFlight: Boolean get() = status.active && status != DownloadStatus.WAITING
    val isFlac: Boolean get() = name.endsWith(".flac", ignoreCase = true)
    val name: String get() = filename.substringAfterLast('\\').substringAfterLast('/')
    val folderName: String get() = filename.substringBeforeLast('\\', "").substringAfterLast('\\')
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
) {
    private val ids = AtomicLong(System.currentTimeMillis())

    /** Emits after every change worth saving (status changes, adds, removes); used for auto-sync. */
    private val _savedVersion = MutableStateFlow(0L)
    val savedVersion: StateFlow<Long> = _savedVersion.asStateFlow()

    private val _items = MutableStateFlow(load())
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    private val transferTokens = ConcurrentHashMap<Long, Pair<String, Int>>()
    private val contactJobs = ConcurrentHashMap<Long, Job>()
    private val startTimeouts = ConcurrentHashMap<Long, Job>()
    private val liveConnections = ConcurrentHashMap<Long, Connection>()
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
                if (state is ConnectionState.LoggedIn) schedule()
                else if (state !is ConnectionState.Connecting) pauseActive()
            }
        }
        scope.launch {
            settings.settings.map { it.maxActiveDownloads }.distinctUntilChanged().collect {
                maxActive = it
                schedule()
            }
        }
        // A check interrupted by the app closing is simply dropped; "Check file" runs it again.
        _items.update { list -> list.map { if (it.check?.state == FileCheck.State.CHECKING) it.copy(check = null) else it } }
    }

    fun enqueue(username: String, filename: String, size: Long) {
        val existing = _items.value.firstOrNull { it.username == username && it.filename == filename }
        if (existing != null) {
            if (!existing.status.active && existing.status != DownloadStatus.COMPLETED) retry(existing.id)
            return
        }
        val item = DownloadItem(ids.incrementAndGet(), username, filename, size, DownloadStatus.WAITING)
        _items.update { it + item }
        persist()
        schedule()
    }

    /** Queues several files at once (e.g. a whole folder). Returns how many were newly added. */
    fun enqueueAll(username: String, files: List<Pair<String, Long>>): Int {
        val before = _items.value.size
        files.forEach { (name, size) -> enqueue(username, name, size) }
        return _items.value.size - before
    }

    fun retry(id: Long) {
        mutate(id) { it.copy(status = DownloadStatus.WAITING, error = null, speedBps = 0, placeInQueue = null, check = null) }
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
        mutate(id) { it.copy(status = DownloadStatus.CANCELLED, speedBps = 0) }
        contactJobs.remove(id)?.cancel()
        startTimeouts.remove(id)?.cancel()
        checkJobs.remove(id)?.cancel()
        liveConnections.remove(id)?.close()
        transferTokens.remove(id)
        get(id)?.let { partFile(it).delete() }
    }

    fun remove(id: Long) {
        val item = get(id) ?: return
        if (item.status.active) cancel(id)
        checkJobs.remove(id)?.cancel()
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

    private fun request(id: Long) {
        contactJobs.remove(id)?.cancel()
        if (!client.isLoggedIn) return // stays WAITING; resumed on login
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val item = get(id) ?: return@launch
            mutate(id) { it.copy(status = DownloadStatus.CONNECTING) }
            try {
                client.queueDownload(item.username, item.filename)
                mutate(id) { if (it.status == DownloadStatus.CONNECTING) it.copy(status = DownloadStatus.QUEUED) else it }
                delay(3_000)
                runCatching { client.requestPlaceInQueue(item.username, item.filename) }
            } catch (e: CancellationException) {
                throw e // replaced by a newer request or shut down: not the user's fault
            } catch (e: Exception) {
                AppLog.w("Could not reach ${item.username}", e.cause ?: e)
                mutate(id) {
                    if (it.status == DownloadStatus.CONNECTING) {
                        it.copy(status = DownloadStatus.FAILED, error = "${item.username} is offline or unreachable")
                    } else it
                }
            }
        }
        contactJobs[id] = job
        job.invokeOnCompletion { contactJobs.remove(id, job) }
        job.start()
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
        var busy = list.count { it.inFlight || (it.status == DownloadStatus.WAITING && contactJobs[it.id]?.isActive == true) }
        for (item in list) {
            if (item.status != DownloadStatus.WAITING || contactJobs[item.id]?.isActive == true) continue
            if (limit > 0 && busy >= limit) break
            request(item.id)
            busy++
        }
    }

    private fun pauseActive() {
        _items.value.filter { it.status.active && it.status != DownloadStatus.WAITING }.forEach { item ->
            liveConnections.remove(item.id)?.close()
            mutate(item.id) { it.copy(status = DownloadStatus.WAITING, speedBps = 0) }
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
                    runCatching { client.answerTransfer(e.username, e.token, false, "Cancelled") }
                    return
                }
                transferTokens[item.id] = e.username to e.token
                mutate(item.id) { it.copy(status = DownloadStatus.STARTING, size = e.size, placeInQueue = null) }
                runCatching { client.answerTransfer(e.username, e.token, true) }.onFailure {
                    fail(item.id, "Lost connection to ${e.username}")
                    return
                }
                startTimeouts[item.id] = scope.launch {
                    delay(START_TIMEOUT_MS)
                    if (get(item.id)?.status == DownloadStatus.STARTING) {
                        fail(item.id, "Peer could not open a file connection (both sides may be firewalled)")
                    }
                }
            }
            is PeerEvent.PlaceInQueue -> findActive(e.username, e.filename)?.let { item ->
                mutate(item.id) { it.copy(placeInQueue = e.place) }
            }
            is PeerEvent.UploadDenied -> findActive(e.username, e.filename)?.let { fail(it.id, "Denied: ${e.reason}") }
            is PeerEvent.UploadFailed -> findActive(e.username, e.filename)?.let {
                if (it.status != DownloadStatus.DOWNLOADING) fail(it.id, "Upload failed on the user's side")
            }
        }
    }

    private suspend fun onFileConnection(fc: FileConnection) {
        val id = transferTokens.entries.firstOrNull { it.value == fc.username to fc.transferToken }?.key ?: return
        val item = get(id)?.takeIf { it.status == DownloadStatus.STARTING } ?: return
        startTimeouts.remove(id)?.cancel()
        transferTokens.remove(id)

        val part = partFile(item)
        var offset = if (part.exists()) part.length() else 0L
        if (offset > item.size) { part.delete(); offset = 0 }

        liveConnections[id] = fc.connection
        try {
            fc.connection.socket.soTimeout = 60_000
            fc.sendOffset(offset)
            mutate(id) { it.copy(status = DownloadStatus.DOWNLOADING, bytes = offset, error = null) }
            receive(id, fc, part, offset, item.size)

            val imageFormat = ImageFormat.fromExtension(item.name.substringAfterLast('.', ""))
            if (imageFormat != null && !FileSaver.isRealImage(part, imageFormat)) {
                part.delete()
                throw IOException("Not a real image file, deleted for safety")
            }
            val s = settings.current()
            val uri = saver.save(part, item.name, item.folderName, s)
            part.delete()
            mutate(id) { it.copy(status = DownloadStatus.COMPLETED, bytes = item.size, speedBps = 0, savedUri = uri.toString()) }
            AppLog.i("Downloaded ${item.name} from ${item.username}")
            if (item.isFlac && s.checkFlac) get(id)?.let(::startCheck)
        } catch (e: Exception) {
            val now = get(id)?.status
            if (now != DownloadStatus.CANCELLED && now != DownloadStatus.PAUSED) {
                fail(id, if (e is EOFException) "Connection closed by user" else (e.message ?: "Transfer interrupted"))
            }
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

    private fun fail(id: Long, reason: String) {
        get(id)?.let { AppLog.w("Download failed: ${it.username} ${it.name}: $reason") }
        transferTokens.remove(id)
        startTimeouts.remove(id)?.cancel()
        mutate(id) { it.copy(status = DownloadStatus.FAILED, error = reason, speedBps = 0) }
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
        var changedCheck = false
        _items.update { list ->
            list.map {
                if (it.id == id) f(it).also { n -> changedStatus = n.status != it.status; changedCheck = n.check != it.check } else it
            }
        }
        if (persist && (changedStatus || changedCheck)) persist()
        if (changedStatus) schedule()
    }

    // ------------------------------------------------------------------ persistence

    @Synchronized
    private fun persist() {
        runCatching { store.writeText(toJson(_items.value).toString()) }
        _savedVersion.update { it + 1 }
    }

    private fun load(): List<DownloadItem> = runCatching { fromJson(JSONArray(store.readText())) }.getOrDefault(emptyList())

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
                )
            }.getOrNull()
        }
    }
}
