package dev.seeksoul.data

import android.content.Context
import android.text.format.Formatter
import dev.seeksoul.slsk.Messages
import dev.seeksoul.slsk.PeerEvent
import dev.seeksoul.slsk.RetryPolicy
import dev.seeksoul.slsk.SoulseekClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** Where unfinished downloads are kept: one file per user and remote path. */
internal class PartFiles(val dir: File) {
    fun of(item: DownloadItem) = File(dir, Messages.md5Hex(item.username + "\u0000" + item.filename) + ".part")
}

/**
 * Answers what uploaders say about our downloads: an upload offer (accepted when the download is
 * still wanted and fits), a place in their queue, a refusal or a failed upload.
 */
internal class OfferHandler(
    private val context: Context,
    private val client: SoulseekClient,
    private val settings: SettingsRepository,
    private val list: DownloadList,
    private val rt: DownloadRuntime,
    private val parts: PartFiles,
    private val scope: CoroutineScope,
    /** Free bytes on the storage that holds unfinished downloads. */
    private val freeSpace: () -> Long,
) {
    suspend fun onPeerEvent(e: PeerEvent) {
        when (e) {
            is PeerEvent.UploadOffer -> onOffer(e)
            is PeerEvent.PlaceInQueue -> list.findActive(e.username, e.filename)?.let { item ->
                rt.placeReplies[item.id] = System.nanoTime()
                list.mutate(item.id) { it.copy(placeInQueue = e.place) }
            }
            is PeerEvent.UploadDenied -> list.findActive(e.username, e.filename)?.let {
                if (it.status != DownloadStatus.SAVING) {
                    rt.fail(it.id, "Denied: ${e.reason}", retry = RetryPolicy.isTransientDenial(e.reason))
                }
            }
            is PeerEvent.UploadFailed -> list.findActive(e.username, e.filename)?.let {
                if (it.status != DownloadStatus.DOWNLOADING && it.status != DownloadStatus.SAVING) {
                    rt.fail(it.id, "Upload failed on the user's side", retry = true, from = DownloadStatus.OFFERABLE)
                }
            }
        }
    }

    private suspend fun onOffer(e: PeerEvent.UploadOffer) {
        val item = list.value.firstOrNull {
            it.username == e.username && it.filename == e.filename && it.status in DownloadStatus.OFFERABLE
        }
        if (item == null) {
            answer(e, allowed = false)
            return
        }
        val missing = spaceShortfall(item, e.size, DownloadManager.copiedOnSameStorage(settings.current().downloadTreeUri))
        if (missing != null) {
            answer(e, allowed = false)
            rt.fail(item.id, "Not enough free space: ${Formatter.formatShortFileSize(context, missing)} more needed")
            return
        }
        // The uploader has another version of the file now: what we have can't be continued with it.
        val replaced = e.size != item.size
        rt.transferTokens[item.id] = e.username to e.token
        // Paused or cancelled while the space was checked: the offer is no longer wanted.
        val started = list.transition(item.id, *DownloadStatus.OFFERABLE.toTypedArray()) {
            it.copy(status = DownloadStatus.STARTING, size = e.size, bytes = if (replaced) 0 else it.bytes, placeInQueue = null)
        }
        if (started == null) {
            rt.transferTokens.remove(item.id, e.username to e.token)
            answer(e, allowed = false)
            return
        }
        // No transfer can be using it: the new one starts only after the answer below, and an older
        // offer's connection no longer fits the item (see TransferReceiver).
        if (replaced) parts.of(item).delete()
        // Some clients offer the same file twice: only the newest offer's timer counts.
        rt.startTimeouts.put(
            item.id,
            scope.launch {
                delay(DownloadManager.START_TIMEOUT_MS)
                rt.fail(
                    item.id, "Peer could not open a file connection (both sides may be firewalled)",
                    retry = true, from = setOf(DownloadStatus.STARTING),
                )
            },
        )?.cancel()
        answer(e, allowed = true) {
            rt.fail(item.id, "Lost connection to ${e.username}", retry = true, from = setOf(DownloadStatus.STARTING))
        }
    }

    /**
     * Answers an upload offer without holding up the events behind it: reaching the user again
     * can take half a minute, and events that pile up meanwhile would be dropped.
     */
    private fun answer(e: PeerEvent.UploadOffer, allowed: Boolean, onFailure: () -> Unit = {}) {
        scope.launch(Dispatchers.IO) {
            try {
                client.answerTransfer(e.username, e.token, allowed, if (allowed) null else "Cancelled")
            } catch (ex: CancellationException) {
                throw ex
            } catch (_: Exception) {
                onFailure()
            }
        }
    }

    /** Bytes missing to receive [item], or null when there is room. */
    private fun spaceShortfall(item: DownloadItem, size: Long, copiedOnSameStorage: Boolean): Long? {
        // The partial file counts also when it can't be continued: it is deleted, which frees as much.
        val mine = (size - parts.of(item).length()).coerceAtLeast(0)
        val others = list.value.filter { it.id != item.id }
        val needed = spaceNeeded(size, mine, others, copiedOnSameStorage, list::bytesNow)
        return (needed - freeSpace()).takeIf { it > 0 }
    }

    companion object {
        /**
         * Free bytes needed to receive a file of [size] with [remaining] bytes to go, next to the
         * downloads in [others]: what is still to arrive for all of them, and one finished copy when
         * files are saved on the same storage. One is enough, the largest: [TransferReceiver] saves
         * those one at a time and deletes the original before the next.
         */
        fun spaceNeeded(
            size: Long, remaining: Long, others: List<DownloadItem>, copiedOnSameStorage: Boolean, bytesNow: (DownloadItem) -> Long,
        ): Long {
            val receiving = others.filter { it.status == DownloadStatus.STARTING || it.status == DownloadStatus.DOWNLOADING }
            val arriving = remaining + receiving.sumOf { (it.size - bytesNow(it)).coerceAtLeast(0) }
            val copy = if (!copiedOnSameStorage) 0L else {
                val saving = others.filter { it.status == DownloadStatus.SAVING }
                maxOf(size, (receiving + saving).maxOfOrNull { it.size } ?: 0L)
            }
            return arriving + copy + DownloadManager.SPACE_MARGIN_BYTES
        }
    }
}
