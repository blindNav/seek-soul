package dev.seeksoul.ui.browse

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.slsk.MediaKinds
import dev.seeksoul.slsk.SearchFile
import dev.seeksoul.slsk.ShareIndex
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BrowseUi(
    val user: String = "",
    val path: String = "",
    /** Full share list, or just the opened folder while the full list is still loading. */
    val index: ShareIndex? = null,
    val complete: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
)

class BrowseViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SeekSoulApp
    private val cache = object : LinkedHashMap<String, ShareIndex>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ShareIndex>?) = size > 3
    }
    private val history = ArrayDeque<String>()
    private var job: Job? = null

    private val _state = MutableStateFlow(BrowseUi())
    val state: StateFlow<BrowseUi> = _state.asStateFlow()

    val ignoredUsers: StateFlow<Set<String>> = app.settings.searchPrefs.map { it.ignoredUsers }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun setIgnored(user: String, ignored: Boolean) = viewModelScope.launch {
        app.settings.setUserIgnored(user, ignored)
        Toast.makeText(getApplication(), if (ignored) "Ignoring $user in search" else "No longer ignoring $user", Toast.LENGTH_SHORT).show()
    }

    val queuedKeys: StateFlow<Set<String>> = app.downloads.items
        .map { list -> list.mapTo(HashSet()) { "${it.username}\u0000${it.filename}" } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    fun open(user: String, path: String) {
        history.clear()
        val cached = cache[user]
        _state.value = BrowseUi(user, path, cached, complete = cached != null, loading = cached == null)
        if (cached == null) load(user, path)
    }

    fun retry() { val s = _state.value; load(s.user, s.path) }

    private fun load(user: String, path: String) {
        job?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        job = viewModelScope.launch {
            // Show the opened folder quickly, then the whole share when it arrives.
            val quick = launch {
                runCatching { app.client.folderContents(user, path) }.onFailure {
                    android.util.Log.w("SeekSoul", "Folder contents $user failed", it)
                }.onSuccess { contents ->
                    _state.update { if (it.user == user && !it.complete) it.copy(index = ShareIndex(user, contents)) else it }
                }
            }
            runCatching { app.client.browse(user) }
                .onSuccess { idx ->
                    quick.cancel()
                    cache[user] = idx
                    _state.update {
                        if (it.user != user) it else it.copy(index = idx, complete = true, loading = false, error = null)
                    }
                }
                .onFailure { e ->
                    android.util.Log.w("SeekSoul", "Browse $user failed", e)
                    quick.join()
                    _state.update {
                        if (it.user != user) it else it.copy(
                            loading = false,
                            error = if (it.index != null) "Couldn't get the rest of $user's folders" else "Couldn't browse $user (${e.message ?: e.javaClass.simpleName})",
                        )
                    }
                }
        }
    }

    fun navigate(path: String) {
        val current = _state.value.path
        if (path == current) return
        history.addLast(current)
        _state.update { it.copy(path = path) }
    }

    /** Goes back to the previous folder. Returns false when there is nothing to go back to. */
    fun back(): Boolean {
        val prev = history.removeLastOrNull() ?: return false
        _state.update { it.copy(path = prev) }
        return true
    }

    fun download(f: SearchFile) = app.downloads.enqueue(_state.value.user, f.filename, f.size)

    /** Queues the folder's music (and pictures, if enabled), optionally with everything below it. */
    fun downloadFolder(path: String, withSubfolders: Boolean) {
        val s = _state.value
        val idx = s.index ?: return
        viewModelScope.launch {
            val withImages = app.settings.current().folderImages
            val folders = if (withSubfolders) idx.folders.keys.filter { it == path || it.startsWith("$path\\") } else listOf(path)
            val files = folders.flatMap { idx.filesIn(it) }
                .filter { MediaKinds.isAudio(it) || (withImages && MediaKinds.isImage(it)) }
            val added = app.downloads.enqueueAll(s.user, files.map { it.filename to it.size }, baseFolder = path)
            Toast.makeText(getApplication(), "Queued $added file${if (added == 1) "" else "s"}", Toast.LENGTH_SHORT).show()
        }
    }
}
