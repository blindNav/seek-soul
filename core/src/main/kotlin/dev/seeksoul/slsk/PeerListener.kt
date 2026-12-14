package dev.seeksoul.slsk

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

/**
 * Accepts connections that peers open to us on the listen port, reads their init message and
 * hands each on by type: a "P" message connection, an "F" file connection, or the answer to one
 * of our indirect connection requests (PierceFireWall).
 */
internal class PeerListener private constructor(
    private val server: ServerSocket,
    private val handshakes: CoroutineDispatcher,
    private val onPeer: (user: String, conn: Connection) -> Unit,
    private val onFile: (user: String, conn: Connection) -> Unit,
    private val onPierce: (token: Int, conn: Connection) -> Unit,
    private val count: (String) -> Unit,
) : Closeable {
    val port: Int get() = server.localPort

    /**
     * Accepts until [close]. The accept loop belongs to the session ([sessionScope]); handshakes run
     * in [scope], so a connection that is already being set up is not cut off halfway.
     */
    fun start(sessionScope: CoroutineScope, scope: CoroutineScope): Job = sessionScope.launch(Dispatchers.IO) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: SocketException) { return@launch }
            count("accept")
            scope.launch(handshakes) { handshake(socket) }
        }
    }

    private fun handshake(socket: Socket) {
        val conn = Connection(socket)
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            val (code, r) = conn.readInitMessage()
            socket.soTimeout = 0
            when (code) {
                PeerInitCode.PIERCE_FIREWALL -> onPierce(r.i32(), conn)
                PeerInitCode.PEER_INIT -> {
                    val user = r.str()
                    when (r.str()) {
                        "P" -> onPeer(user, conn)
                        "F" -> onFile(user, conn)
                        else -> conn.close()
                    }
                }
                else -> conn.close()
            }
        } catch (_: Exception) {
            conn.close()
        }
    }

    override fun close() {
        runCatching { server.close() }
    }

    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 30_000

        /** Listens on [preferred] or one of the next ports, else on any free port. */
        fun open(
            preferred: Int,
            handshakes: CoroutineDispatcher,
            onPeer: (String, Connection) -> Unit,
            onFile: (String, Connection) -> Unit,
            onPierce: (Int, Connection) -> Unit,
            count: (String) -> Unit,
        ): PeerListener {
            val socket = (preferred until preferred + 20).firstNotNullOfOrNull { p ->
                try { ServerSocket(p) } catch (_: IOException) { null }
            } ?: ServerSocket(0)
            return PeerListener(socket, handshakes, onPeer, onFile, onPierce, count)
        }
    }
}
