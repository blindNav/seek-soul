package dev.seeksoul.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SpaceNeededTest {
    private val mib = 1024L * 1024
    private val margin = DownloadManager.SPACE_MARGIN_BYTES
    private fun item(id: Long, status: DownloadStatus, size: Long, bytes: Long = 0) =
        DownloadItem(id, "u", "a\\$id.flac", size, status, bytes)
    private fun needed(size: Long, remaining: Long, others: List<DownloadItem>, sameStorage: Boolean = true) =
        OfferHandler.spaceNeeded(size, remaining, others, sameStorage) { it.bytes }

    @Test fun countsWhatIsStillToArriveAndOneCopy() {
        val other = item(2, DownloadStatus.DOWNLOADING, 100 * mib, bytes = 40 * mib)
        assertEquals((100 + 60 + 100) * mib + margin, needed(100 * mib, 100 * mib, listOf(other)))
        assertEquals("elsewhere: no copy here", (100 + 60) * mib + margin, needed(100 * mib, 100 * mib, listOf(other), sameStorage = false))
    }

    @Test fun theLargestPendingCopyIsReserved() {
        val big = item(2, DownloadStatus.DOWNLOADING, 500 * mib, bytes = 500 * mib)
        assertEquals((10 + 500) * mib + margin, needed(10 * mib, 10 * mib, listOf(big)))
        // Its original is on disk already, but its copy isn't.
        assertEquals((10 + 500) * mib + margin, needed(10 * mib, 10 * mib, listOf(big.copy(status = DownloadStatus.SAVING))))
    }

    @Test fun downloadsNotRunningTakeNothing() {
        val idle = listOf(DownloadStatus.WAITING, DownloadStatus.QUEUED, DownloadStatus.PAUSED, DownloadStatus.COMPLETED)
            .mapIndexed { i, s -> item(i + 2L, s, 900 * mib) }
        assertEquals(20 * mib + margin, needed(10 * mib, 10 * mib, idle))
    }
}
