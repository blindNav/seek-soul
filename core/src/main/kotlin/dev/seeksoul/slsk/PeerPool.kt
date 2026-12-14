package dev.seeksoul.slsk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * The "P" (message) connections to other users: finding one, dialling a user (directly and
 * through the server at the same time), and reading each connection's messages.
 *
 * A connection nobody used for [idleTimeoutMs] is closed, and at most [maxConnections] are kept
 * (the least recently used goes first): otherwise every peer that ever answered a search would
 * keep a socket and a reader. A user who has something to tell us later dials again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PeerPool(
    private val scope: CoroutineScope,
    private val dialFailureTtlMs: Long,
    private val sendServer: (ByteArray) -> Unit,
    private val ourName: () -> String,
    private val nextToken: () -> Int,
    /** Longest message allowed from [user] with this code. */
    private val maxLength: (user: String, code: Int) -> Int,
    private val onMessage: (user: String, conn: Connection, code: Int, r: MessageReader) -> Unit,
    private val count: (String) -> Unit,
    private val log: (String) -> Unit,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    /** How often a quiet connection is checked for [idleTimeoutMs]. */
    private val idleCheckMs: Int = IDLE_CHECK_MS,
    private val maxConnections: Int = MAX_CONNECTIONS,
) {
    private val readers = Dispatchers.IO.limitedParallelism(maxConnections + 64)
    private val connections = ConcurrentHashMap<String, Connection>()
    /** Every peer connection with a reader, including ones replaced in [connections] by a newer one. */
    private val live = ConcurrentHashMap.newKeySet<Connection>()
    /** Guards [epoch] against [register], so no connection is added while a session ends. */
    private val sessionLock = Any()
    /** Changes at every [reset]: work started for an older session must not add connections. */
    @Volatile var epoch = 0
        private set

    /** One dial per user at a time; [users] (callers holding or waiting) only changes inside compute. */
    private class DialLock {
        val mutex = Mutex()
        var users = 0
    }
    private val dialLocks = ConcurrentHashMap<String, DialLock>()
    /** Users we just failed to reach (user -> System.nanoTime()). See [connection]. */
    private val dialFailures = ConcurrentHashMap<String, Long>()
    private val addresses = Pending<String, PeerAddress>()
    /** Connections we asked the server to have a peer open to us (token -> connection). */
    private val indirect = Pending<Int, Connection>()

    val size: Int get() = connections.size

    /** An open connection to [user], dialling one if needed. Throws [IOException] if the user can't be reached. */
    suspend fun connection(user: String): Connection {
        connections[user]?.takeIf(::usable)?.let { return it }
        val started = epoch
        val lock = dialLocks.compute(user) { _, cur -> (cur ?: DialLock()).also { it.users++ } }!!
        try {
            return lock.mutex.withLock {
                connections[user]?.takeIf(::usable)?.let { return@withLock it }
                // A failed dial takes up to ~30 s. When many files wait for the same unreachable user,
                // the callers queued behind the first one fail at once instead of each dialling again.
                dialFailures[user]?.let { at ->
                    if (System.nanoTime() - at < dialFailureTtlMs * 1_000_000L) throw IOException("Could not connect to $user")
                    dialFailures.remove(user, at)
                }
                if (epoch != started) throw SessionEndedException()
                val conn = try {
                    dial(user)
                } catch (e: IOException) {
                    // The session ended meanwhile (its waiters were woken): that says nothing about the user.
                    if (epoch != started) throw SessionEndedException()
                    // dial() also reports a cancelled caller this way; that says nothing about the user either.
                    if (currentCoroutineContext().isActive) {
                        if (dialFailures.size > MAX_REMEMBERED_FAILURES) forgetOldFailures()
                        dialFailures[user] = System.nanoTime()
                    }
                    throw e
                }
                if (!register(user, conn, started)) throw SessionEndedException()
                conn
            }
        } finally {
            // One lock per user ever dialled would only grow: drop it when its last caller is done.
            dialLocks.computeIfPresent(user) { _, cur -> if (cur !== lock || --cur.users > 0) cur else null }
        }
    }

    /**
     * Open, and not about to be closed for being idle: a request sent on a connection whose reader
     * is just closing it would fail. Sending marks it used, so it then stays open.
     */
    private fun usable(conn: Connection): Boolean =
        conn.isOpen && conn.idleMs < maxOf(idleTimeoutMs - idleCheckMs, idleTimeoutMs / 2)

    /** Try a direct connection and an indirect (server-brokered) one at the same time. */
    private suspend fun dial(user: String): Connection = withContext(Dispatchers.IO) {
        val token = nextToken()
        val viaServer = indirect.add(token)
        runCatching { sendServer(Messages.connectToPeer(token, user, "P")) }
        // Connecting can't be interrupted: when it succeeds after the time is up or after our caller
        // gave up, its result is thrown away, and the socket has to be closed here (see finally).
        val opened = AtomicReference<Connection?>()
        var result: Connection? = null
        try {
            val deadline = System.nanoTime() + DIRECT_TIMEOUT_MS * 1_000_000L
            val direct = withTimeoutOrNull(DIRECT_TIMEOUT_MS) {
                try {
                    val addr = address(user)
                    if (addr.port == 0 || addr.ip == "0.0.0.0") throw IOException("$user is offline")
                    val left = ((deadline - System.nanoTime()) / 1_000_000).coerceIn(1_000, 8_000).toInt()
                    Connection.open(addr.ip, addr.port, left).also {
                        opened.set(it)
                        it.send(Messages.peerInit(ourName(), "P"))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            if (direct == null) opened.get()?.close()
            val conn = direct ?: withTimeoutOrNull(INDIRECT_TIMEOUT_MS) { viaServer.await() } ?: throw IOException("No answer")
            result = conn
            conn
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // our caller was cancelled: not a dial failure
            throw IOException("Could not connect to $user", e)
        } finally {
            indirect.remove(token, viaServer)
            if (result == null) opened.get()?.close()
            // An indirect connection that arrived but isn't used (direct won, the wait timed out, or
            // our caller gave up): once removed, a late one is closed by onPierce instead.
            if (!viaServer.completeExceptionally(CancellationException("Not needed"))) {
                runCatching { viaServer.getCompleted() }.getOrNull()?.takeIf { it !== result }?.close()
            }
        }
    }

    private suspend fun address(user: String): PeerAddress {
        val waiter = addresses.shared(user)
        try {
            sendServer(Messages.getPeerAddress(user))
            return withTimeoutOrNull(ADDRESS_TIMEOUT_MS) { waiter.await() } ?: throw IOException("No address for $user")
        } finally {
            addresses.remove(user, waiter)
        }
    }

    /** The server's answer to GetPeerAddress. */
    fun onAddress(addr: PeerAddress) {
        addresses.complete(addr.username, addr)
    }

    /** The server says the peer could not open the connection we asked for. */
    fun onCantConnect(token: Int) {
        indirect.fail(token, IOException("Peer could not connect to us"))
    }

    /** A peer opened the connection we asked for through the server (PierceFireWall). */
    fun onPierce(token: Int, conn: Connection) {
        if (!indirect.complete(token, conn)) conn.close()
    }

    /**
     * Uses [conn] for messages with [user] and starts reading it. [forEpoch] is the session the
     * connection was made for: if that has ended, the connection is closed and false returned.
     */
    fun register(user: String, conn: Connection, forEpoch: Int = epoch): Boolean {
        synchronized(sessionLock) {
            if (forEpoch != epoch) {
                conn.close()
                return false
            }
            live += conn
            // A newer connection replaces the old one for sending; the old one keeps its reader until
            // it closes or goes idle (a reply may still be arriving on it).
            connections[user] = conn
        }
        dialFailures.remove(user)
        if (connections.size > maxConnections) closeLeastRecentlyUsed()
        scope.launch(readers) {
            try {
                conn.socket.soTimeout = idleCheckMs
                while (true) {
                    val msg = conn.readMessageOrIdle { code -> maxLength(user, code) }
                    if (msg == null) {
                        if (conn.idleMs >= idleTimeoutMs) break
                        continue
                    }
                    val (code, r) = msg
                    try {
                        onMessage(user, conn, code, r)
                    } catch (e: IOException) {
                        throw e // the connection failed while answering
                    } catch (e: Exception) {
                        count("peer-bad:$code")
                        log("Bad peer message $code from $user: $e")
                    }
                }
                count("peer-idle-close")
            } catch (_: Exception) {
            } finally {
                conn.close()
                connections.remove(user, conn)
                live -= conn
            }
        }
        return true
    }

    private fun closeLeastRecentlyUsed() {
        val oldest = connections.entries.minByOrNull { it.value.lastUsedNanos } ?: return
        count("peer-evict")
        oldest.value.close() // its reader removes it
        connections.remove(oldest.key, oldest.value)
    }

    private fun forgetOldFailures() {
        val now = System.nanoTime()
        dialFailures.entries.removeIf { now - it.value >= dialFailureTtlMs * 1_000_000L }
    }

    /** Ends the session's connections and wakes everyone waiting for one. */
    fun reset() {
        val open = synchronized(sessionLock) {
            epoch++
            connections.clear()
            dialFailures.clear()
            live.toList()
        }
        open.forEach { it.close() } // their readers end and forget them
        addresses.cancelAll()
        indirect.cancelAll()
    }

    companion object {
        const val DIRECT_TIMEOUT_MS = 12_000L
        const val INDIRECT_TIMEOUT_MS = 20_000L
        const val ADDRESS_TIMEOUT_MS = 8_000L
        /** Longer than the slowest answer we wait for on a connection (a large share list, 3 minutes). */
        const val IDLE_TIMEOUT_MS = 5 * 60_000L
        const val IDLE_CHECK_MS = 30_000
        const val MAX_CONNECTIONS = 400
        private const val MAX_REMEMBERED_FAILURES = 2_000
    }
}
