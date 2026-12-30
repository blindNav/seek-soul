package dev.seeksoul.slsk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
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
 *
 * One login is one [Session] (server connection, listener, their jobs). Sessions start and end
 * under [lock], so a disconnect that races a login always wins. File transfers are not part of
 * a session: a transfer already running goes on when the server connection drops.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SoulseekClient(
    private val scope: CoroutineScope,
    private val host: String = DEFAULT_HOST,
    private val port: Int = DEFAULT_PORT,
    private val log: (String) -> Unit = {},
    /** How long a user we couldn't reach is not dialled again. */
    dialFailureTtlMs: Long = DIAL_FAILURE_TTL_MS,
    /** Opens the server connection (host, port, timeout in ms); tests pass one that fails when they want. */
    private val openServer: (String, Int, Int) -> Connection = Connection::open,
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

    // Blocking sockets: each kind of work gets its own slice of the IO pool, so a burst of
    // thousands of ConnectToPeer requests (normal after a popular search) or many idle peer
    // connections can't hold up file transfers.
    private val dialDispatcher = Dispatchers.IO.limitedParallelism(DIAL_PARALLELISM)
    private val transferDispatcher = Dispatchers.IO.limitedParallelism(TRANSFER_PARALLELISM)
    private val pendingDials = AtomicInteger(0)
    private val tokens = AtomicInteger(Random.nextInt(1, 1 shl 30))

    private class Session(val id: Int, val server: Connection, val listener: PeerListener, val job: Job) {
        fun close() {
            job.cancel()
            server.close()
            listener.close()
        }
    }

    /** Guards [session] and every change of [state] that depends on it. */
    private val lock = Any()
    @Volatile private var session: Session? = null
    /** Counts logins and disconnects, so a login can tell that it was overtaken. */
    private val sessions = AtomicInteger()

    private val peers = PeerPool(
        scope = scope,
        dialFailureTtlMs = dialFailureTtlMs,
        sendServer = ::sendServer,
        ourName = { username },
        nextToken = ::nextToken,
        maxLength = ::peerMessageLimit,
        onMessage = ::handlePeerMessage,
        count = ::count,
        log = log,
    )
    private val activeSearches = ConcurrentHashMap.newKeySet<Int>()
    private val shareWaiters = Pending<String, ShareIndex>()

    private data class FolderRequest(val token: Int, val user: String, val folder: String)
    private val folderWaiters = Pending<FolderRequest, Map<String, List<SearchFile>>>()

    fun nextToken(): Int = tokens.incrementAndGet() and 0x7FFFFFFF

    val isLoggedIn: Boolean get() = _state.value is ConnectionState.LoggedIn

    /** Server used for the current or last login, as "host:port". */
    @Volatile var serverAddress: String = "$host:$port"
        private set

    /** Peer connections waiting to be dialled (for diagnostics). */
    val pendingDialCount: Int get() = pendingDials.get()
    val openPeerConnections: Int get() = peers.size

    suspend fun login(
        username: String,
        password: String,
        listenPort: Int = 2234,
        serverHost: String = host,
        serverPort: Int = port,
    ): Result<String> = withContext(Dispatchers.IO) {
        val id = synchronized(lock) {
            endSessionLocked()
            _state.value = ConnectionState.Connecting
            sessions.incrementAndGet()
        }
        // disconnect() or a newer login was called while this one ran: its result no longer counts.
        fun stopped() = sessions.get() != id
        var conn: Connection? = null
        var listener: PeerListener? = null
        /** This login's session once it was made current; something else may end it (and say why). */
        var published: Session? = null
        try {
            serverAddress = "$serverHost:$serverPort"
            val c = openServer(serverHost, serverPort, 20_000).also { conn = it }
            c.socket.soTimeout = 30_000
            c.send(Messages.login(username, password))
            val (code, r) = c.readMessage()
            if (code != ServerCode.LOGIN) throw ProtocolException("Unexpected first server message $code")
            when (val res = Messages.parseLoginResponse(r)) {
                is Messages.LoginResult.Failure -> {
                    c.close()
                    val msg = friendlyLoginError(res.reason)
                    synchronized(lock) {
                        if (stopped()) return@withContext Result.failure(IOException("Disconnected"))
                        // The server answered and said no: trying again by itself would not change that.
                        _state.value = ConnectionState.Error(msg, retryable = false)
                    }
                    Result.failure(IOException(msg))
                }
                is Messages.LoginResult.Success -> {
                    c.socket.soTimeout = 0
                    // Connections that finish their handshake after this session ended are dropped.
                    val epoch = peers.epoch
                    val l = PeerListener.open(
                        listenPort, dialDispatcher, { user, conn -> peers.register(user, conn, epoch) },
                        ::startFileConnection, peers::onPierce, ::count,
                    )
                        .also { listener = it }
                    val s = Session(id, c, l, SupervisorJob(scope.coroutineContext[Job]))
                    synchronized(lock) {
                        if (stopped()) {
                            s.close()
                            return@withContext Result.failure(IOException("Disconnected"))
                        }
                        session = s
                        published = s
                        this@SoulseekClient.username = username
                        this@SoulseekClient.listenPort = l.port
                    }
                    val sessionScope = CoroutineScope(scope.coroutineContext + s.job)
                    l.start(sessionScope, scope)
                    sessionScope.launch(Dispatchers.IO) { serverReadLoop(s) }
                    sessionScope.launch(Dispatchers.IO) {
                        while (isActive) {
                            delay(PING_INTERVAL_MS)
                            runCatching { c.send(Messages.ping()) }
                        }
                    }
                    c.send(Messages.setWaitPort(l.port))
                    c.send(Messages.setStatus(STATUS_ONLINE))
                    c.send(Messages.sharedFoldersFiles(0, 0))
                    c.send(Messages.haveNoParent(true))
                    synchronized(lock) {
                        if (session !== s) return@withContext Result.failure(IOException("Disconnected"))
                        _state.value = ConnectionState.LoggedIn(username, res.greeting)
                    }
                    log("Logged in as $username, listening on ${l.port}")
                    Result.success(res.greeting)
                }
            }
        } catch (e: Exception) {
            synchronized(lock) {
                // Ended meanwhile by the server (e.g. logged in elsewhere) or a lost connection, which
                // already set the state: a send failing because of it must not replace that reason.
                // Checked before the cleanup below, which ends the session itself.
                val endedByOther = stopped() || (published != null && session !== published)
                if (session?.id == id) endSessionLocked() else { conn?.close(); listener?.close() }
                if (endedByOther) return@withContext Result.failure(e)
                _state.value = ConnectionState.Error("Could not connect: ${e.message ?: e.javaClass.simpleName}")
            }
            Result.failure(e)
        }
    }

    /**
     * Closes everything and stays disconnected: a login that is still running is dropped, and a
     * lost connection is no longer reported as an error to retry. A final error (wrong password)
     * stays, so the user still sees why they are not logged in.
     */
    fun disconnect() {
        synchronized(lock) {
            sessions.incrementAndGet()
            endSessionLocked()
            val s = _state.value
            if (s !is ConnectionState.Error || s.retryable) _state.value = ConnectionState.Disconnected
        }
    }

    /** Ends the current session, if any. Call with [lock] held. */
    private fun endSessionLocked() {
        val s = session
        session = null
        s?.close()
        peers.reset()
        activeSearches.clear()
        shareWaiters.cancelAll()
        folderWaiters.cancelAll()
    }

    /** Sends a network-wide search. Responses arrive on [searchResponses] tagged with the returned token. */
    fun search(query: String): Int {
        if (session == null) throw IOException("Not connected")
        val token = nextToken()
        activeSearches += token
        // minOrNull: the session may end (and clear the set) right after the size check.
        if (activeSearches.size > MAX_ACTIVE_SEARCHES) activeSearches.minOrNull()?.let(activeSearches::remove)
        // Never touch sockets on the caller's thread: Android forbids network I/O on the main thread.
        scope.launch(Dispatchers.IO) {
            runCatching { sendServer(Messages.fileSearch(token, query)) }.onFailure { log("Search send failed: $it") }
        }
        return token
    }

    fun stopSearch(token: Int) { activeSearches.remove(token) }

    /** Asks [user] to queue [filename] for upload to us. Throws if the peer can't be reached. */
    suspend fun queueDownload(user: String, filename: String) = io {
        peers.connection(user).send(Messages.queueUpload(filename))
    }

    suspend fun requestPlaceInQueue(user: String, filename: String) = io {
        peers.connection(user).send(Messages.placeInQueueRequest(filename))
    }

    /** Asks [user] for their whole share list ("browse user"). Large libraries can take a minute. */
    suspend fun browse(user: String): ShareIndex = io {
        val waiter = shareWaiters.shared(user)
        try {
            peers.connection(user).send(Messages.getShareFileList())
            withTimeout(BROWSE_TIMEOUT_MS) { waiter.await() }
        } finally {
            shareWaiters.remove(user, waiter)
        }
    }

    /** Asks [user] for the contents of one folder (and its subfolders). Faster than [browse]. */
    suspend fun folderContents(user: String, folder: String): Map<String, List<SearchFile>> = io {
        val key = FolderRequest(nextToken(), user, folder)
        val waiter = folderWaiters.add(key)
        try {
            peers.connection(user).send(Messages.folderContentsRequest(key.token, folder))
            withTimeout(FOLDER_TIMEOUT_MS) { waiter.await() }
        } finally {
            folderWaiters.remove(key, waiter)
        }
    }

    /** Answers a [PeerEvent.UploadOffer]. When allowed the uploader then opens a file connection. */
    suspend fun answerTransfer(user: String, token: Int, allowed: Boolean, reason: String? = null) = io {
        peers.connection(user).send(Messages.transferResponse(token, allowed, reason))
    }

    /** All socket work runs off the caller's thread (Android forbids network I/O on the main thread). */
    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    // ---------------------------------------------------------------- server

    private fun sendServer(bytes: ByteArray) {
        val s = session ?: throw IOException("Not connected")
        s.server.send(bytes)
    }

    private fun serverReadLoop(s: Session) {
        try {
            while (true) {
                val (code, r) = s.server.readMessage()
                try {
                    handleServerMessage(s, code, r)
                } catch (e: ProtocolException) {
                    log("Bad server message $code: ${e.message}")
                }
            }
        } catch (e: Exception) {
            synchronized(lock) {
                if (session !== s) return // ended on purpose
                log("Server connection lost: ${e.message}")
                endSessionLocked()
                _state.value = ConnectionState.Error("Connection to server lost")
            }
        }
    }

    /** Debug counters (message code -> count), exposed for diagnostics. */
    val stats = ConcurrentHashMap<String, Int>()
    private fun count(k: String) { stats.merge(k, 1, Int::plus) }

    private fun handleServerMessage(s: Session, code: Int, r: MessageReader) {
        count("server:$code")
        when (code) {
            ServerCode.GET_PEER_ADDRESS -> peers.onAddress(Messages.parsePeerAddress(r))
            ServerCode.CONNECT_TO_PEER -> {
                val req = Messages.parseConnectToPeer(r)
                if (req.type == "F" || pendingDials.get() < MAX_PENDING_DIALS) {
                    pendingDials.incrementAndGet()
                    val epoch = peers.epoch
                    scope.launch(dialDispatcher) {
                        try { answerConnectToPeer(req, epoch) } finally { pendingDials.decrementAndGet() }
                    }
                } else {
                    count("ctp-dropped")
                }
            }
            ServerCode.CANT_CONNECT_TO_PEER -> peers.onCantConnect(r.i32())
            ServerCode.EXCLUDED_SEARCH_PHRASES -> {
                val n = r.u32().coerceAtMost(MAX_EXCLUDED_PHRASES.toLong()).toInt()
                _excludedPhrases.value = List(n) { r.str() }.map { it.trim() }.filter { it.isNotEmpty() }
                log("Server sent ${_excludedPhrases.value.size} excluded search phrases")
            }
            ServerCode.RELOGGED -> synchronized(lock) {
                if (session !== s) return
                endSessionLocked()
                // Not retryable: logging in again would log the other client out, and so on.
                _state.value = ConnectionState.Error("Logged out: this account signed in from another client", retryable = false)
            }
            else -> Unit // ignore rooms, stats, distributed network, etc.
        }
    }

    /** Peer asked (via server) that we dial it, because it couldn't reach us directly. */
    private fun answerConnectToPeer(req: Messages.ConnectToPeerRequest, epoch: Int) {
        if (req.type != "P" && req.type != "F") return
        // A message connection asked for by a session that has ended since: not wanted any more.
        // (A file connection is: transfers go on across a reconnect.)
        if (req.type == "P" && peers.epoch != epoch) return
        count("ctp:${req.type}")
        val conn = try {
            Connection.open(req.ip, req.port, CTP_CONNECT_TIMEOUT_MS).also { it.send(Messages.pierceFirewall(req.token)) }
        } catch (e: Exception) {
            count("ctp-fail:${req.type}")
            runCatching { sendServer(Messages.cantConnectToPeer(req.token, req.username)) }
            return
        }
        count("ctp-ok:${req.type}")
        when (req.type) {
            "P" -> peers.register(req.username, conn, epoch)
            "F" -> startFileConnection(req.username, conn)
        }
    }

    // ---------------------------------------------------------------- peers

    /** Only answers we asked for may be large; anything else from a peer is small. */
    private fun peerMessageLimit(user: String, code: Int): Int = when (code) {
        PeerCode.SHARED_FILE_LIST_RESPONSE -> if (user in shareWaiters) Connection.MAX_MESSAGE else SMALL_MESSAGE
        PeerCode.FOLDER_CONTENTS_RESPONSE ->
            if (folderWaiters.firstKey { it.user == user } != null) Connection.MAX_MESSAGE else SMALL_MESSAGE
        PeerCode.FILE_SEARCH_RESPONSE -> SEARCH_RESPONSE_MESSAGE
        else -> SMALL_MESSAGE
    }

    private fun handlePeerMessage(user: String, conn: Connection, code: Int, r: MessageReader) {
        count("peer:$code")
        when (code) {
            PeerCode.FILE_SEARCH_RESPONSE -> {
                // Old searches still get answers for minutes: those are dropped before their files are read.
                val resp = Messages.parseSearchResponse(r.restStream()) { it in activeSearches }
                if (resp == null) count("resp-token-miss")
                else if (!_searchResponses.tryEmit(resp.copy(username = user))) count("resp-emit-drop")
            }
            PeerCode.SHARED_FILE_LIST_RESPONSE -> {
                if (user !in shareWaiters) return
                try {
                    shareWaiters.complete(user, ShareParser.parseShareList(user, r.restStream()))
                } catch (e: Exception) {
                    shareWaiters.fail(user, e)
                }
            }
            PeerCode.FOLDER_CONTENTS_RESPONSE -> {
                val (token, folder, contents) = ShareParser.parseFolderContents(r.restStream())
                // Match by token; some clients echo a different token, so fall back to the request
                // for the same folder. Anything else is a late answer to a request that was given up.
                val key = folderWaiters.firstKey { it.user == user && it.token == token }
                    ?: folderWaiters.firstKey { it.user == user && sameFolder(it.folder, folder) }
                    ?: return
                folderWaiters.complete(key, contents)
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

    /** Runs a file transfer on its own dispatcher, outside any session: it survives a server reconnect. */
    private fun startFileConnection(user: String, conn: Connection) {
        scope.launch(transferDispatcher) { handleFileConnection(user, conn) }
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
        const val CTP_CONNECT_TIMEOUT_MS = 6_000
        const val BROWSE_TIMEOUT_MS = 180_000L
        const val FOLDER_TIMEOUT_MS = 45_000L
        const val DIAL_PARALLELISM = 192
        const val TRANSFER_PARALLELISM = 128
        const val MAX_PENDING_DIALS = 3_000
        const val DIAL_FAILURE_TTL_MS = 10_000L
        const val MAX_ACTIVE_SEARCHES = 8
        /** Peer messages other than the answers below are a few kilobytes at most. */
        const val SMALL_MESSAGE = 4 * 1024 * 1024
        const val SEARCH_RESPONSE_MESSAGE = 16 * 1024 * 1024

        /** Same remote folder, whatever the case, the slashes and a trailing slash. */
        internal fun sameFolder(a: String, b: String): Boolean {
            fun norm(s: String) = s.replace('/', '\\').trimEnd('\\')
            return norm(a).equals(norm(b), ignoreCase = true)
        }

        fun friendlyLoginError(reason: String): String = when {
            reason.startsWith("INVALIDPASS") -> "Wrong password for this username"
            reason.startsWith("INVALIDUSERNAME") -> "Invalid username"
            reason.startsWith("INVALIDVERSION") -> "Server rejected this client version"
            else -> "Login failed: $reason"
        }
    }
}
