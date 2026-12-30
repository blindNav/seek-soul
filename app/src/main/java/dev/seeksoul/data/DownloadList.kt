package dev.seeksoul.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/**
 * The download list, and the only place that changes it.
 *
 * A status changes through [transition], which applies only when the download is still in one of
 * the expected states: a pause, a cancel or a lost connection can't be overwritten by work that
 * started before it (a file connection arriving, a save finishing).
 *
 * Live progress is kept apart, per download ([progressOf]): a running transfer reports twice a
 * second, and rebuilding and re-sending the whole list each time made every screen that shows
 * part of it redraw.
 */
internal class DownloadList(initial: List<DownloadItem>, scope: CoroutineScope) {
    private val _items = MutableStateFlow(initial)
    val items: StateFlow<List<DownloadItem>> = _items.asStateFlow()

    /** Runs after a change worth saving. */
    @Volatile var onSave: () -> Unit = {}
    /** Runs after a download's status changed (the next waiting one may start). */
    @Volatile var onStatusChange: () -> Unit = {}

    val value: List<DownloadItem> get() = _items.value

    fun get(id: Long): DownloadItem? = _items.value.firstOrNull { it.id == id }

    fun findActive(user: String, filename: String): DownloadItem? =
        _items.value.firstOrNull { it.username == user && it.filename == filename && it.status.active }

    /** Changes the list as a whole (add, remove, reorder). Saving and scheduling are up to the caller. */
    fun update(f: (List<DownloadItem>) -> List<DownloadItem>) = _items.update(f)

    /**
     * Changes download [id] with [f]. Returns the changed item, or null when there is no such
     * download or [f] returned it unchanged.
     */
    fun mutate(id: Long, persist: Boolean = true, f: (DownloadItem) -> DownloadItem): DownloadItem? {
        var before: DownloadItem? = null
        var after: DownloadItem? = null
        _items.update { list ->
            before = null; after = null // the update can run more than once
            val i = list.indexOfFirst { it.id == id }
            if (i < 0) return@update list
            val old = list[i]
            val base = withLiveBytes(old)
            val new = f(base)
            if (new === base) return@update list
            before = old
            after = new
            list.toMutableList().also { it[i] = new }
        }
        val old = before ?: return null
        val new = after!!
        val statusChanged = new.status != old.status
        if (statusChanged) followStatus(old, new)
        if (persist && (statusChanged || new.check != old.check || new.retryAt != old.retryAt)) onSave()
        if (statusChanged) onStatusChange()
        return new
    }

    /** Applies [f] only while download [id] is in one of the states [from]. Returns the changed item, or null. */
    fun transition(id: Long, vararg from: DownloadStatus, f: (DownloadItem) -> DownloadItem): DownloadItem? =
        mutate(id) { if (it.status in from) f(it) else it }

    /**
     * Like [transition] for every download in one of the states [from], as one change of the list:
     * it is saved and scheduled once, after all of them have changed. Returns the changed items.
     */
    fun transitionAll(from: Set<DownloadStatus>, f: (DownloadItem) -> DownloadItem): List<DownloadItem> {
        val changed = ArrayList<Pair<DownloadItem, DownloadItem>>()
        _items.update { list ->
            changed.clear() // the update can run more than once
            val next = list.map { old ->
                if (old.status !in from) old else f(withLiveBytes(old)).also { changed += old to it }
            }
            if (changed.isEmpty()) list else next
        }
        if (changed.isEmpty()) return emptyList()
        for ((old, new) in changed) if (new.status != old.status) followStatus(old, new)
        onSave()
        onStatusChange()
        return changed.map { it.second }
    }

    /** Starts or ends the live progress of a download whose status changed. */
    private fun followStatus(old: DownloadItem, new: DownloadItem) {
        if (old.status == DownloadStatus.DOWNLOADING) progress.remove(old.id)
        if (new.status == DownloadStatus.DOWNLOADING) {
            // Reuses an entry the screen may already hold (it can ask as soon as the list changes).
            progress.compute(new.id) { _, cur ->
                cur?.also { it.value = DownloadProgress(new.bytes, 0) } ?: MutableStateFlow(DownloadProgress(new.bytes, 0))
            }
        }
    }

    // ------------------------------------------------------------------ progress

    private val progress = ConcurrentHashMap<Long, MutableStateFlow<DownloadProgress>>()
    private val _progressTicks = MutableStateFlow(0L)
    /** Changes whenever any transfer reports progress. */
    val progressTicks: StateFlow<Long> = _progressTicks.asStateFlow()

    /** Live progress of a running transfer; for any other download, a fixed value. */
    fun progressOf(id: Long): StateFlow<DownloadProgress> {
        progress[id]?.let { return it }
        val item = get(id)
        val start = DownloadProgress(item?.bytes ?: 0, 0)
        return if (item?.status == DownloadStatus.DOWNLOADING) {
            progress.computeIfAbsent(id) { MutableStateFlow(start) }
        } else {
            MutableStateFlow(start) // not kept: nothing will update it
        }
    }

    /** Called by a running transfer; ignored once its download has stopped or was removed. */
    fun setProgress(id: Long, bytes: Long, speedBps: Long) {
        val flow = progress[id] ?: return
        flow.value = DownloadProgress(bytes, speedBps)
        _progressTicks.update { it + 1 }
    }

    /** Bytes received so far: live while downloading, else what the item says. */
    fun bytesNow(item: DownloadItem): Long =
        if (item.status == DownloadStatus.DOWNLOADING) progress[item.id]?.value?.bytes ?: item.bytes else item.bytes

    /** The list with live progress folded in, for saving and backups. */
    fun snapshot(): List<DownloadItem> = _items.value.map(::withLiveBytes)

    fun forgetProgress(id: Long) {
        progress.remove(id)
    }

    /** A download leaving "downloading" keeps the bytes it had received. */
    private fun withLiveBytes(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.DOWNLOADING) return item
        val live = progress[item.id]?.value ?: return item
        return if (live.bytes == item.bytes) item else item.copy(bytes = live.bytes)
    }

    // ------------------------------------------------------------------ views

    /** Keys ("user\0path") of every file in the list; changes only when files are added or removed. */
    val keys: StateFlow<Set<String>> = items.map { list -> list.mapTo(HashSet(list.size * 2)) { it.key } }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, initial.mapTo(HashSet()) { it.key })

    /** How many downloads are in flight or waiting. */
    val activeCount: StateFlow<Int> = items.map { list -> list.count { it.status.active } }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, initial.count { it.status.active })
}
