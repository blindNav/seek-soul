package dev.seeksoul.ui.search

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.slsk.AudioFilter
import dev.seeksoul.slsk.AudioResult
import dev.seeksoul.slsk.FolderGroup
import dev.seeksoul.slsk.ResultProcessor
import dev.seeksoul.slsk.SortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue

data class SearchUi(
    val files: List<AudioResult> = emptyList(),
    val groups: List<FolderGroup> = emptyList(),
    val totalFiles: Int = 0,
    val totalUsers: Int = 0,
)

class SearchViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SeekSoulApp
    val connection = app.client.state

    val hasCredentials: StateFlow<Boolean> = app.settings.settings
        .map { it.username.isNotBlank() && it.password.isNotBlank() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val query = MutableStateFlow("")
    val filter = MutableStateFlow(AudioFilter())
    val sort = MutableStateFlow(SortOrder.QUALITY)
    val groupByFolder = MutableStateFlow(true)

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()
    private val _lastQuery = MutableStateFlow<String?>(null)
    val lastQuery: StateFlow<String?> = _lastQuery.asStateFlow()

    private val raw = MutableStateFlow<List<AudioResult>>(emptyList())
    private val pending = ConcurrentLinkedQueue<AudioResult>()
    @Volatile private var token: Int? = null
    private var spinnerJob: Job? = null

    val ui: StateFlow<SearchUi> = combine(raw, filter, sort, groupByFolder) { all, f, s, grouped ->
        val files = ResultProcessor.process(all, f, s)
        SearchUi(
            files = files,
            groups = if (grouped) ResultProcessor.group(files) else emptyList(),
            totalFiles = all.size,
            totalUsers = all.mapTo(HashSet()) { it.username }.size,
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUi())

    /** Keys ("user\0path") of files already in the download list. */
    val queuedKeys: StateFlow<Set<String>> = app.downloads.items
        .map { list -> list.mapTo(HashSet()) { "${it.username}\u0000${it.filename}" } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    init {
        viewModelScope.launch {
            app.client.searchResponses.collect { resp ->
                if (resp.token == token) pending.addAll(ResultProcessor.toAudioResults(resp))
            }
        }
        // Batch incoming results so filtering/sorting runs a few times per second, not per response.
        viewModelScope.launch {
            while (isActive) {
                delay(400)
                if (pending.isEmpty()) continue
                val batch = ArrayList<AudioResult>()
                while (true) batch += pending.poll() ?: break
                val room = MAX_RESULTS - raw.value.size
                if (room > 0) raw.value = raw.value + batch.take(room)
            }
        }
    }

    fun search() {
        val q = query.value.trim()
        if (q.length < 2 || !app.client.isLoggedIn) return
        token?.let(app.client::stopSearch)
        pending.clear()
        raw.value = emptyList()
        _lastQuery.value = q
        token = runCatching { app.client.search(q) }.getOrNull()
        _searching.value = token != null
        spinnerJob?.cancel()
        spinnerJob = viewModelScope.launch { delay(SEARCH_SPINNER_MS); _searching.value = false }
    }

    fun clear() {
        token?.let(app.client::stopSearch)
        token = null
        pending.clear()
        raw.value = emptyList()
        query.value = ""
        _lastQuery.value = null
        _searching.value = false
    }

    fun download(r: AudioResult) = app.downloads.enqueue(r.username, r.file.filename, r.file.size)

    fun downloadFolder(g: FolderGroup) = g.files.forEach(::download)

    fun connect() = viewModelScope.launch { app.connect() }

    companion object {
        const val MAX_RESULTS = 25_000
        const val SEARCH_SPINNER_MS = 25_000L
    }
}
