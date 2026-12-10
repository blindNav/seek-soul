package dev.seeksoul.slsk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * File connection handed to the transfer layer once the uploader has identified the transfer.
 * The receiver must send the start offset with [sendOffset] and then read [Connection.input].
 */
class FileConnection(val username: String, val transferToken: Int, val connection: Connection) {
    fun sendOffset(offset: Long) = connection.send(MessageBuilder().u64(offset).bytes())
}

/**
 * Minimal Soulseek client: login, search, and downloading (no sharing).
 *
 * Connection model: we listen on [listenPort] for direct peer connections and also answer
 * indirect connection requests (server ConnectToPeer -> we dial out + PierceFireWall), which is
 * what makes things work behind NAT on mobile networks.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SoulseekClient(
    private val scope: CoroutineScope,
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val log: (String) -> Unit = {},
    /** How long a user we couldn't reach is not dialled again, see [peerConnection]. */
    private val dialFailureTtlMs: Long = DIAL_FAILURE_TTL_MS,
) {
    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _searchResponses = MutableSharedFlow<SearchResponse>(extraBufferCapacity = 1024)
    val searchResponses: SharedFlow<SearchResponse> = _searchResponses

    private val _peerEvents = MutableSharedFlow<PeerEvent>(extraBufferCapacity = 1024)
    val peerEvents: SharedFlow<PeerEvent> = _peerEvents

    /** False when the event was dropped because the collector is too far behind. */
    private fun emitPeerEvent(e: PeerEvent): Boolean = _peerEvents.tryEmit(e).also { if (!it) count("peer-event-drop") }

    private val _excludedPhrases = MutableStateFlow<List<String>>(emptyList())
    /** Phrases the server asked us to hide from search results; sent after login, kept until the next one. */
    val excludedPhrases: StateFlow<List<String>> = _excludedPhrases.asStateFlow()

    /** Invoked on an IO thread for every inbound file connection. */
    @Volatile var fileConnectionHandler: (suspend (FileConnection) -> Unit)? = null

    @Volatile var username: String = ""
        private set
    @Volatile var listenPort: Int = 0
        private set

    // Blocking sockets: dials and long-lived peer readers each get their own elastic IO slice so a
    // burst of thousands of ConnectToPeer requests (normal after a popular search) can't starve
    // each other or the default IO pool.
    private val dialDispatcher = Dispatchers.IO.limitedParallelism(DIAL_PARALLELISM)
    private val peerDispatcher = Dispatchers.IO.limitedParallelism(512)
    private val pendingDials = AtomicInteger(0)

    private var server: Connection? = null
    private var listener: ServerSocket? = null
    private var sessionJobs = mutableListOf<Job>()
    private val tokens = AtomicInteger(Random.nextInt(1, 1 shl 30))

    private val addressWaiters = ConcurrentHashMap<String, CompletableDeferred<PeerAddress>>()
    private val indirectWaiters = ConcurrentHashMap<Int, CompletableDeferred<Connection>>()
    private val peerConnections = ConcurrentHashMap<String, Connection>()
    private val dialLocks = ConcurrentHashMap<String, Mutex>()
    /** Users we just failed to reach (user -> System.nanoTime()). See [peerConnection]. */
    private val dialFailures = ConcurrentHashMap<String, Long>()
    /** Counts logins and disconnects, so a login can tell that it was overtaken. */
    private val sessions = AtomicInteger()
    private val activeSearches = ConcurrentHashMap.newKeySet<Int>()
    private val shareWaiters = ConcurrentHashMap<String, CompletableDeferred<ShareIndex>>()
    private val folderWaiters = ConcurrentHashMap<Int, Pair<String, CompletableDeferred<Map<String, List<SearchFile>>>>>()

    fun nextToken(): Int = tokens.incrementAndGet() and 0x7FFFFFFF

    val isLoggedIn: Boolean get() = _state.value is ConnectionState.LoggedIn

    /** Server used for the current or last login, as "host:port". */
    @Volatile var serverAddress: String = "$host:$port"
        private set

    /** Peer connections waiting to be dialled (for diagnostics). */
    val pendingDialCount: Int get() = pendingDials.get()
    val openPeerConnections: Int get() = peerConnections.size

    suspend fun login(
        username: String,
        password: String,
        listenPort: Int = 2234,
        serverHost: String = host,
        serverPort: Int = port,
    ): Result<String> =
        withContext(Dispatchers.IO) {
            val session = sessions.incrementAndGet()
            // disconnect() or a newer login was called while this one ran: its result no longer counts.
            fun stopped() = sessions.get() != session
            cleanup()
            _state.value = ConnectionState.Connecting
            try {
                serverAddress = "$serverHost:$serverPort"
                val conn = Connection.open(serverHost, serverPort, 20_000)
                conn.socket.soTimeout = 30_000
                conn.send(Messages.login(username, password))
                val (code, r) = conn.readMessage()
                if (code != ServerCode.LOGIN) throw ProtocolException("Unexpected first server message $code")
                when (val res = Messages.parseLoginResponse(r)) {
                    is Messages.LoginResult.Failure -> {
                        conn.close()
                        if (stopped()) return@withContext Result.failure(IOException("Disconnected"))
                        val msg = friendlyLoginError(res.reason)
                        // The server answered and said no: trying again by itself would not change that.
                        _state.value = ConnectionState.Error(msg, retryable = false)
                        return@withContext Result.failure(IOException(msg))
                    }
                    is Messages.LoginResult.Success -> {
                        if (stopped()) {
                            conn.close()
                            return@withContext Result.failure(IOException("Disconnected"))
                        }
                        conn.socket.soTimeout = 0
                        server = conn
                        this@SoulseekClient.username = username
                        val boundPort = startListener(listenPort)
                        conn.send(Messages.setWaitPort(boundPort))
                        conn.send(Messages.setStatus(STATUS_ONLINE))
                        conn.send(Messages.sharedFoldersFiles(0, 0))
                        conn.send(Messages.haveNoParent(true))
                        sessionJobs += scope.launch(Dispatchers.IO) { serverReadLoop(conn) }
                        sessionJobs += scope.launch(Dispatchers.IO) {
                            while (isActive) {
                                delay(PING_INTERVAL_MS)
                                runCatching { conn.send(Messages.ping()) }
                            }
                        }
                        _state.value = ConnectionState.LoggedIn(username, res.greeting)
                        log("Logged in as $username, listening on $boundPort")
                        Result.success(res.greeting)
                    }
                }
            } catch (e: Exception) {
                if (stopped()) return@withContext Result.failure(e)
                val msg = "Could not connect: ${e.message ?: e.javaClass.simpleName}"
                _state.value = ConnectionState.Error(msg)
                cleanup()
                Result.failure(e)
            }
        }

    /**
     * Closes everything and stays disconnected: a login that is still running is dropped, and a
     * lost connection is no longer reported as an error to retry. A final error (wrong password)
     * stays, so the user still sees why they are not logged in.
     */
    fun disconnect() {
        sessions.incrementAndGet()
        cleanup()
        val s = _state.value
        if (s !is ConnectionState.Error || s.retryable) _state.value = ConnectionState.Disconnected
    }

    private fun cleanup() {
        sessionJobs.forEach { it.cancel() }
        sessionJobs.clear()
        server?.close(); server = null
        runCatching { listener?.close() }; listener = null
        peerConnections.values.forEach { it.close() }
        peerConnections.clear()
        dialFailures.clear()
        addressWaiters.values.forEach { it.cancel() }
        addressWaiters.clear()
        indirectWaiters.values.forEach { it.cancel() }
        indirectWaiters.clear()
        activeSearches.clear()
        shareWaiters.values.forEach { it.cancel() }
        shareWaiters.clear()
        folderWaiters.values.forEach { it.second.cancel() }
        folderWaiters.clear()
    }

    /** Sends a network-wide search. Responses arrive on [searchResponses] tagged with the returned token. */
    fun search(query: String): Int {
        val token = nextToken()
        activeSearches += token
        if (activeSearches.size > 8) activeSearches.remove(activeSearches.min())
        if (server == null) throw IOException("Not connected")
        // Never touch sockets on the caller's thread: Android forbids network I/O on the main thread.
        scope.launch(Dispatchers.IO) {
            runCatching { sendServer(Messages.fileSearch(token, query)) }.onFailure { log("Search send failed: $it") }
        }
        return token
    }

    fun stopSearch(token: Int) { activeSearches.remove(token) }

    /** Asks [user] to queue [filename] for upload to us. Throws if the peer can't be reached. */
    suspend fun queueDownload(user: String, filename: String) = io {
        peerConnection(user).send(Messages.queueUpload(filename))
    }

    suspend fun requestPlaceInQueue(user: String, filename: String) = io {
        peerConnection(user).send(Messages.placeInQueueRequest(filename))
    }

    /** Asks [user] for their whole share list ("browse user"). Large libraries can take a minute. */
    suspend fun browse(user: String): ShareIndex = io {
        val waiter = shareWaiters.getOrPut(user) { CompletableDeferred() }
        try {
            peerConnection(user).send(Messages.getShareFileList())
            withTimeout(BROWSE_TIMEOUT_MS) { waiter.await() }
        } finally {
            shareWaiters.remove(user, waiter)
        }
    }

    /** Asks [user] for the contents of one folder (and its subfolders). Faster than [browse]. */
    suspend fun folderContents(user: String, folder: String): Map<String, List<SearchFile>> = io {
        val token = nextToken()
        val waiter = CompletableDeferred<Map<String, List<SearchFile>>>()
        folderWaiters[token] = user to waiter
        try {
            peerConnection(user).send(Messages.folderContentsRequest(token, folder))
            withTimeout(FOLDER_TIMEOUT_MS) { waiter.await() }
        } finally {
            folderWaiters.remove(token)
        }
    }

    /** Answers a [PeerEvent.UploadOffer]. When allowed the uploader then opens a file connection. */
    suspend fun answerTransfer(user: String, token: Int, allowed: Boolean, reason: String? = null) = io {
        peerConnection(user).send(Messages.transferResponse(token, allowed, reason))
    }

    /** All socket work runs off the caller's thread (Android forbids network I/O on the main thread). */
    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    // ---------------------------------------------------------------- server

    private fun sendServer(bytes: ByteArray) {
        val s = server ?: throw IOException("Not connected")
        s.send(bytes)
    }

    private suspend fun serverReadLoop(conn: Connection) {
        try {
            while (true) {
                val (code, r) = conn.readMessage()
                try {
                    handleServerMessage(code, r)
                } catch (e: ProtocolException) {
                    log("Bad server message $code: ${e.message}")
                }
            }
        } catch (e: Exception) {
            if (server === conn) {
                log("Server connection lost: ${e.message}")
                cleanup()
                _state.value = ConnectionState.Error("Connection to server lost")
            }
        }
    }

    /** Debug counters (message code -> count), exposed for diagnostics. */
    val stats = ConcurrentHashMap<String, Int>()
    private fun count(k: String) { stats.merge(k, 1, Int::plus) }

    private fun handleServerMessage(code: Int, r: MessageReader) {
        count("server:$code")
        when (code) {
            ServerCode.GET_PEER_ADDRESS -> {
                val addr = Messages.parsePeerAddress(r)
                addressWaiters.remove(addr.username)?.complete(addr)
            }
            ServerCode.CONNECT_TO_PEER -> {
                val req = Messages.parseConnectToPeer(r)
                if (req.type == "F" || pendingDials.get() < MAX_PENDING_DIALS) {
                    pendingDials.incrementAndGet()
                    scope.launch(dialDispatcher) {
                        try { answerConnectToPeer(req) } finally { pendingDials.decrementAndGet() }
                    }
                } else {
                    count("ctp-dropped")
                }
            }
            ServerCode.CANT_CONNECT_TO_PEER -> {
                val token = r.i32()
                indirectWaiters.remove(token)?.completeExceptionally(IOException("Peer could not connect to us"))
            }
            ServerCode.EXCLUDED_SEARCH_PHRASES -> {
                val n = r.u32().coerceAtMost(MAX_EXCLUDED_PHRASES.toLong()).toInt()
                _excludedPhrases.value = List(n) { r.str() }.map { it.trim() }.filter { it.isNotEmpty() }
                log("Server sent ${_excludedPhrases.value.size} excluded search phrases")
            }
            ServerCode.RELOGGED -> {
                cleanup()
                // Not retryable: logging in again would log the other client out, and so on.
                _state.value = ConnectionState.Error("Logged out: this account signed in from another client", retryable = false)
            }
            else -> Unit // ignore rooms, stats, distributed network, etc.
        }
    }

    /** Peer asked (via server) that we dial it, because it couldn't reach us directly. */
    private suspend fun answerConnectToPeer(req: Messages.ConnectToPeerRequest) {
        if (req.type != "P" && req.type != "F") return
        count("ctp:${req.type}")
        val conn = try {
            Connection.open(req.ip, req.port, CTP_CONNECT_TIMEOUT_MS).also { it.send(Messages.pierceFirewall(req.token)) }.also { count("ctp-ok:${req.type}") }
        } catch (e: Exception) {
            count("ctp-fail:${req.type}")
            runCatching { sendServer(Messages.cantConnectToPeer(req.token, req.username)) }
            return
        }
        when (req.type) {
            "P" -> registerPeer(req.username, conn)
            "F" -> handleFileConnection(req.username, conn)
        }
    }

    // ---------------------------------------------------------------- listener

    private fun startListener(preferred: Int): Int {
        for (p in preferred until preferred + 20) {
            try {
                val ss = ServerSocket(p)
                listener = ss
                listenPort = p
                sessionJobs += scope.launch(Dispatchers.IO) { acceptLoop(ss) }
                return p
            } catch (_: IOException) {
            }
        }
        // Fall back to an ephemeral port.
        val ss = ServerSocket(0)
        listener = ss
        listenPort = ss.localPort
        sessionJobs += scope.launch(Dispatchers.IO) { acceptLoop(ss) }
        return ss.localPort
    }

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val socket = try { ss.accept() } catch (_: SocketException) { return }
            count("accept")
            scope.launch(peerDispatcher) {
                val conn = Connection(socket)
                try {
                    socket.soTimeout = 30_000
                    val (code, r) = conn.readInitMessage()
                    socket.soTimeout = 0
                    when (code) {
                        PeerInitCode.PIERCE_FIREWALL -> {
                            val token = r.i32()
                            val waiter = indirectWaiters.remove(token)
                            if (waiter == null || !waiter.complete(conn)) conn.close()
                        }
                        PeerInitCode.PEER_INIT -> {
                            val user = r.str()
                            when (r.str()) {
                                "P" -> registerPeer(user, conn)
                                "F" -> handleFileConnection(user, conn)
                                else -> conn.close()
                            }
                        }
                        else -> conn.close()
                    }
                } catch (_: Exception) {
                    conn.close()
                }
            }
        }
    }

    // ---------------------------------------------------------------- peers

    private suspend fun peerConnection(user: String): Connection {
        peerConnections[user]?.takeIf { it.isOpen }?.let { return it }
        val lock = dialLocks.getOrPut(user) { Mutex() }
        return lock.withLock {
            peerConnections[user]?.takeIf { it.isOpen }?.let { return@withLock it }
            // A failed dial takes up to ~30 s. When many files wait for the same unreachable user,
            // the callers queued behind the first one fail at once instead of each dialling again.
            dialFailures[user]?.let { at ->
                if (System.nanoTime() - at < dialFailureTtlMs * 1_000_000L) throw IOException("Could not connect to $user")
                dialFailures.remove(user, at)
            }
            val conn = try {
                dial(user)
            } catch (e: IOException) {
                // dial() also reports a cancelled caller this way; that says nothing about the user.
                if (currentCoroutineContext().isActive) dialFailures[user] = System.nanoTime()
                throw e
            }
            registerPeer(user, conn)
            conn
        }
    }

    /** Try a direct connection and an indirect (server-brokered) one at the same time. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun dial(user: String): Connection = withContext(Dispatchers.IO) {
        val token = nextToken()
        val indirect = CompletableDeferred<Connection>()
        indirectWaiters[token] = indirect
        runCatching { sendServer(Messages.connectToPeer(token, user, "P")) }
        try {
            val direct = withTimeoutOrNull(DIRECT_TIMEOUT_MS) {
                runCatching {
                    val addr = peerAddress(user)
                    if (addr.port == 0 || addr.ip == "0.0.0.0") throw IOException("$user is offline")
                    Connection.open(addr.ip, addr.port, 8_000).also { it.send(Messages.peerInit(username, "P")) }
                }.getOrNull()
            }
            if (direct != null) {
                if (indirect.isCompleted && !indirect.isCancelled) runCatching { indirect.getCompleted().close() }
                indirect.cancel()
                return@withContext direct
            }
            withTimeout(INDIRECT_TIMEOUT_MS) { indirect.await() }
        } catch (e: Exception) {
            throw IOException("Could not connect to $user", e)
        } finally {
            indirectWaiters.remove(token)
        }
    }

    private suspend fun peerAddress(user: String): PeerAddress {
        val d = addressWaiters.getOrPut(user) { CompletableDeferred() }
        sendServer(Messages.getPeerAddress(user))
        return withTimeout(8_000) { d.await() }
    }

    private fun registerPeer(user: String, conn: Connection) {
        // A newer connection replaces the old one for sending; the old one keeps its reader until closed.
        peerConnections[user] = conn
        dialFailures.remove(user)
        scope.launch(peerDispatcher) {
            try {
                while (true) {
                    val (code, r) = conn.readMessage(maxLen = 128 * 1024 * 1024)
                    try {
                        handlePeerMessage(user, conn, code, r)
                    } catch (e: IOException) {
                        throw e
                    } catch (e: Exception) {
                        count("peer-bad:$code")
                        log("Bad peer message $code from $user: $e")
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn.close()
                peerConnections.remove(user, conn)
            }
        }
    }

    private fun handlePeerMessage(user: String, conn: Connection, code: Int, r: MessageReader) {
        count("peer:$code")
        when (code) {
            PeerCode.FILE_SEARCH_RESPONSE -> {
                val resp = Messages.parseSearchResponse(r.rest())
                if (resp.token !in activeSearches) count("resp-token-miss")
                else if (!_searchResponses.tryEmit(resp.copy(username = user))) count("resp-emit-drop")
            }
            PeerCode.SHARED_FILE_LIST_RESPONSE -> {
                val waiter = shareWaiters[user] ?: return
                try {
                    waiter.complete(ShareParser.parseShareList(user, r.rest()))
                } catch (e: Exception) {
                    waiter.completeExceptionally(e)
                }
            }
            PeerCode.FOLDER_CONTENTS_RESPONSE -> {
                val (token, folder, contents) = ShareParser.parseFolderContents(r.rest())
                // Match by token; some clients echo a different token, so fall back to any pending request from this user.
                val entry = folderWaiters[token] ?: folderWaiters.values.firstOrNull { it.first == user } ?: return
                entry.second.complete(contents)
                log("Folder contents from $user: $folder (${contents.size} folders)")
            }
            PeerCode.TRANSFER_REQUEST -> {
                val req = Messages.parseTransferRequest(r)
                // An offer nobody will hear about is declined, so the uploader doesn't wait for an
                // answer; the download stays queued on our side and is asked for again later.
                val delivered = req.direction == 1 && req.size != null &&
                    emitPeerEvent(PeerEvent.UploadOffer(user, req.token, req.filename, req.size))
                if (!delivered) conn.send(Messages.transferResponse(req.token, false, "Cancelled"))
            }
            PeerCode.PLACE_IN_QUEUE_RESPONSE ->
                emitPeerEvent(PeerEvent.PlaceInQueue(user, r.str(), r.u32().toInt()))
            PeerCode.UPLOAD_DENIED ->
                emitPeerEvent(PeerEvent.UploadDenied(user, r.str(), r.str()))
            PeerCode.UPLOAD_FAILED ->
                emitPeerEvent(PeerEvent.UploadFailed(user, r.str()))
            PeerCode.QUEUE_UPLOAD -> conn.send(Messages.uploadDenied(r.str(), "File not shared."))
            PeerCode.USER_INFO_REQUEST -> conn.send(Messages.userInfoResponse("SeekSoul (Android)"))
            PeerCode.GET_SHARE_FILE_LIST -> conn.send(Messages.emptySharedFileList())
            else -> Unit
        }
    }

    private suspend fun handleFileConnection(user: String, conn: Connection) {
        try {
            conn.socket.soTimeout = 60_000
            val token = conn.input.readU32().toInt()
            val handler = fileConnectionHandler
            if (handler == null) { conn.close(); return }
            handler(FileConnection(user, token, conn))
        } catch (e: Exception) {
            log("File connection from $user failed: ${e.message}")
        } finally {
            conn.close()
        }
    }

    companion object {
        const val DEFAULT_HOST = "server.slsknet.org"
        const val DEFAULT_PORT = 2242
        const val MAX_EXCLUDED_PHRASES = 10_000
        const val STATUS_ONLINE = 2
        const val PING_INTERVAL_MS = 120_000L
        const val DIRECT_TIMEOUT_MS = 12_000L
        const val INDIRECT_TIMEOUT_MS = 20_000L
        const val CTP_CONNECT_TIMEOUT_MS = 6_000
        const val BROWSE_TIMEOUT_MS = 180_000L
        const val FOLDER_TIMEOUT_MS = 45_000L
        const val DIAL_PARALLELISM = 192
        const val MAX_PENDING_DIALS = 3_000
        const val DIAL_FAILURE_TTL_MS = 10_000L

        fun friendlyLoginError(reason: String): String = when {
            reason.startsWith("INVALIDPASS") -> "Wrong password for this username"
            reason.startsWith("INVALIDUSERNAME") -> "Invalid username"
            reason.startsWith("INVALIDVERSION") -> "Server rejected this client version"
            else -> "Login failed: $reason"
        }
    }
}
