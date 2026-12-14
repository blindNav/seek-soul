package dev.seeksoul.data

import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException

/** Saves the download list to [file]: off the caller's thread, and a burst of changes is one write. */
internal class DownloadStore(private val file: File, private val scope: CoroutineScope) {
    private val _savedVersion = MutableStateFlow(0L)
    /** Changes after every save of the list; used for auto-sync. */
    val savedVersion: StateFlow<Long> = _savedVersion.asStateFlow()

    /** One pending "save the list" request; more requests while it waits change nothing. */
    private val requests = Channel<Unit>(Channel.CONFLATED)

    fun start(snapshot: () -> List<DownloadItem>) {
        scope.launch(Dispatchers.IO) {
            for (request in requests) {
                save(snapshot())
                delay(SAVE_DEBOUNCE_MS)
            }
        }
    }

    /** Asks for the list to be saved soon. Never blocks. */
    fun requestSave() {
        requests.trySend(Unit)
    }

    /** Writes the list to a new file and then swaps it in, so a crash mid-write keeps the old list. */
    private fun save(items: List<DownloadItem>) {
        val atomic = AtomicFile(file)
        var out: FileOutputStream? = null
        try {
            out = atomic.startWrite()
            out.write(toJson(items).toString().toByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            out?.let(atomic::failWrite)
            AppLog.w("Could not save the download list", e)
        }
        _savedVersion.update { it + 1 }
    }

    fun load(): List<DownloadItem> {
        val text = try {
            AtomicFile(file).readFully().decodeToString()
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
            runCatching { file.copyTo(File(file.path + ".corrupt"), overwrite = true) }
            AppLog.w("The download list was unreadable; a copy was kept as ${file.name}.corrupt", e)
            emptyList()
        }
    }

    companion object {
        const val SAVE_DEBOUNCE_MS = 250L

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
