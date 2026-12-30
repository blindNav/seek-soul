package dev.seeksoul.ui.search

import android.app.Application
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.seeksoul.SeekSoulApp
import dev.seeksoul.data.SearchPrefs
import dev.seeksoul.slsk.AudioFilter
import dev.seeksoul.slsk.FilterCodec
import dev.seeksoul.slsk.FilterPreset
import dev.seeksoul.slsk.HideRules
import dev.seeksoul.slsk.PresetKind
import dev.seeksoul.slsk.AudioResult
import dev.seeksoul.slsk.FileFilter
import dev.seeksoul.slsk.FileResult
import dev.seeksoul.slsk.FolderGroup
import dev.seeksoul.slsk.ImageFilter
import dev.seeksoul.slsk.ImageResult
import dev.seeksoul.slsk.MediaKinds
import dev.seeksoul.slsk.ResultProcessor
import dev.seeksoul.slsk.SearchFile
import dev.seeksoul.slsk.SortOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentLinkedQueue

enum class SearchTab { MUSIC, IMAGES, FILES }

data class SearchUi(
    val files: List<AudioResult> = emptyList(),
    val groups: List<FolderGroup> = emptyList(),
    /** Folders hidden because their name doesn't contain the search words (folder mode only). */
    val hiddenGroups: Int = 0,
    val totalFiles: Int = 0,
    val totalUsers: Int = 0,
    /** Results matching the server's excluded phrases / from ignored users (shown or not, see [HideRules]). */
    val banned: Int = 0,
    val ignored: Int = 0,
)

/** How many results each tab has (before filters), for the tab titles. */
data class TabCounts(val music: Int = 0, val images: Int = 0, val files: Int = 0)

data class ImageUi(val files: List<ImageResult> = emptyList(), val total: Int = 0, val banned: Int = 0, val ignored: Int = 0)

data class FilesUi(
    val files: List<FileResult> = emptyList(),
    val total: Int = 0,
    /** Most common extensions in the results, for quick type chips. */
    val topExtensions: List<String> = emptyList(),
    val banned: Int = 0,
    val ignored: Int = 0,
)

class SearchViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as SeekSoulApp
    val connection = app.client.state

    val hasCredentials: StateFlow<Boolean> = app.settings.settings
        .map { it.username.isNotBlank() && it.password.isNotBlank() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val tab = MutableStateFlow(SearchTab.MUSIC)
    val query = MutableStateFlow("")
    val filter = MutableStateFlow(AudioFilter())
    val sort = MutableStateFlow(SortOrder.QUALITY)
    val groupByFolder = MutableStateFlow(true)
    /** Folder mode: only keep folders whose own path contains the search words. */
    val folderNameMatch = MutableStateFlow(true)
    val imageFilter = MutableStateFlow(ImageFilter())
    val imageSort = MutableStateFlow(SortOrder.SIZE_DESC)
    val fileFilter = MutableStateFlow(FileFilter())
    val fileSort = MutableStateFlow(SortOrder.SIZE_DESC)
    /** The All files tab's warning was accepted (asked again each time the app starts). */
    val filesWarningAccepted = MutableStateFlow(false)
    /** Show results the server asked to hide / results from ignored users. Not saved. */
    val showBanned = MutableStateFlow(false)
    val showIgnored = MutableStateFlow(false)

    val prefs: StateFlow<SearchPrefs> = app.settings.searchPrefs
        .stateIn(viewModelScope, SharingStarted.Eagerly, SearchPrefs())

    private val rules: Flow<HideRules> = combine(
        app.client.excludedPhrases, prefs.map { it.ignoredUsers }.distinctUntilChanged(), showBanned, showIgnored,
    ) { phrases, ignored, sb, si -> HideRules(phrases, ignored, sb, si) }

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching.asStateFlow()
    private val _lastQuery = MutableStateFlow<String?>(null)
    val lastQuery: StateFlow<String?> = _lastQuery.asStateFlow()

    private val raw = UniqueResults<AudioResult>(MAX_RESULTS) { it.key }
    private val rawImages = UniqueResults<ImageResult>(MAX_RESULTS) { it.key }
    private val rawFiles = UniqueResults<FileResult>(MAX_RESULTS) { it.key }

    private val _wholeFolders = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    /**
     * Folders whose user sent the whole listing ([FolderGroup.key] -> keys of the files "All" takes).
     * Search results alone can't tell that a folder is complete: they hold only the matching files.
     */
    val wholeFolders: StateFlow<Map<String, List<String>>> = _wholeFolders.asStateFlow()

    /** One response, already converted for the three tabs, tagged with its search. */
    private class Batch(val token: Int, val audio: List<AudioResult>, val images: List<ImageResult>, val files: List<FileResult>)
    private val pending = ConcurrentLinkedQueue<Batch>()
    /** Wakes the batcher when responses are waiting. */
    private val arrived = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var token: Int? = null
    private var spinnerJob: Job? = null

    private data class MusicView(val grouped: Boolean, val nameMatch: Boolean, val q: String?)

    val ui: StateFlow<SearchUi> = combine(
        raw.items, filter, sort,
        combine(groupByFolder, folderNameMatch, lastQuery) { g, n, q -> MusicView(g, n, q) },
        rules,
    ) { all, f, s, view, rules ->
        val visible = rules.apply(all, { it.username }, { it.file.filename })
        val files = ResultProcessor.process(visible.items, f, s)
        val allGroups = if (view.grouped) ResultProcessor.group(files) else emptyList()
        val groups = if (view.grouped && view.nameMatch && view.q != null) {
            allGroups.filter { MediaKinds.folderMatchesQuery(it.folder, view.q) }
        } else allGroups
        SearchUi(
            files = files,
            groups = groups,
            hiddenGroups = allGroups.size - groups.size,
            totalFiles = all.size,
            totalUsers = all.mapTo(HashSet()) { it.username }.size,
            banned = visible.banned,
            ignored = visible.ignored,
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUi())

    val images: StateFlow<ImageUi> = combine(rawImages.items, imageFilter, imageSort, rules) { all, f, s, rules ->
        val visible = rules.apply(all, { it.username }, { it.file.filename })
        ImageUi(visible.items.filter(f::matches).sortedWith(MediaKinds.comparator(s)), all.size, visible.banned, visible.ignored)
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ImageUi())

    val files: StateFlow<FilesUi> = combine(rawFiles.items, fileFilter, fileSort, rules) { all, f, s, rules ->
        val visible = rules.apply(all, { it.username }, { it.file.filename })
        FilesUi(
            files = visible.items.filter(f::matches).sortedWith(MediaKinds.comparator(s)),
            total = all.size,
            topExtensions = MediaKinds.topExtensions(visible.items, TOP_EXTENSIONS),
            banned = visible.banned,
            ignored = visible.ignored,
        )
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), FilesUi())

    /** Keys ("user\0path") of files already in the download list. */
    /** Result counts for the tab titles: cheap, unlike the filtered lists of the tabs not shown. */
    val counts: StateFlow<TabCounts> = combine(raw.items, rawImages.items, rawFiles.items) { a, i, f -> TabCounts(a.size, i.size, f.size) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TabCounts())

    /** Keys ("user\0path") of files already in the download list. */
    val queuedKeys: StateFlow<Set<String>> get() = app.downloads.keys

    init {
        // Responses are converted off the main thread: a popular search brings hundreds in a few seconds.
        viewModelScope.launch(Dispatchers.Default) {
            app.client.searchResponses.collect { resp ->
                if (resp.token != token) return@collect
                pending += Batch(resp.token, ResultProcessor.toAudioResults(resp), MediaKinds.toImageResults(resp), MediaKinds.toFileResults(resp))
                arrived.trySend(Unit)
            }
        }
        // Batch incoming results so filtering/sorting runs a few times per second, not per response,
        // and not at all while nothing arrives.
        viewModelScope.launch {
            for (signal in arrived) {
                delay(BATCH_MS)
                drain()
            }
        }
    }

    /** Moves waiting responses of the current search into the result lists. */
    private fun drain() {
        val current = token
        val audio = ArrayList<AudioResult>()
        val images = ArrayList<ImageResult>()
        val files = ArrayList<FileResult>()
        while (true) {
            val b = pending.poll() ?: break
            if (b.token != current) continue // from a search that was replaced meanwhile
            audio += b.audio; images += b.images; files += b.files
        }
        raw.add(audio)
        rawImages.add(images)
        rawFiles.add(files)
    }

    private fun clearResults() {
        pending.clear()
        raw.clear(); rawImages.clear(); rawFiles.clear()
    }

    fun search() {
        val q = query.value.trim()
        if (q.length < 2 || !app.client.isLoggedIn) return
        token?.let(app.client::stopSearch)
        clearResults()
        fileFilter.value = fileFilter.value.copy(extension = null)
        _lastQuery.value = q
        viewModelScope.launch { app.settings.addSearchHistory(q) }
        token = runCatching { app.client.search(q) }.getOrNull()
        _searching.value = token != null
        spinnerJob?.cancel()
        spinnerJob = viewModelScope.launch { delay(SEARCH_SPINNER_MS); _searching.value = false }
    }

    fun clear() {
        token?.let(app.client::stopSearch)
        token = null
        clearResults()
        fileFilter.value = fileFilter.value.copy(extension = null)
        query.value = ""
        _lastQuery.value = null
        _searching.value = false
    }

    fun download(r: AudioResult) = app.downloads.enqueue(r.username, r.file.filename, r.file.size)
    fun download(r: ImageResult) = app.downloads.enqueue(r.username, r.file.filename, r.file.size)
    fun download(r: FileResult) = app.downloads.enqueue(r.username, r.file.filename, r.file.size)

    /**
     * Downloads the whole remote folder (not only the files that matched the search), including
     * its subfolders (CD1, CD2, Scans...) and, if enabled, its pictures.
     */
    fun downloadFolder(g: FolderGroup) {
        val ctx = getApplication<Application>()
        Toast.makeText(ctx, "Asking ${g.username} for the whole folder…", Toast.LENGTH_SHORT).show()
        viewModelScope.launch {
            val withImages = app.settings.current().folderImages
            val all = runCatching { app.client.folderContents(g.username, g.folder) }.getOrNull()
                ?.filterKeys { it == g.folder || it.startsWith(g.folder + "\\") }
                ?.values?.flatten()
            val files = all?.filter { MediaKinds.isAudio(it) || (withImages && MediaKinds.isImage(it)) }
            val message = if (!files.isNullOrEmpty()) {
                val added = queue(g.username, files, g.folder)
                _wholeFolders.update { it + (g.key to files.map { f -> "${g.username}\u0000${f.filename}" }) }
                "Queued $added file${if (added == 1) "" else "s"} from ${g.name}"
            } else {
                val added = queue(g.username, g.files.map { it.file }, g.folder)
                "Couldn't list the whole folder; queued $added matching track${if (added == 1) "" else "s"}"
            }
            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
        }
    }

    /** [folder] is the folder the user asked for, so its subfolders are saved below one album folder. */
    private fun queue(user: String, files: List<SearchFile>, folder: String) =
        app.downloads.enqueueAll(user, files.map { it.filename to it.size }, baseFolder = folder)

    fun connect() = viewModelScope.launch { app.connect() }

    fun searchFromHistory(q: String) {
        query.value = q
        search()
    }
    fun removeHistory(q: String) = viewModelScope.launch { app.settings.removeSearchHistory(q) }
    fun clearHistory() = viewModelScope.launch { app.settings.clearSearchHistory() }

    fun setUserIgnored(username: String, ignored: Boolean) = viewModelScope.launch {
        app.settings.setUserIgnored(username, ignored)
        val ctx = getApplication<Application>()
        Toast.makeText(ctx, if (ignored) "Ignoring $username" else "No longer ignoring $username", Toast.LENGTH_SHORT).show()
    }

    /** The current filter of [kind]'s tab, encoded for a preset. */
    private fun currentFilter(kind: PresetKind): String = when (kind) {
        PresetKind.AUDIO -> FilterCodec.encode(filter.value)
        PresetKind.IMAGE -> FilterCodec.encode(imageFilter.value)
        PresetKind.FILES -> FilterCodec.encode(fileFilter.value)
    }

    fun savePreset(kind: PresetKind, name: String) = viewModelScope.launch {
        app.settings.savePreset(FilterPreset(name.trim(), kind, currentFilter(kind)))
    }
    fun deletePreset(p: FilterPreset) = viewModelScope.launch { app.settings.deletePreset(p) }

    fun applyPreset(p: FilterPreset) {
        when (p.kind) {
            PresetKind.AUDIO -> filter.value = FilterCodec.decodeAudio(p.filter)
            PresetKind.IMAGE -> imageFilter.value = FilterCodec.decodeImage(p.filter)
            PresetKind.FILES -> fileFilter.value = FilterCodec.decodeFiles(p.filter)
        }
    }

    /** True when the tab's current filter equals [p] (shown as selected). */
    fun isApplied(p: FilterPreset): Boolean = currentFilter(p.kind) == p.filter

    companion object {
        const val MAX_RESULTS = 25_000
        const val BATCH_MS = 400L
        const val SEARCH_SPINNER_MS = 25_000L
        const val TOP_EXTENSIONS = 8
    }
}
