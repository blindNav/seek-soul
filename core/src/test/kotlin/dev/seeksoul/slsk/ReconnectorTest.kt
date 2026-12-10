package dev.seeksoul.slsk

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The reconnect loop on virtual time: waits of 1 s, 2 s, 4 s, 8 s (the maximum here), no jitter. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectorTest {
    private val state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    private val online = MutableStateFlow(true)
    private var attempts = 0
    private var onAttempt: () -> Unit = {}

    private val lost = ConnectionState.Error("Connection to server lost")
    private val loggedIn = ConnectionState.LoggedIn("me", "hello")

    private fun TestScope.start() =
        Reconnector(backgroundScope, state, online, firstDelayMs = 1_000, maxDelayMs = 8_000, jitterMs = { 0 }) {
            attempts++
            onAttempt()
        }

    private fun TestScope.after(ms: Long) { advanceTimeBy(ms); runCurrent() }

    @Test fun retriesWithGrowingWaitsUntilLoggedIn() = runTest {
        onAttempt = { if (attempts == 3) state.value = loggedIn }
        start()
        state.value = lost
        after(999); assertEquals(0, attempts)
        after(1); assertEquals(1, attempts)       // at 1 s
        after(2_000); assertEquals(2, attempts)   // 2 s later
        after(3_999); assertEquals(2, attempts)
        after(1); assertEquals(3, attempts)       // 4 s later: logs in
        after(600_000); assertEquals(3, attempts)
    }

    @Test fun waitStopsGrowingAtTheMaximum() = runTest {
        start()
        state.value = lost
        after(1_000 + 2_000 + 4_000 + 8_000); assertEquals(4, attempts)
        after(8_000); assertEquals(5, attempts)
        after(8_000); assertEquals(6, attempts)
    }

    @Test fun leavesFinalErrorsAndUserDisconnectsAlone() = runTest {
        start()
        state.value = ConnectionState.Error("Wrong password for this username", retryable = false)
        after(600_000)
        state.value = ConnectionState.Disconnected
        after(600_000)
        assertEquals(0, attempts)
    }

    @Test fun waitsForTheNetwork() = runTest {
        online.value = false
        start()
        state.value = lost
        after(600_000); assertEquals(0, attempts)
        online.value = true
        after(1_000); assertEquals(1, attempts)
    }

    @Test fun waitStartsShortAgainAfterALogin() = runTest {
        onAttempt = { if (attempts == 2) state.value = loggedIn }
        start()
        state.value = lost
        after(1_000)                              // first try fails
        after(2_000); assertEquals(2, attempts)   // second logs in
        state.value = lost
        after(1_000); assertEquals(3, attempts)   // 1 s again, not 4 s
    }

    @Test fun doesNothingWhenSomeoneElseLoggedInMeanwhile() = runTest {
        start()
        state.value = lost
        after(500)
        state.value = loggedIn                    // the user tapped Connect
        after(600_000)
        assertEquals(0, attempts)
    }

    @Test fun aFailingConnectDoesNotStopTheLoop() = runTest {
        onAttempt = { if (attempts == 1) throw IllegalStateException("boom") }
        start()
        state.value = lost
        after(1_000); assertEquals(1, attempts)
        after(2_000); assertEquals(2, attempts)
    }
}
