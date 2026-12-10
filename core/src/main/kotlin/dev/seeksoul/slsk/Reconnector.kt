package dev.seeksoul.slsk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Logs in again after the connection was lost.
 *
 * It acts only on [ConnectionState.Error] with `retryable = true`, and only while [online] is true.
 * A wrong password, a login from another client and a disconnect by the user are left alone.
 * The wait doubles after each failed try, up to [maxDelayMs], and starts again from [firstDelayMs]
 * after a successful login or when the network comes back.
 */
class Reconnector(
    scope: CoroutineScope,
    private val state: StateFlow<ConnectionState>,
    private val online: StateFlow<Boolean>,
    private val firstDelayMs: Long = FIRST_DELAY_MS,
    private val maxDelayMs: Long = MAX_DELAY_MS,
    /** Random extra wait, so many clients don't all return at the same moment after a server restart. */
    private val jitterMs: (Long) -> Long = { Random.nextLong(it / 4 + 1) },
    private val log: (String) -> Unit = {},
    private val connect: suspend () -> Unit,
) {
    val job: Job = scope.launch { run() }

    private suspend fun run() {
        var wait = firstDelayMs
        while (true) {
            val (s, up) = combine(state, online) { s, up -> s to up }
                .first { (s, up) -> s is ConnectionState.LoggedIn || !up || s.canRetry }
            if (s is ConnectionState.LoggedIn) {
                wait = firstDelayMs
                state.first { it !is ConnectionState.LoggedIn }
                continue
            }
            if (!up) {
                wait = firstDelayMs
                online.first { it }
                continue
            }
            delay(wait + jitterMs(wait))
            // Someone else may have connected, or the network may have gone, while we waited.
            if (state.value.canRetry && online.value) {
                log("Connection lost: logging in again")
                try {
                    connect()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Could not log in again: ${e.message ?: e.javaClass.simpleName}")
                }
                wait = (wait * 2).coerceAtMost(maxDelayMs)
            }
        }
    }

    private val ConnectionState.canRetry: Boolean get() = this is ConnectionState.Error && retryable

    companion object {
        const val FIRST_DELAY_MS = 2_000L
        const val MAX_DELAY_MS = 5 * 60_000L
    }
}
