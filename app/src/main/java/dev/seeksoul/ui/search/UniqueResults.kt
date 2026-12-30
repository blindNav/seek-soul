package dev.seeksoul.ui.search

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The results of one search, each file once: users can answer a search twice, or list a file twice
 * in one answer. The lists on screen use [key] as the row key, which must not repeat.
 * Not thread-safe: [add] and [clear] belong on one thread.
 */
internal class UniqueResults<T>(private val max: Int, private val key: (T) -> String) {
    private val seen = HashSet<String>()
    private val _items = MutableStateFlow<List<T>>(emptyList())
    val items: StateFlow<List<T>> = _items.asStateFlow()

    /** Appends what is new in [batch], up to [max] results in total. */
    fun add(batch: List<T>) {
        val fresh = batch.filter { seen.size < max && seen.add(key(it)) }
        if (fresh.isNotEmpty()) _items.value += fresh
    }

    fun clear() {
        seen.clear()
        _items.value = emptyList()
    }
}
