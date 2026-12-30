package dev.seeksoul

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.seeksoul.data.DownloadItem
import dev.seeksoul.data.DownloadManager
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.data.FileCheck
import dev.seeksoul.data.FileSaver
import dev.seeksoul.slsk.Messages
import dev.seeksoul.slsk.RetryPolicy
import dev.seeksoul.slsk.SoulseekClient
import dev.seeksoul.slsk.fake.FakeNetwork
import dev.seeksoul.slsk.fake.FakePeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import java.io.File
import java.net.ServerSocket
import kotlin.random.Random

/** DownloadManager on a device, against the in-process fake Soulseek network. */
@RunWith(AndroidJUnit4::class)
class DownloadManagerTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = context.applicationContext as SeekSoulApp
    private lateinit var net: FakeNetwork
    private lateinit var scope: CoroutineScope
    private lateinit var client: SoulseekClient
    private lateinit var dir: File
    private lateinit var downloads: DownloadManager
    private val saved = mutableListOf<Uri>()

    private val run = System.nanoTime()
    private val folder = "@@share\\Music\\SeekSoul Test $run"
    private val track = Random(3).nextBytes(250_000)
    private val trackPath = "$folder\\test-$run.flac"
    private val fakeImagePath = "$folder\\cover-$run.jpg"
    /** The manager's clock and free space, so tests can move time and fill the storage. */
    @Volatile private var clock = 1_000_000_000L
    @Volatile private var free = Long.MAX_VALUE

    @Before fun setUp(): Unit = runBlocking {
        net = FakeNetwork()
        dir = File(context.cacheDir, "dm-test-$run").apply { mkdirs() }
        start(FileSaver(context))
    }

    /** A logged-in client with its download manager. */
    private suspend fun start(saver: FileSaver) {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // No wait before an unreachable user is dialled again: tests bring users back at once.
        client = SoulseekClient(scope, host = net.host, port = net.serverPort, dialFailureTtlMs = 0)
        downloads = DownloadManager(
            context, client, app.settings, saver, scope, File(dir, "downloads.json"), File(dir, "partials"),
            placeReplyWaitMs = PLACE_REPLY_WAIT_MS, freeSpace = { free }, now = { clock },
        )
        val port = ServerSocket(0).use { it.localPort }
        client.login("device-test", "pw", port).getOrElse { throw AssertionError("login failed", it) }
    }

    @After fun tearDown() {
        client.disconnect(); scope.cancel(); net.close(); dir.deleteRecursively()
        saved.forEach { uri ->
            runCatching {
                if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.deleteDocument(context.contentResolver, uri)
                else context.contentResolver.delete(uri, null, null)
            }
        }
    }

    private suspend fun finished(path: String): DownloadItem = try {
        withTimeout(30_000) {
            downloads.items.first { list -> list.any { it.filename == path && !it.status.active } }
                .first { it.filename == path }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Not finished after 30 s: ${downloads.items.value.firstOrNull { it.filename == path }}; connection: ${client.state.value}", e)
    }.also { item -> item.savedUri?.let { saved += Uri.parse(it) } }

    private fun readSaved(item: DownloadItem) =
        context.contentResolver.openInputStream(Uri.parse(item.savedUri!!))!!.use { it.readBytes() }

    @Test fun downloadsAndSaves() = runBlocking {
        net.addPeer(FakePeer("alice", mapOf(trackPath to track)))
        downloads.enqueue("alice", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertArrayEquals(track, readSaved(item))
    }

    @Test fun downloadsFromFirewalledPeer() = runBlocking {
        net.addPeer(FakePeer("bob", mapOf(trackPath to track), reachable = false, canReachClient = true))
        downloads.enqueue("bob", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertArrayEquals(track, readSaved(item))
    }

    @Test fun resumesPartialFile() = runBlocking {
        val peer = net.addPeer(FakePeer("carol", mapOf(trackPath to track)))
        File(dir, "partials").mkdirs()
        File(dir, "partials/" + Messages.md5Hex("carol\u0000$trackPath") + ".part").writeBytes(track.copyOf(100_000))
        downloads.enqueue("carol", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertEquals(100_000L, peer.lastOffset)
        assertArrayEquals(track, readSaved(item))
    }

    private fun partOf(user: String) = File(dir, "partials/" + Messages.md5Hex("$user\u0000$trackPath") + ".part")

    /** 100 KB of an older version are here; the uploader now offers [track]. The list knows [oldSize]. */
    private suspend fun downloadReplacedFile(user: String, oldSize: Long) {
        val peer = net.addPeer(FakePeer(user, mapOf(trackPath to track)))
        partOf(user).apply { parentFile!!.mkdirs() }.writeBytes(Random(9).nextBytes(100_000))
        downloads.enqueue(user, trackPath, oldSize)
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertEquals("starts again", 0L, peer.lastOffset)
        assertEquals(track.size.toLong(), item.size)
        assertArrayEquals(track, readSaved(item))
    }

    @Test fun fileReplacedByALargerOneStartsAgain() = runBlocking { downloadReplacedFile("rita", track.size - 50_000L) }

    @Test fun fileReplacedByASmallerOneStartsAgain() = runBlocking { downloadReplacedFile("sven", track.size + 50_000L) }

    @Test fun finishedFilesAreCopiedOneAtATime() = runBlocking {
        assumeTrue("needs the default save location", app.settings.current().downloadTreeUri == null)
        val running = java.util.concurrent.atomic.AtomicInteger()
        val most = java.util.concurrent.atomic.AtomicInteger()
        val gate = java.util.concurrent.CountDownLatch(1)
        val saver = object : FileSaver(context) {
            override fun save(temp: File, fileName: String, subfolders: List<String>, settings: dev.seeksoul.data.Settings): Uri {
                most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
                try {
                    gate.await(20, java.util.concurrent.TimeUnit.SECONDS)
                    return super.save(temp, fileName, subfolders, settings)
                } finally {
                    running.decrementAndGet()
                }
            }
        }
        client.disconnect(); scope.cancel()
        start(saver)
        val a = "$folder\\a-$run.mp3"; val b = "$folder\\b-$run.mp3"
        net.addPeer(FakePeer("vera", mapOf(a to track, b to track)))
        downloads.enqueueAll("vera", listOf(a to track.size.toLong(), b to track.size.toLong()))
        withTimeout(20_000) { downloads.items.first { l -> l.all { it.status == DownloadStatus.SAVING } } }
        kotlinx.coroutines.delay(500) // a second copy would have started by now
        assertEquals(1, running.get())
        gate.countDown()
        for (path in listOf(a, b)) finished(path).let { assertEquals(it.error, DownloadStatus.COMPLETED, it.status) }
        assertEquals(1, most.get())
    }

    @Test fun pauseAllDoesNotStartTheNextOnes() = runBlocking {
        val before = app.settings.current().maxActiveDownloads
        app.settings.setMaxActiveDownloads(1)
        try {
            withTimeout(10_000) { while (downloads.activeLimit != 1) kotlinx.coroutines.delay(20) }
            val paths = (1..200).map { "$folder\\%03d-$run.mp3".format(it) }
            val peer = net.addPeer(FakePeer("walt", paths.associateWith { track }).apply { holdUploads = true })
            downloads.enqueueAll("walt", paths.map { it to track.size.toLong() })
            withTimeout(15_000) { downloads.items.first { l -> l.first().status == DownloadStatus.QUEUED } }
            withTimeout(15_000) { while (peer.queued.isEmpty()) kotlinx.coroutines.delay(20) }
            downloads.pauseAll()
            assertTrue(downloads.items.value.all { it.status == DownloadStatus.PAUSED })
            kotlinx.coroutines.delay(1_000)
            assertEquals("no other file was asked for", listOf(paths[0]), peer.queued.toList())
            downloads.resumeAll()
            assertEquals("the limit still holds", 1, downloads.items.value.count { it.inFlight })
        } finally {
            app.settings.setMaxActiveDownloads(before)
        }
    }

    @Test fun deniedUploadFails() = runBlocking {
        net.addPeer(FakePeer("dave", mapOf(trackPath to track), denied = setOf(trackPath)))
        downloads.enqueue("dave", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.FAILED, item.status)
        assertTrue(item.error, item.error!!.startsWith("Denied"))
        assertNull("a ban is final: no automatic retry", item.retryAt)
    }

    @Test fun fakeImageIsRejected() = runBlocking {
        val junk = Random(4).nextBytes(5_000)
        net.addPeer(FakePeer("erin", mapOf(fakeImagePath to junk)))
        downloads.enqueue("erin", fakeImagePath, junk.size.toLong())
        val item = finished(fakeImagePath)
        assertEquals(item.error, DownloadStatus.FAILED, item.status)
        assertTrue(item.error, item.error!!.contains("Not a real image"))
    }

    @Test fun pauseKeepsPartialAndResumes() = runBlocking {
        val big = Random(5).nextBytes(400_000)
        val peer = net.addPeer(FakePeer("gina", mapOf(trackPath to big), bytesPerSecond = 200_000))
        downloads.enqueue("gina", trackPath, big.size.toLong())
        val id = withTimeout(20_000) {
            downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.DOWNLOADING } }
        }.first { it.filename == trackPath }.id
        withTimeout(20_000) { downloads.progressOf(id).first { it.bytes > 0 } }
        downloads.pause(id)
        assertEquals(DownloadStatus.PAUSED, downloads.items.value.first { it.id == id }.status)
        kotlinx.coroutines.delay(500)
        val part = File(dir, "partials/" + Messages.md5Hex("gina\u0000$trackPath") + ".part")
        assertTrue("partial kept", part.length() > 0)
        assertEquals("still paused", DownloadStatus.PAUSED, downloads.items.value.first { it.id == id }.status)

        downloads.resume(id)
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertTrue("resumed from an offset", peer.lastOffset > 0)
        assertArrayEquals(big, readSaved(item))
    }

    @Test fun limitStartsDownloadsInQueueOrder() = runBlocking {
        val before = app.settings.current().maxActiveDownloads
        app.settings.setMaxActiveDownloads(1)
        try {
            val a = "$folder\\a-$run.mp3"; val b = "$folder\\b-$run.mp3"; val c = "$folder\\c-$run.mp3"
            val data = Random(6).nextBytes(150_000)
            // ~2 s per file, so "a" is still downloading when "c" is moved to the top below.
            val peer = net.addPeer(FakePeer("hank", mapOf(a to data, b to data, c to data), bytesPerSecond = 75_000))
            // The limit reaches the manager through the settings flow: wait until it uses it, not a fixed time.
            withTimeout(10_000) { while (downloads.activeLimit != 1) kotlinx.coroutines.delay(20) }
            downloads.enqueue("hank", a, data.size.toLong())
            downloads.enqueue("hank", b, data.size.toLong())
            downloads.enqueue("hank", c, data.size.toLong())
            // Reaching the peer takes a variable time on slow emulators: wait for the first request,
            // then give the manager a moment in which a wrongly started second request would show up.
            withTimeout(15_000) { while (peer.queued.isEmpty()) kotlinx.coroutines.delay(20) }
            kotlinx.coroutines.delay(500)
            assertEquals("only one requested", listOf(a), peer.queued.toList())
            downloads.move(downloads.items.value.first { it.filename == c }.id, dev.seeksoul.data.MoveTo.TOP)
            for (path in listOf(a, c, b)) assertEquals(DownloadStatus.COMPLETED, finished(path).status)
            assertEquals(listOf(a, c, b), peer.queued.toList())
        } finally {
            app.settings.setMaxActiveDownloads(before)
        }
    }

    private fun flacFixture(name: String) = javaClass.getResourceAsStream("/flac/$name")!!.readBytes()

    private suspend fun downloadAndCheck(user: String, bytes: ByteArray): DownloadItem {
        val path = "$folder\\$user-$run.flac"
        net.addPeer(FakePeer(user, mapOf(path to bytes)))
        downloads.enqueue(user, path, bytes.size.toLong())
        assertEquals(DownloadStatus.COMPLETED, finished(path).status)
        return withTimeout(30_000) {
            downloads.items.first { l -> l.first { it.filename == path }.check?.state.let { it != null && it != FileCheck.State.CHECKING } }
        }.first { it.filename == path }
    }

    @Test fun flacIsVerifiedAfterDownload() = runBlocking {
        val item = downloadAndCheck("ivan", flacFixture("stereo16-level5.flac"))
        assertEquals(item.check.toString(), FileCheck.State.OK, item.check!!.state)
        assertEquals("Verified: audio matches its MD5 signature", item.check!!.summary)
    }

    @Test fun fakeFlacIsFlagged() = runBlocking {
        val item = downloadAndCheck("judy", flacFixture("stereo16-lowpass16k.flac"))
        assertEquals(item.check.toString(), FileCheck.State.WARNING, item.check!!.state)
        assertTrue(item.check!!.summary, item.check!!.summary.startsWith("Sound stops at"))
    }

    @Test fun damagedFlacIsFlagged() = runBlocking {
        val bytes = flacFixture("stereo16-level8.flac").also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x20).toByte() }
        val item = downloadAndCheck("kate", bytes)
        assertEquals(item.check.toString(), FileCheck.State.DAMAGED, item.check!!.state)
        assertTrue(item.check!!.summary, item.check!!.summary.startsWith("Damaged at 0:00"))
    }

    private fun current(path: String) = downloads.items.value.first { it.filename == path }

    @Test fun offlineUserFailsAndIsRetriedWhenDue() = runBlocking {
        val peer = net.addPeer(FakePeer("frank", mapOf(trackPath to track)).apply { online = false })
        downloads.enqueue("frank", trackPath, track.size.toLong())
        val failed = finished(trackPath)
        assertEquals(DownloadStatus.FAILED, failed.status)
        assertEquals(1, failed.attempts)
        assertEquals(clock + RetryPolicy.delaysMs[0], failed.retryAt)

        downloads.retryDue() // too early: nothing happens
        assertEquals(DownloadStatus.FAILED, current(trackPath).status)

        peer.online = true
        clock += RetryPolicy.delaysMs[0]
        downloads.retryDue()
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertEquals(0, item.attempts)
        assertNull(item.retryAt)
        assertArrayEquals(track, readSaved(item))
    }

    @Test fun retriesEndAfterTheLastWait() = runBlocking {
        net.addPeer(FakePeer("greg", mapOf(trackPath to track)).apply { online = false })
        downloads.enqueue("greg", trackPath, track.size.toLong())
        for (n in 1..RetryPolicy.delaysMs.size) {
            val failed = withTimeout(30_000) {
                downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.FAILED && it.attempts == n } }
            }.first { it.filename == trackPath }
            clock = failed.retryAt!!
            downloads.retryDue()
        }
        // Every wait is used up: the next failure stays, until the user retries by hand.
        val last = withTimeout(30_000) {
            downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.FAILED && it.retryAt == null } }
        }.first { it.filename == trackPath }
        assertEquals(RetryPolicy.delaysMs.size, last.attempts)
        // A retry by hand starts the count again: the next failure is "first try failed", with a retry time.
        downloads.retry(last.id)
        withTimeout(30_000) {
            downloads.items.first { l ->
                l.any { it.filename == trackPath && it.status == DownloadStatus.FAILED && it.attempts == 1 && it.retryAt != null }
            }
        }
        Unit
    }

    @Test fun asksAgainWhenTheUploaderLostItsQueue() = runBlocking {
        val peer = net.addPeer(FakePeer("lena", mapOf(trackPath to track)).apply { holdUploads = true; answersUnknownPlace = false })
        downloads.enqueue("lena", trackPath, track.size.toLong())
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.QUEUED } } }

        // The uploader still has the file in its queue and says so: it is not requested again.
        downloads.requeueQueued()
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.filename == trackPath && it.placeInQueue == 1 } } }
        // Longer than the check waits for an answer, and than the manager's own place request 3 s after queueing.
        kotlinx.coroutines.delay(PLACE_REPLY_WAIT_MS * 3)
        assertEquals(listOf(trackPath), peer.queued.toList())

        // The uploader restarts: its queue is gone and it no longer answers for the file.
        peer.forgetQueue()
        peer.holdUploads = false
        downloads.requeueQueued()
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertEquals(listOf(trackPath, trackPath), peer.queued.toList())
    }

    @Test fun queuedDownloadsFailWhenTheUserIsGone() = runBlocking {
        val peer = net.addPeer(FakePeer("mike", mapOf(trackPath to track)).apply { holdUploads = true })
        downloads.enqueue("mike", trackPath, track.size.toLong())
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.QUEUED } } }
        withTimeout(15_000) { while (peer.queued.isEmpty()) kotlinx.coroutines.delay(20) } // the request has arrived
        peer.goOffline()
        downloads.requeueQueued()
        val failed = finished(trackPath)
        assertEquals(DownloadStatus.FAILED, failed.status)
        assertEquals("mike went offline", failed.error)
        assertEquals(clock + RetryPolicy.delaysMs[0], failed.retryAt)
    }

    @Test fun downloadsGoOnAfterTheConnectionIsRestored() = runBlocking {
        val peer = net.addPeer(FakePeer("rosa", mapOf(trackPath to track)).apply { holdUploads = true })
        downloads.enqueue("rosa", trackPath, track.size.toLong())
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.QUEUED } } }
        net.dropClient()
        // Lost, not failed: the download waits for the connection.
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.WAITING } } }
        assertEquals(dev.seeksoul.slsk.ConnectionState.Error("Connection to server lost"), client.state.value)
        peer.holdUploads = false
        // What the reconnect loop does in the app.
        client.login("device-test", "pw", ServerSocket(0).use { it.localPort }).getOrElse { throw AssertionError("login failed", it) }
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertArrayEquals(track, readSaved(item))
    }

    @Test fun runningTransferGoesOnWhileTheServerReconnects() = runBlocking {
        val big = Random(7).nextBytes(400_000)
        val peer = net.addPeer(FakePeer("tina", mapOf(trackPath to big), bytesPerSecond = 100_000))
        downloads.enqueue("tina", trackPath, big.size.toLong())
        val id = withTimeout(20_000) {
            downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.DOWNLOADING } }
        }.first { it.filename == trackPath }.id
        withTimeout(20_000) { downloads.progressOf(id).first { it.bytes > 0 } }
        net.dropClient()
        withTimeout(15_000) { client.state.first { it is dev.seeksoul.slsk.ConnectionState.Error } }
        // The file comes straight from the user: losing the server doesn't stop it.
        assertEquals(DownloadStatus.DOWNLOADING, current(trackPath).status)
        client.login("device-test", "pw", ServerSocket(0).use { it.localPort }).getOrElse { throw AssertionError("login failed", it) }
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        assertEquals("never restarted", 0L, peer.lastOffset)
        assertArrayEquals(big, readSaved(item))
    }

    @Test fun disconnectStopsARunningTransfer() = runBlocking {
        val big = Random(8).nextBytes(400_000)
        net.addPeer(FakePeer("uma", mapOf(trackPath to big), bytesPerSecond = 100_000))
        downloads.enqueue("uma", trackPath, big.size.toLong())
        val id = withTimeout(20_000) {
            downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.DOWNLOADING } }
        }.first { it.filename == trackPath }.id
        withTimeout(20_000) { downloads.progressOf(id).first { it.bytes > 0 } }
        client.disconnect() // the user's "Disconnect": everything stops and waits
        withTimeout(15_000) { downloads.items.first { l -> l.any { it.id == id && it.status == DownloadStatus.WAITING } } }
        val part = File(dir, "partials/" + Messages.md5Hex("uma\u0000$trackPath") + ".part")
        assertTrue("partial kept", part.length() > 0)
    }

    @Test fun refusesADownloadThatDoesNotFit() = runBlocking {
        free = 10_000
        val peer = net.addPeer(FakePeer("nora", mapOf(trackPath to track)))
        downloads.enqueue("nora", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(DownloadStatus.FAILED, item.status)
        assertTrue(item.error, item.error!!.startsWith("Not enough free space"))
        assertNull("needs the user: no automatic retry", item.retryAt)
        assertEquals("nothing was transferred", -1L, peer.lastOffset)
    }

    @Test fun discFolderIsSavedInsideItsAlbum() = runBlocking {
        val s = app.settings.current()
        assumeTrue("needs the default save location with a folder per album", s.downloadTreeUri == null && s.subfolderPerAlbum)
        val album = "@@share\\Music\\Artist\\SeekSoul Album $run"
        val path = "$album\\CD1\\01-$run.mp3"
        net.addPeer(FakePeer("pia", mapOf(path to track)))
        downloads.enqueue("pia", path, track.size.toLong())
        val item = finished(path)
        assertEquals(item.error, DownloadStatus.COMPLETED, item.status)
        val relative = context.contentResolver.query(
            Uri.parse(item.savedUri!!), arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null,
        )!!.use { c -> c.moveToFirst(); c.getString(0) }
        assertEquals("Music/SeekSoul/SeekSoul Album $run/CD1", relative.trimEnd('/'))
    }

    @Test fun enqueueAllSkipsWhatIsAlreadyListed() = runBlocking {
        val a = "$folder\\a-$run.mp3"; val b = "$folder\\b-$run.mp3"
        assertEquals(2, downloads.enqueueAll("nobody", listOf(a to 1L, a to 1L, b to 1L), baseFolder = folder))
        assertEquals(0, downloads.enqueueAll("nobody", listOf(a to 1L, b to 1L)))
        assertEquals(listOf(a, b), downloads.items.value.map { it.filename })
        assertEquals(folder, current(a).baseFolder)
    }

    @Test fun listIsSavedAndReadBack() = runBlocking {
        net.addPeer(FakePeer("olga", mapOf(trackPath to track)))
        downloads.enqueueAll("olga", listOf(trackPath to track.size.toLong()), baseFolder = folder)
        assertEquals(DownloadStatus.COMPLETED, finished(trackPath).status)
        val store = File(dir, "downloads.json")
        // Saving happens a moment after the change, off the caller's thread.
        withTimeout(10_000) { while (!store.exists() || "COMPLETED" !in store.readText()) kotlinx.coroutines.delay(50) }
        val loaded = DownloadManager.fromJson(JSONArray(store.readText())).single()
        assertEquals(trackPath, loaded.filename)
        assertEquals(DownloadStatus.COMPLETED, loaded.status)
        assertEquals(folder, loaded.baseFolder)
    }

    @Test fun retryTimeSurvivesSavingButOnlyForFailedDownloads() {
        val failed = DownloadItem(1, "u", "a\\b.mp3", 5, DownloadStatus.FAILED, error = "x", attempts = 2, retryAt = 123_456L, baseFolder = "a")
        val done = failed.copy(id = 2, status = DownloadStatus.COMPLETED)
        val (f, d) = DownloadManager.fromJson(JSONArray(DownloadManager.toJson(listOf(failed, done)).toString()))
        assertEquals(failed, f)
        assertNull(d.retryAt)
    }

    @Test fun unreadableListIsKeptAsideNotOverwritten() = runBlocking {
        val store = File(dir, "broken.json").apply { writeText("[{\"id\": 1, \"user\"") } // cut off mid-write
        val other = DownloadManager(context, client, app.settings, FileSaver(context), scope, store, File(dir, "partials2"))
        assertTrue(other.items.value.isEmpty())
        assertEquals("[{\"id\": 1, \"user\"", File(dir, "broken.json.corrupt").readText())
    }

    private companion object {
        const val PLACE_REPLY_WAIT_MS = 1_500L
    }
}
