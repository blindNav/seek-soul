package dev.seeksoul.slsk

import dev.seeksoul.slsk.fake.FakeNetwork
import dev.seeksoul.slsk.fake.FakePeer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random

/** The real client against the in-process fake network: no internet needed. */
class ClientE2ETest {
    private lateinit var net: FakeNetwork
    private lateinit var scope: CoroutineScope
    private lateinit var client: SoulseekClient

    private val album = "@@share\\Music\\Artist\\Album"
    private val track = Random(1).nextBytes(300_000)
    private val cover = Random(2).nextBytes(20_000)
    private val files = mapOf("$album\\01 Song.flac" to track, "$album\\cover.jpg" to cover, "@@share\\Music\\Artist\\Other\\x.mp3" to ByteArray(10))

    @Before fun setUp() {
        net = FakeNetwork()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        client = SoulseekClient(scope, host = net.host, port = net.serverPort)
    }

    @After fun tearDown() {
        client.disconnect(); scope.cancel(); net.close()
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private suspend fun login(user: String = "tester", pass: String = "pw") =
        client.login(user, pass, freePort())

    @Test fun loginAndWrongPassword() = runBlocking {
        assertTrue(login().isSuccess)
        assertTrue(client.state.value is ConnectionState.LoggedIn)
        client.disconnect()
        val bad = login(pass = "nope")
        assertTrue(bad.isFailure)
        // Final: the reconnect loop must not keep sending a wrong password.
        assertEquals(ConnectionState.Error("Wrong password for this username", retryable = false), client.state.value)
    }

    @Test fun losingTheServerIsRetryableAndReconnectWorks() = runBlocking {
        val port = freePort()
        assertTrue(client.login("tester", "pw", port).isSuccess)
        val logins = java.util.concurrent.atomic.AtomicInteger()
        Reconnector(scope, client.state, MutableStateFlow(true), firstDelayMs = 50, jitterMs = { 0 }) {
            logins.incrementAndGet()
            client.login("tester", "pw", port)
        }
        net.dropClient()
        withTimeout(10_000) { while (logins.get() == 0 || client.state.value !is ConnectionState.LoggedIn) kotlinx.coroutines.delay(20) }
        assertEquals(1, logins.get())
    }

    @Test fun disconnectStopsRetryableErrorsAndKeepsFinalOnes() = runBlocking {
        assertTrue(login().isSuccess)
        net.dropClient()
        withTimeout(10_000) { client.state.first { it is ConnectionState.Error } }
        client.disconnect() // the user's "Stop": nothing is left for the reconnect loop to retry
        assertEquals(ConnectionState.Disconnected, client.state.value)

        assertTrue(login(pass = "nope").isFailure)
        client.disconnect()
        assertEquals(ConnectionState.Error("Wrong password for this username", retryable = false), client.state.value)
    }

    @Test fun disconnectDuringLoginStaysDisconnected() = runBlocking {
        net.loginDelayMs = 500
        val result = async { login() }
        withTimeout(10_000) { client.state.first { it is ConnectionState.Connecting } }
        client.disconnect()
        assertTrue(result.await().isFailure)
        assertEquals(ConnectionState.Disconnected, client.state.value)
        net.loginDelayMs = 0
        assertTrue(login().isSuccess)
    }

    @Test fun serverLossIsReportedAsRetryable() = runBlocking {
        assertTrue(login().isSuccess)
        net.dropClient()
        val lost = withTimeout(10_000) { client.state.first { it is ConnectionState.Error } }
        assertEquals(ConnectionState.Error("Connection to server lost", retryable = true), lost)
    }

    @Test fun unreachableUserIsNotDialledAgainRightAway() = runBlocking {
        val peer = net.addPeer(FakePeer("gone", files).apply { online = false })
        login()
        assertTrue(runCatching { client.queueDownload("gone", "$album\\01 Song.flac") }.isFailure)
        // The user is back, but the failure is remembered for a short time, so this fails without dialling.
        peer.online = true
        assertTrue(runCatching { client.queueDownload("gone", "$album\\01 Song.flac") }.isFailure)
        assertTrue(peer.queued.isEmpty())
    }

    @Test fun userWhoLeftCanNoLongerBeReached() = runBlocking {
        val peer = net.addPeer(FakePeer("dave", files).apply { holdUploads = true })
        login()
        client.queueDownload("dave", "$album\\01 Song.flac")
        withTimeout(10_000) { while (peer.queued.isEmpty()) kotlinx.coroutines.delay(20) }
        peer.goOffline()
        // The first message after the user left can still go into the closing connection unnoticed.
        withTimeout(10_000) {
            while (runCatching { client.requestPlaceInQueue("dave", "$album\\01 Song.flac") }.isSuccess) kotlinx.coroutines.delay(50)
        }
    }

    @Test fun unreachableUserIsDialledAgainAfterTheWait() = runBlocking {
        client = SoulseekClient(scope, host = net.host, port = net.serverPort, dialFailureTtlMs = 0)
        val peer = net.addPeer(FakePeer("back", files).apply { online = false })
        login()
        assertTrue(runCatching { client.queueDownload("back", "$album\\01 Song.flac") }.isFailure)
        peer.online = true
        client.queueDownload("back", "$album\\01 Song.flac")
        withTimeout(10_000) { while (peer.queued.isEmpty()) kotlinx.coroutines.delay(20) }
    }

    private suspend fun searchOnce(query: String): List<SearchResponse> {
        val got = ConcurrentLinkedQueue<SearchResponse>()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { client.searchResponses.collect { got += it } }
        val token = client.search(query)
        withTimeout(10_000) { while (got.none { it.token == token }) kotlinx.coroutines.delay(50) }
        job.cancel()
        return got.toList()
    }

    @Test fun searchDirectAndIndirect() = runBlocking {
        net.addPeer(FakePeer("direct", files))
        net.addPeer(FakePeer("firewalled", files, reachable = false, canReachClient = false))
        login()
        val got = ConcurrentLinkedQueue<SearchResponse>()
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { client.searchResponses.collect { got += it } }
        client.search("artist album")
        withTimeout(10_000) { while (got.map { it.username }.toSet().size < 2) kotlinx.coroutines.delay(50) }
        job.cancel()
        val byUser = got.associateBy { it.username }
        assertEquals(2, byUser.getValue("direct").files.size)
        assertEquals(2, byUser.getValue("firewalled").files.size)
        assertEquals(320, byUser.getValue("direct").files.first().bitrate)
        // The firewalled peer's results must have arrived through the server's ConnectToPeer.
        assertTrue((client.stats["ctp-ok:P"] ?: 0) >= 1)
    }

    /** Runs a full download and returns the bytes received. */
    private suspend fun download(user: String, path: String, alreadyHave: ByteArray = ByteArray(0)): ByteArray {
        val done = CompletableDeferred<ByteArray>()
        client.fileConnectionHandler = { fc ->
            fc.sendOffset(alreadyHave.size.toLong())
            val out = ByteArrayOutputStream().apply { write(alreadyHave) }
            val buf = ByteArray(8192)
            while (out.size() < files.getValue(path).size) {
                val n = fc.connection.input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            done.complete(out.toByteArray())
        }
        // Undispatched: subscribed before the request goes out (the events are not replayed).
        val offer = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val e = client.peerEvents.first { it is PeerEvent.UploadOffer } as PeerEvent.UploadOffer
            client.answerTransfer(e.username, e.token, true)
        }
        client.queueDownload(user, path)
        val bytes = withTimeout(20_000) { done.await() }
        offer.cancel()
        return bytes
    }

    @Test fun downloadDirect() = runBlocking {
        net.addPeer(FakePeer("alice", files))
        login()
        assertArrayEquals(track, download("alice", "$album\\01 Song.flac"))
    }

    @Test fun downloadWhenBothDirectionsNeedThePeerToDial() = runBlocking {
        // Client can't reach the peer, but the peer can reach the client: everything goes via ConnectToPeer.
        net.addPeer(FakePeer("bob", files, reachable = false, canReachClient = true))
        login()
        assertArrayEquals(track, download("bob", "$album\\01 Song.flac"))
    }

    @Test fun downloadThroughFirewalledPeer() = runBlocking {
        // Peer can't reach the client: its file connection comes through the server (client dials, PierceFireWall).
        net.addPeer(FakePeer("carol", files, reachable = true, canReachClient = false))
        login()
        assertArrayEquals(track, download("carol", "$album\\01 Song.flac"))
    }

    @Test fun resumeFromOffset() = runBlocking {
        val peer = net.addPeer(FakePeer("dave", files))
        login()
        val bytes = download("dave", "$album\\01 Song.flac", alreadyHave = track.copyOf(100_000))
        assertEquals(100_000L, peer.lastOffset)
        assertArrayEquals(track, bytes)
    }

    @Test fun deniedUpload() = runBlocking {
        net.addPeer(FakePeer("erin", files, denied = setOf("$album\\01 Song.flac")))
        login()
        val denied = scope.launch(start = CoroutineStart.UNDISPATCHED) { client.peerEvents.first { it is PeerEvent.UploadDenied } }
        client.queueDownload("erin", "$album\\01 Song.flac")
        withTimeout(10_000) { denied.join() }
    }

    @Test fun browseAndFolderContents() = runBlocking {
        net.addPeer(FakePeer("frank", files))
        login()
        val idx = client.browse("frank")
        assertEquals(3, idx.totalFiles)
        assertEquals(listOf("@@share\\Music\\Artist\\Other"), idx.siblings(album))
        val folder = client.folderContents("frank", album)
        assertEquals(setOf("$album\\01 Song.flac", "$album\\cover.jpg"), folder.values.flatten().map { it.filename }.toSet())
    }

    @Test fun lateFolderAnswerIsNotTakenForAnotherFolder() = runBlocking {
        val other = "@@share\\Music\\Artist\\Other"
        val peer = net.addPeer(FakePeer("hugo", files).apply { holdNextFolderReply = true })
        login()
        val first = scope.launch { runCatching { client.folderContents("hugo", album) } }
        withTimeout(10_000) { while (peer.foldersAsked.isEmpty()) kotlinx.coroutines.delay(20) }
        first.cancel(); first.join() // given up, as after a timeout
        // The answer for the album arrives first, while only the other folder is waited for.
        val got = client.folderContents("hugo", other)
        assertEquals(listOf("$other\\x.mp3"), got.values.flatten().map { it.filename })
    }

    @Test fun folderAnswerWithAnotherTokenIsMatchedByFolder() = runBlocking {
        net.addPeer(FakePeer("iris", files).apply { folderReplyToken = 7 })
        login()
        assertEquals(2, client.folderContents("iris", album).values.flatten().size)
        assertTrue(SoulseekClient.sameFolder("@@share\\Music\\A", "@@SHARE/music/a/"))
        assertFalse(SoulseekClient.sameFolder("@@share\\Music\\A", "@@share\\Music\\A\\CD1"))
    }

    @Test fun offlineUserFails() = runBlocking {
        net.addPeer(FakePeer("gone", files).apply { online = false })
        login()
        val r = runCatching { client.queueDownload("gone", "$album\\01 Song.flac") }
        assertTrue(r.isFailure)
    }
}
