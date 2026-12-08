package dev.seeksoul.data

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small in-memory log shown on the Diagnostics screen. Never log passwords. */
object AppLog {
    private const val MAX_LINES = 400
    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun i(message: String) = add("I", message)
    fun w(message: String, e: Throwable? = null) = add("W", message + (e?.let { ": ${it.javaClass.simpleName} ${it.message ?: ""}" } ?: ""))

    private fun add(level: String, message: String) {
        Log.println(if (level == "W") Log.WARN else Log.INFO, "SeekSoul", message)
        val line = "${synchronized(time) { time.format(Date()) }} $level $message"
        while (true) {
            val cur = _lines.value
            val next = if (cur.size >= MAX_LINES) cur.drop(cur.size - MAX_LINES + 1) + line else cur + line
            if (_lines.compareAndSet(cur, next)) break
        }
    }

    fun clear() { _lines.value = emptyList() }
}
