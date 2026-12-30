package dev.seeksoul.slsk.fake

import dev.seeksoul.slsk.Connection
import dev.seeksoul.slsk.MessageBuilder
import dev.seeksoul.slsk.MessageReader
import dev.seeksoul.slsk.PeerCode
import dev.seeksoul.slsk.PeerInitCode
import dev.seeksoul.slsk.ServerCode
import dev.seeksoul.slsk.deflate
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * A tiny in-process Soulseek network for tests: one fake server plus fake peers, all on 127.0.0.1.
 *
 * Each peer can be "reachable" (the client may dial it directly) or not, and may or may not be able
 * to dial the client, so tests cover both direct and firewall-pierced (indirect) connections.
 */
class FakeNetwork : Closeable {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "fake-slsk").apply { isDaemon = true } }
    private val serverSocket = ServerSocket(0, 50, LOOPBACK)
    val serverPort: Int get() = serverSocket.localPort
    val host = "127.0.0.1"

    val peers = ConcurrentHashMap<String, FakePeer>()
    /** Accounts: username -> password. Unknown usernames are registered on first login (like the real server). */
    val accounts = ConcurrentHashMap<String, String>()
    val searchesReceived = CopyOnWriteArrayList<String>()

    @Volatile private var client: Connection? = null
    @Volatile private var clientName: String = ""
    @Volatile var clientListenPort: Int = 0
        private set
    private val tokens = AtomicInteger(1000)

    init { pool.safe(::acceptLoop) }

    fun addPeer(peer: FakePeer): FakePeer { peer.network = this; peers[peer.name] = peer; peer.start(pool); return peer }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val s = runCatching { serverSocket.accept() }.getOrNull() ?: return
            pool.safe { serve(Connection(s)) }
        }
    }

    private fun serve(conn: Connection) {
        try {
            while (true) {
                val (code, r) = conn.readMessage()
                when (code) {
                    ServerCode.LOGIN -> {
                        val user = r.str(); val pass = r.str()
                        val known = accounts.putIfAbsent(user, pass)
                        if (known != null && known != pass) {
                            conn.send(MessageBuilder.frame(ServerCode.LOGIN, MessageBuilder().bool(false).str("INVALIDPASS").bytes()))
                            conn.close(); return
                        }
                        client = conn; clientName = user
                        if (loginDelayMs > 0) Thread.sleep(loginDelayMs)
                        conn.send(MessageBuilder.frame(ServerCode.LOGIN,
                            MessageBuilder().bool(true).str("Welcome to the fake network").u32(0x7F000001L).str("").bool(false).bytes()))
                    }
                    ServerCode.SET_WAIT_PORT -> clientListenPort = r.u32().toInt()
                    ServerCode.GET_PEER_ADDRESS -> {
                        val name = r.str()
                        val p = peers[name]
                        val port = if (p != null && p.online) (if (p.reachable) p.port else closedPort()) else 0
                        conn.send(MessageBuilder.frame(ServerCode.GET_PEER_ADDRESS,
                            MessageBuilder().str(name).u32(0x7F000001L).u32(port).u32(0).u16(0).bytes()))
                    }
                    ServerCode.CONNECT_TO_PEER -> {
                        // The client asks a peer to connect back to it (because it couldn't reach the peer).
                        val token = r.i32(); val name = r.str(); val type = r.str()
                        val p = peers[name]
                        if (p != null && p.online && p.canReachClient) pool.safe { p.pierceToClient(token, type) }
                        else conn.send(MessageBuilder.frame(ServerCode.CANT_CONNECT_TO_PEER, MessageBuilder().u32(token).str(name).bytes()))
                    }
                    ServerCode.FILE_SEARCH -> {
                        val token = r.i32(); val query = r.str()
                        searchesReceived += query
                        peers.values.filter { it.online }.forEach { p -> pool.safe { p.answerSearch(token, query) } }
                    }
                    else -> Unit
                }
            }
        } catch (_: Exception) {
            conn.close()
        }
    }

    /** Server tells the client to dial [peer] (indirect connection) with [token]. */
    internal fun askClientToConnect(peer: FakePeer, type: String, token: Int) {
        client?.send(MessageBuilder.frame(ServerCode.CONNECT_TO_PEER,
            MessageBuilder().str(peer.name).str(type).u32(0x7F000001L).u32(peer.port).u32(token).bool(false).u32(0).u32(0).bytes()))
    }

    internal fun nextToken() = tokens.incrementAndGet()

    /** How long the server takes to answer a login. */
    @Volatile var loginDelayMs = 0L

    /** Closes the client's server connection, as a network change or a server restart would. */
    fun dropClient() { client?.close() }

    /** A port nothing listens on, to simulate a peer behind a firewall. */
    private fun closedPort(): Int = ServerSocket(0).use { it.localPort }

    override fun close() {
        runCatching { serverSocket.close() }
        peers.values.forEach { it.close() }
        client?.close()
        pool.shutdownNow()
    }
}

/**
 * A fake user sharing [files] (full Windows-style path -> content).
 *
 * @param reachable the client can open connections to this peer directly.
 * @param canReachClient this peer can open connections to the client (else it asks the server to
 *   make the client dial it, as a firewalled peer would).
 */
class FakePeer(
    val name: String,
    val files: Map<String, ByteArray>,
    val reachable: Boolean = true,
    val canReachClient: Boolean = true,
    val slotFree: Boolean = true,
    /** Paths for which QueueUpload is answered with UploadDenied. */
    val denied: Set<String> = emptySet(),
    /** Upload speed limit (null = as fast as possible), so tests can act mid-transfer. */
    val bytesPerSecond: Int? = null,
) : Closeable {
    lateinit var network: FakeNetwork
    @Volatile var online = true
    private val listener = ServerSocket(0, 50, LOOPBACK)
    val port: Int get() = listener.localPort
    private lateinit var pool: java.util.concurrent.ExecutorService
    /** Pending indirect connections: token -> what to do once the client dials in. */
    private val pierceActions = ConcurrentHashMap<Int, (Connection) -> Unit>()
    /** Transfers offered to the client: transfer token -> path. */
    private val offered = ConcurrentHashMap<Int, String>()
    val queued = CopyOnWriteArrayList<String>()
    @Volatile var lastOffset: Long = -1
    /** Keep requested files in the queue instead of offering them at once. */
    @Volatile var holdUploads = false
    /** Answer a place-in-queue request for a file that is not queued (as place 0). A real client stays silent. */
    @Volatile var answersUnknownPlace = true
    private val held = CopyOnWriteArrayList<String>()
    /** Keep the answer to the next folder request until the one after it, then send both in order (a late answer). */
    @Volatile var holdNextFolderReply = false
    private val lateFolderReplies = CopyOnWriteArrayList<ByteArray>()
    val foldersAsked = CopyOnWriteArrayList<String>()
    /** Answer folder requests with this token instead of theirs, as some clients do. */
    @Volatile var folderReplyToken: Int? = null

    private val connections = CopyOnWriteArrayList<Connection>()

    /** Forgets the queue, as a client does when it restarts. */
    fun forgetQueue() = held.clear()

    /** The user leaves: the server reports it offline and its open connections close. */
    fun goOffline() {
        online = false
        connections.forEach { it.close() }
        connections.clear()
    }

    internal fun start(pool: java.util.concurrent.ExecutorService) {
        this.pool = pool
        pool.safe {
            while (!listener.isClosed) {
                val s = runCatching { listener.accept() }.getOrNull() ?: return@safe
                pool.safe { incoming(Connection(s)) }
            }
        }
    }

    private fun incoming(conn: Connection) {
        try {
            val (code, r) = conn.readInitMessage()
            when (code) {
                PeerInitCode.PEER_INIT -> { r.str(); if (r.str() == "P") peerLoop(conn) else conn.close() }
                PeerInitCode.PIERCE_FIREWALL -> pierceActions.remove(r.i32())?.invoke(conn) ?: conn.close()
                else -> conn.close()
            }
        } catch (_: Exception) { conn.close() }
    }

    /** Opens a P (or F) connection to the client: directly, or via the server if we can't reach it. */
    private fun withConnectionToClient(type: String, transferToken: Int? = null, action: (Connection) -> Unit) {
        if (canReachClient) {
            val conn = Connection.open(network.host, network.clientListenPort, 5_000)
            conn.send(MessageBuilder.frameInit(PeerInitCode.PEER_INIT, MessageBuilder().str(name).str(type).u32(0).bytes()))
            action(conn)
        } else {
            val token = network.nextToken()
            pierceActions[token] = action
            network.askClientToConnect(this, type, token)
        }
    }

    /** Answers the client's ConnectToPeer request by dialling its listen port with PierceFireWall. */
    internal fun pierceToClient(token: Int, type: String) {
        val conn = Connection.open(network.host, network.clientListenPort, 5_000)
        conn.send(MessageBuilder.frameInit(PeerInitCode.PIERCE_FIREWALL, MessageBuilder().u32(token).bytes()))
        if (type == "P") peerLoop(conn) else conn.close()
    }

    internal fun answerSearch(token: Int, query: String) {
        val words = query.lowercase().split(' ').filter { it.isNotBlank() }
        val hits = files.filterKeys { path -> words.all { it in path.lowercase() } }
        if (hits.isEmpty()) return
        val b = MessageBuilder().str(name).u32(token).u32(hits.size)
        hits.forEach { (path, data) ->
            b.u8(1).str(path).u64(data.size.toLong()).str("").u32(2).u32(0).u32(320).u32(1).u32(180)
        }
        b.bool(slotFree).u32(100_000).u32(0).u32(0)
        val msg = MessageBuilder.frame(PeerCode.FILE_SEARCH_RESPONSE, deflate(b.bytes()))
        runCatching { withConnectionToClient("P") { conn -> conn.send(msg); Thread.sleep(200); conn.close() } }
    }

    private fun peerLoop(conn: Connection) {
        connections += conn
        // A connection that was being set up while the user left: goOffline() may have missed it.
        if (!online) conn.close()
        try {
            while (true) {
                val (code, r) = conn.readMessage()
                handle(conn, code, r)
            }
        } catch (_: Exception) {
            conn.close()
        } finally {
            connections -= conn
        }
    }

    private fun handle(conn: Connection, code: Int, r: MessageReader) {
        when (code) {
            PeerCode.QUEUE_UPLOAD -> {
                val path = r.str()
                queued += path
                when {
                    path in denied -> conn.send(MessageBuilder.frame(PeerCode.UPLOAD_DENIED, MessageBuilder().str(path).str("Banned").bytes()))
                    path !in files -> conn.send(MessageBuilder.frame(PeerCode.UPLOAD_DENIED, MessageBuilder().str(path).str("File not shared.").bytes()))
                    holdUploads -> held.addIfAbsent(path)
                    else -> {
                        held.remove(path)
                        val token = network.nextToken()
                        offered[token] = path
                        conn.send(MessageBuilder.frame(PeerCode.TRANSFER_REQUEST,
                            MessageBuilder().u32(1).u32(token).str(path).u64(files.getValue(path).size.toLong()).bytes()))
                    }
                }
            }
            PeerCode.TRANSFER_RESPONSE -> {
                val token = r.i32()
                val allowed = r.bool()
                val path = offered.remove(token) ?: return
                if (allowed) pool.safe { sendFile(token, path) }
            }
            PeerCode.PLACE_IN_QUEUE_REQUEST -> {
                val path = r.str()
                val place = held.indexOf(path) + 1
                if (place > 0 || answersUnknownPlace) {
                    conn.send(MessageBuilder.frame(PeerCode.PLACE_IN_QUEUE_RESPONSE, MessageBuilder().str(path).u32(place).bytes()))
                }
            }
            PeerCode.GET_SHARE_FILE_LIST -> conn.send(MessageBuilder.frame(PeerCode.SHARED_FILE_LIST_RESPONSE, deflate(shareList())))
            PeerCode.FOLDER_CONTENTS_REQUEST -> {
                val token = r.i32(); val folder = r.str()
                val dirs = byDir().filterKeys { it == folder || it.startsWith("$folder\\") }
                val b = MessageBuilder().u32(folderReplyToken ?: token).str(folder)
                writeDirs(b, dirs)
                val reply = MessageBuilder.frame(PeerCode.FOLDER_CONTENTS_RESPONSE, deflate(b.bytes()))
                if (holdNextFolderReply) {
                    holdNextFolderReply = false
                    lateFolderReplies += reply
                } else {
                    lateFolderReplies.forEach(conn::send)
                    lateFolderReplies.clear()
                    conn.send(reply)
                }
                foldersAsked += folder
            }
            else -> Unit
        }
    }

    private fun sendFile(token: Int, path: String) {
        val data = files.getValue(path)
        runCatching {
            withConnectionToClient("F") { conn ->
                conn.send(MessageBuilder().u32(token).bytes()) // FileTransferInit
                val offsetBytes = ByteArray(8)
                var got = 0
                while (got < 8) { val n = conn.input.read(offsetBytes, got, 8 - got); if (n < 0) return@withConnectionToClient; got += n }
                val offset = MessageReader(offsetBytes).u64()
                lastOffset = offset
                val out = conn.socket.getOutputStream()
                val rate = bytesPerSecond
                if (rate == null) {
                    out.write(data, offset.toInt(), data.size - offset.toInt())
                } else {
                    val chunk = maxOf(1, rate / 20) // 20 chunks per second
                    var pos = offset.toInt()
                    while (pos < data.size) {
                        val n = minOf(chunk, data.size - pos)
                        out.write(data, pos, n); out.flush()
                        pos += n
                        Thread.sleep(50)
                    }
                }
                out.flush()
                Thread.sleep(300)
                conn.close()
            }
        }
    }

    private fun byDir(): Map<String, Map<String, ByteArray>> =
        files.entries.groupBy({ it.key.substringBeforeLast('\\') }, { it.key.substringAfterLast('\\') to it.value })
            .mapValues { (_, v) -> v.toMap() }

    private fun writeDirs(b: MessageBuilder, dirs: Map<String, Map<String, ByteArray>>) {
        b.u32(dirs.size)
        dirs.forEach { (dir, fs) ->
            b.str(dir).u32(fs.size)
            fs.forEach { (n, data) -> b.u8(1).str(n).u64(data.size.toLong()).str("").u32(0) }
        }
    }

    private fun shareList(): ByteArray = MessageBuilder().also { b ->
        writeDirs(b, byDir()); b.u32(0); b.u32(0)
    }.bytes()

    override fun close() { runCatching { listener.close() } }
}

/** IPv4 loopback. (Android's getLoopbackAddress() is ::1, but peers are announced as 127.0.0.1.) */
private val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")

/**
 * Runs [block] on the pool and swallows its errors. A fake peer can still be dialling a client
 * that a finished test already closed; on Android an uncaught exception on any thread would kill
 * the whole test process.
 */
private fun ExecutorService.safe(block: () -> Unit) = execute { try { block() } catch (_: Throwable) {} }
