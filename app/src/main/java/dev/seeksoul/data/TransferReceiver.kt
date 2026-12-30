package dev.seeksoul.data

import android.content.Context
import android.net.Uri
import dev.seeksoul.slsk.FileConnection
import dev.seeksoul.slsk.ImageFormat
import dev.seeksoul.slsk.flac.FlacChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives a file once its uploader connects: resumes from the partial file, saves the finished
 * file to the download folder and checks FLAC files. Each step goes through
 * [DownloadList.transition], so a pause or cancel at any moment wins.
 */
internal class TransferReceiver(
    private val context: Context,
    private val settings: SettingsRepository,
    private val saver: FileSaver,
    private val list: DownloadList,
    private val rt: DownloadRuntime,
    private val parts: PartFiles,
    private val scope: CoroutineScope,
) {
    /** One file check at a time: decoding is CPU-heavy. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val checkDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val checkJobs = ConcurrentHashMap<Long, Job>()
    /** One copy at a time onto the storage that holds the partial files: room is kept for only one (see [OfferHandler.spaceNeeded]). */
    private val sameStorageCopy = Mutex()

    suspend fun onFileConnection(fc: FileConnection) {
        val id = rt.transferTokens.entries.firstOrNull { it.value == fc.username to fc.transferToken }?.key ?: return
        val item = list.get(id)?.takeIf { it.status == DownloadStatus.STARTING } ?: return
        // Claim the offer: a second connection with the same token (some clients retry) must not
        // take over, or unregister, the one already receiving.
        if (!rt.transferTokens.remove(id, fc.username to fc.transferToken)) return

        val part = parts.of(item)
        var offset = if (part.exists()) part.length() else 0L
        if (offset > item.size) { part.delete(); offset = 0 }

        // Registered before the status changes: from here on a pause or cancel closes this connection.
        rt.liveConnections[id] = fc.connection
        try {
            list.transition(id, DownloadStatus.STARTING) {
                // Another size: a newer offer, for a changed file, came in between.
                if (it.size != item.size) it else it.copy(status = DownloadStatus.DOWNLOADING, bytes = offset, error = null)
            } ?: return // paused, cancelled or timed out meanwhile
            rt.startTimeouts.remove(id)?.cancel()
            rt.placeReplies.remove(id)
            list.setProgress(id, offset, 0)

            // Paused, cancelled, removed, or set back to waiting because the connection was lost; or
            // paused and resumed so fast that a newer transfer of the same file is running now.
            fun stopped() = rt.liveConnections[id] !== fc.connection || list.get(id)?.status != DownloadStatus.DOWNLOADING

            try {
                fc.connection.socket.soTimeout = 60_000
                fc.sendOffset(offset)
                receive(id, fc, part, offset, item.size) { rt.liveConnections[id] === fc.connection }
            } catch (e: Exception) {
                if (stopped()) return
                // The partial file is kept, so a retry continues from here.
                val full = e is IOException && e.message?.contains("ENOSPC") == true
                val reason = when {
                    full -> "Storage is full"
                    e is EOFException -> "Connection closed by user"
                    else -> e.message ?: "Transfer interrupted"
                }
                rt.fail(id, reason, retry = !full, madeProgress = part.length() > offset, from = setOf(DownloadStatus.DOWNLOADING))
                return
            }
            list.transition(id, DownloadStatus.DOWNLOADING) { it.copy(status = DownloadStatus.SAVING, bytes = item.size) } ?: return
            // Everything arrived. Saving can wait for other files: don't keep the uploader's slot until then.
            fc.connection.close()
            complete(id, item, part)
        } finally {
            rt.liveConnections.remove(id, fc.connection)
        }
    }

    /** Appends to [part] while [current]: a transfer that was replaced must not write to the new one's file. */
    private fun receive(id: Long, fc: FileConnection, part: File, offset: Long, size: Long, current: () -> Boolean) {
        val input = fc.connection.input
        val buf = ByteArray(128 * 1024)
        var total = offset
        var lastTick = System.nanoTime()
        var lastBytes = total
        FileOutputStream(part, true).use { out ->
            while (total < size) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), size - total).toInt())
                if (n < 0) throw EOFException()
                if (!current()) throw IOException("Transfer was stopped")
                out.write(buf, 0, n)
                total += n
                val now = System.nanoTime()
                if (now - lastTick > PROGRESS_INTERVAL_NS) {
                    list.setProgress(id, total, (total - lastBytes) * 1_000_000_000L / (now - lastTick))
                    lastTick = now
                    lastBytes = total
                }
            }
        }
    }

    /** The whole file is here ([DownloadStatus.SAVING]): check it, then move it to the download folder. */
    private suspend fun complete(id: Long, item: DownloadItem, part: File) {
        val imageFormat = ImageFormat.fromExtension(item.name.substringAfterLast('.', ""))
        if (imageFormat != null && !FileSaver.isRealImage(part, imageFormat)) {
            // Only if it is still ours: after a cancel and retry, a new transfer may be using the file.
            if (rt.fail(id, "Not a real image file, deleted for safety", from = setOf(DownloadStatus.SAVING)) != null) part.delete()
            return
        }
        val s = settings.current()
        val done = if (DownloadManager.copiedOnSameStorage(s.downloadTreeUri)) sameStorageCopy.withLock { save(id, item, part, s) }
        else save(id, item, part, s)
        if (done != null && item.isFlac && s.checkFlac) startCheck(done)
    }

    /** Copies the file to the download folder and deletes [part]. Returns the completed item, or null. */
    private suspend fun save(id: Long, item: DownloadItem, part: File, s: Settings): DownloadItem? {
        // Cancelled while it waited for its turn: the partial file is gone, or belongs to a new transfer.
        if (list.get(id)?.status != DownloadStatus.SAVING) return null
        val uri = try {
            saver.save(part, item.name, item.saveFolders, s)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Needs the user (folder access lost, storage full): trying again by itself would not help.
            rt.fail(id, e.message ?: "Could not save the file", from = setOf(DownloadStatus.SAVING))
            return null
        }
        val done = list.transition(id, DownloadStatus.SAVING) {
            it.copy(status = DownloadStatus.COMPLETED, bytes = item.size, savedUri = uri.toString(), attempts = 0, retryAt = null)
        }
        // After the change, not before: if it was cancelled meanwhile, the cancel already deleted
        // the partial file, and a new transfer of the same file may be writing to it again.
        if (done != null) part.delete()
        if (done == null) {
            // Cancelled or removed while it was being saved: don't leave the file behind.
            saver.delete(uri)
            return null
        }
        AppLog.i("Downloaded ${item.name} from ${item.username}")
        return done
    }

    /** Checks a finished FLAC file again (e.g. after the check was interrupted). */
    fun recheck(id: Long) {
        val item = list.get(id) ?: return
        if (item.status == DownloadStatus.COMPLETED && item.isFlac && item.savedUri != null) startCheck(item)
    }

    fun cancelCheck(id: Long) {
        checkJobs.remove(id)?.cancel()
    }

    private fun startCheck(item: DownloadItem) {
        val uri = Uri.parse(item.savedUri ?: return)
        checkJobs.remove(item.id)?.cancel()
        list.mutate(item.id) { it.copy(check = FileCheck(FileCheck.State.CHECKING, "Checking file…")) }
        checkJobs[item.id] = scope.launch(checkDispatcher) {
            val job = coroutineContext[Job]
            val result = try {
                val report = context.contentResolver.openInputStream(uri)?.use { input ->
                    FlacChecker.check(input, isCancelled = { job?.isActive == false })
                } ?: throw IOException("file is gone")
                DownloadManager.toFileCheck(report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FileCheck(FileCheck.State.WARNING, "Couldn't check the file: ${e.message ?: e.javaClass.simpleName}")
            }
            if (result.state != FileCheck.State.OK) AppLog.w("${item.name}: ${result.summary}")
            list.mutate(item.id) { it.copy(check = result) }
            checkJobs.remove(item.id, job)
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_NS = 500_000_000L
    }
}
