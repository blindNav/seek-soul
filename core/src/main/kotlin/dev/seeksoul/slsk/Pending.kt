package dev.seeksoul.slsk

import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Requests waiting for an answer, by key. An answer completes (and removes) the waiter for its
 * key; [cancelAll] at the end of a session wakes everyone still waiting for an answer that can no
 * longer come.
 */
internal class Pending<K : Any, V> {
    /** A waiter and how many callers share it; [users] only changes inside the map's per-key compute. */
    private class Entry<V>(val waiter: CompletableDeferred<V>) {
        var users = 1
    }

    private val waiters = ConcurrentHashMap<K, Entry<V>>()

    /** A new waiter for [key]. */
    fun add(key: K): CompletableDeferred<V> {
        val e = Entry(CompletableDeferred<V>())
        waiters.put(key, e)?.waiter?.cancel()
        return e.waiter
    }

    /**
     * The waiter already there for [key], or a new one: callers asking the same thing share the
     * answer. Each caller must [remove] it when done; it stays until the last one has.
     */
    fun shared(key: K): CompletableDeferred<V> =
        waiters.compute(key) { _, cur -> cur?.also { it.users++ } ?: Entry(CompletableDeferred()) }!!.waiter

    operator fun contains(key: K): Boolean = waiters.containsKey(key)

    fun complete(key: K, value: V): Boolean = waiters.remove(key)?.waiter?.complete(value) ?: false

    fun fail(key: K, cause: Throwable): Boolean = waiters.remove(key)?.waiter?.completeExceptionally(cause) ?: false

    fun firstKey(predicate: (K) -> Boolean): K? = waiters.keys.firstOrNull(predicate)

    /**
     * A caller of [waiter] gave up or is done. The waiter is forgotten once nobody else shares it
     * (one caller leaving must not drop the answer another one still waits for).
     */
    fun remove(key: K, waiter: CompletableDeferred<V>) {
        waiters.computeIfPresent(key) { _, e -> if (e.waiter !== waiter || --e.users > 0) e else null }
    }

    fun cancelAll() {
        for (key in waiters.keys) waiters.remove(key)?.waiter?.cancel()
    }

    val size: Int get() = waiters.size
}
