package dev.seeksoul.data

import dev.seeksoul.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class ReleaseInfo(
    val version: String,
    val title: String,
    val notes: String,
    val pageUrl: String,
    val apkUrl: String?,
    val apkSize: Long?,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val latest: String) : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/**
 * Checks the project's GitHub Releases for a newer version. Only reads public release data from
 * api.github.com; downloading and installing the APK is left to the user (browser + installer).
 */
class UpdateChecker(private val settings: SettingsRepository) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Checks at most once a day, if automatic checks are on. */
    suspend fun checkIfDue() {
        val s = settings.current()
        if (!s.autoCheckUpdates) return
        if (System.currentTimeMillis() - (s.lastUpdateCheck ?: 0) < DAY_MS) return
        check()
    }

    suspend fun check(): UpdateState {
        _state.value = UpdateState.Checking
        val result = runCatching { fetchLatest() }.fold(
            onSuccess = { rel ->
                settings.setLastUpdateCheck(System.currentTimeMillis())
                when {
                    rel == null -> UpdateState.Failed("No releases published yet")
                    isNewer(rel.version, BuildConfig.VERSION_NAME) -> UpdateState.Available(rel)
                    else -> UpdateState.UpToDate(rel.version)
                }
            },
            onFailure = { UpdateState.Failed("Couldn't check for updates: ${it.message ?: it.javaClass.simpleName}") },
        )
        if (result is UpdateState.Failed) AppLog.w(result.message) else AppLog.i("Update check: $result")
        _state.value = result
        return result
    }

    private suspend fun fetchLatest(): ReleaseInfo? = withContext(Dispatchers.IO) {
        val c = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000
            c.readTimeout = 15_000
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("User-Agent", "SeekSoul-Android")
            when (c.responseCode) {
                404 -> null
                200 -> parse(c.inputStream.use { it.readBytes().decodeToString() })
                else -> throw java.io.IOException("GitHub answered ${c.responseCode}")
            }
        } finally {
            c.disconnect()
        }
    }

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000

        fun parse(json: String): ReleaseInfo {
            val o = JSONObject(json)
            val assets = o.optJSONArray("assets")
            val apk = (0 until (assets?.length() ?: 0)).map { assets!!.getJSONObject(it) }
                .firstOrNull { it.optString("name").endsWith(".apk") }
            return ReleaseInfo(
                version = o.optString("tag_name").removePrefix("v"),
                title = o.optString("name").ifBlank { o.optString("tag_name") },
                notes = o.optString("body"),
                pageUrl = o.optString("html_url"),
                apkUrl = apk?.optString("browser_download_url")?.takeIf { it.startsWith("https://") },
                apkSize = apk?.optLong("size"),
            )
        }

        /** Compares dotted numeric versions ("0.10.1" > "0.9.3"); anything after '-' or '+' is ignored. */
        fun isNewer(candidate: String, current: String): Boolean {
            fun parts(v: String) = v.substringBefore('-').substringBefore('+').split('.').map { it.toIntOrNull() ?: 0 }
            val a = parts(candidate); val b = parts(current)
            for (i in 0 until maxOf(a.size, b.size)) {
                val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
                if (x != y) return x > y
            }
            return false
        }
    }
}
