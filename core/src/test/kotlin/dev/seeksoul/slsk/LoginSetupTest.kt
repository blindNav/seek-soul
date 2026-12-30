package dev.seeksoul.slsk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A login accepted by the server whose next message can't be sent. */
class LoginSetupTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    @Volatile private var lastAccepted: Connection? = null

    init {
        // Accepts every login and then stays silent, so only the write can end the session.
        thread(isDaemon = true) {
            while (true) {
                val conn = Connection(runCatching { server.accept() }.getOrNull() ?: return@thread)
                lastAccepted = conn
                thread(isDaemon = true) {
                    runCatching {
                        conn.readMessage()
                        conn.send(MessageBuilder.frame(ServerCode.LOGIN,
                            MessageBuilder().bool(true).str("ok").u32(0x7F000001L).str("").bool(false).bytes()))
                        while (true) conn.readMessage()
                    }
                }
            }
        }
    }

    @After fun tearDown() { scope.cancel(); server.close(); lastAccepted?.close() }

    /** The first write (the login) goes out; the second one waits for [release] and then fails. */
    private class FailingSocket : Socket() {
        val reached = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        private var writes = 0
        override fun getOutputStream(): OutputStream {
            val out = super.getOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (++writes > 1) {
                        reached.complete(Unit)
                        release.await(10, TimeUnit.SECONDS)
                        throw IOException("Broken pipe")
                    }
                    out.write(b, off, len)
                }
            }
        }
    }

    private val failing = FailingSocket()
    private var opened = 0
    private val client = SoulseekClient(scope, "127.0.0.1", server.localPort, openServer = { host, port, timeout ->
        if (opened++ == 0) Connection(failing.apply { connect(InetSocketAddress(host, port), timeout) })
        else Connection.open(host, port, timeout)
    })

    private fun startLogin() = scope.async { client.login("tester", "pw", 0) }

    @Test fun failedSetupIsARetryableError() = runBlocking {
        failing.release.countDown()
        assertTrue(withTimeout(10_000) { startLogin().await() }.isFailure)
        assertEquals(ConnectionState.Error("Could not connect: Broken pipe", retryable = true), client.state.value)
    }

    @Test fun disconnectDuringSetupWins() = runBlocking {
        val login = startLogin()
        withTimeout(10_000) { failing.reached.await() }
        client.disconnect()
        failing.release.countDown()
        assertTrue(withTimeout(10_000) { login.await() }.isFailure)
        assertEquals(ConnectionState.Disconnected, client.state.value)
    }

    @Test fun newerLoginDuringSetupWins() = runBlocking {
        val login = startLogin()
        withTimeout(10_000) { failing.reached.await() }
        assertTrue(withTimeout(10_000) { client.login("tester2", "pw", 0) }.isSuccess)
        failing.release.countDown()
        assertTrue(withTimeout(10_000) { login.await() }.isFailure)
        assertEquals(ConnectionState.LoggedIn("tester2", "ok"), client.state.value)
    }

    @Test fun reasonGivenByTheServerIsKept() = runBlocking {
        val login = startLogin()
        withTimeout(10_000) { failing.reached.await() }
        lastAccepted!!.send(MessageBuilder.frame(ServerCode.RELOGGED, ByteArray(0)))
        val reason = withTimeout(10_000) { client.state.first { it is ConnectionState.Error } }
        failing.release.countDown()
        assertTrue(withTimeout(10_000) { login.await() }.isFailure)
        assertEquals(reason, client.state.value)
        assertEquals(false, (reason as ConnectionState.Error).retryable)
    }
}
