package dev.seeksoul

import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.seeksoul.data.DownloadItem
import dev.seeksoul.data.DownloadManager
import dev.seeksoul.data.DownloadStatus
import dev.seeksoul.data.FileCheck
import dev.seeksoul.data.FileSaver
import dev.seeksoul.slsk.Messages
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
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

    @Before fun setUp(): Unit = runBlocking {
        net = FakeNetwork()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        client = SoulseekClient(scope, host = net.host, port = net.serverPort)
        dir = File(context.cacheDir, "dm-test-$run").apply { mkdirs() }
        downloads = DownloadManager(context, client, app.settings, FileSaver(context), scope, File(dir, "downloads.json"), File(dir, "partials"))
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

    private suspend fun finished(path: String): DownloadItem = withTimeout(30_000) {
        downloads.items.first { list -> list.any { it.filename == path && !it.status.active } }
            .first { it.filename == path }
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

    @Test fun deniedUploadFails() = runBlocking {
        net.addPeer(FakePeer("dave", mapOf(trackPath to track), denied = setOf(trackPath)))
        downloads.enqueue("dave", trackPath, track.size.toLong())
        val item = finished(trackPath)
        assertEquals(item.error, DownloadStatus.FAILED, item.status)
        assertTrue(item.error, item.error!!.startsWith("Denied"))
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
            downloads.items.first { l -> l.any { it.filename == trackPath && it.status == DownloadStatus.DOWNLOADING && it.bytes > 0 } }
        }.first { it.filename == trackPath }.id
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

    @Test fun offlineUserFails() = runBlocking {
        net.addPeer(FakePeer("frank", mapOf(trackPath to track)).apply { online = false })
        downloads.enqueue("frank", trackPath, track.size.toLong())
        assertEquals(DownloadStatus.FAILED, finished(trackPath).status)
    }
}
