package dev.seeksoul.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadListTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private fun item(id: Long, status: DownloadStatus, file: String = "a\\$id.flac") =
        DownloadItem(id, "u", file, 1_000, status)

    @After fun tearDown() = scope.cancel()

    @Test fun transitionOnlyAppliesFromTheExpectedStates() {
        val list = DownloadList(listOf(item(1, DownloadStatus.STARTING)), scope)
        // A pause lands first...
        assertTrue(list.transition(1, DownloadStatus.STARTING) { it.copy(status = DownloadStatus.PAUSED) } != null)
        // ...so the file connection that arrives just after can't overwrite it.
        assertNull(list.transition(1, DownloadStatus.STARTING) { it.copy(status = DownloadStatus.DOWNLOADING) })
        assertEquals(DownloadStatus.PAUSED, list.get(1)!!.status)
    }

    @Test fun unchangedItemKeepsTheSameList() {
        val list = DownloadList(listOf(item(1, DownloadStatus.FAILED)), scope)
        val before = list.items.value
        assertNull(list.transition(1, DownloadStatus.WAITING) { it.copy(status = DownloadStatus.CONNECTING) })
        assertSame(before, list.items.value)
    }

    @Test fun statusChangesAreSavedAndScheduled() {
        val list = DownloadList(listOf(item(1, DownloadStatus.QUEUED)), scope)
        var saves = 0
        var changes = 0
        list.onSave = { saves++ }
        list.onStatusChange = { changes++ }
        list.mutate(1) { it.copy(placeInQueue = 3) } // not worth a save
        assertEquals(0 to 0, saves to changes)
        list.mutate(1) { it.copy(status = DownloadStatus.STARTING) }
        assertEquals(1 to 1, saves to changes)
    }

    @Test fun bulkChangeIsOneUpdateOneSaveAndOneSchedule() {
        val list = DownloadList(
            listOf(item(1, DownloadStatus.STARTING), item(2, DownloadStatus.QUEUED), item(3, DownloadStatus.SAVING), item(4, DownloadStatus.WAITING)),
            scope,
        )
        list.transition(1, DownloadStatus.STARTING) { it.copy(status = DownloadStatus.DOWNLOADING) }
        list.setProgress(1, 400, 1_000)
        var saves = 0
        val seen = mutableListOf<List<DownloadStatus>>()
        list.onSave = { saves++ }
        list.onStatusChange = { seen += list.value.map { it.status } }

        val paused = list.transitionAll(DownloadStatus.PAUSABLE) { it.copy(status = DownloadStatus.PAUSED) }
        assertEquals(listOf(1L, 2L, 4L), paused.map { it.id })
        assertEquals("keeps what was received", 400L, list.get(1)!!.bytes)
        assertEquals(1, saves)
        // Scheduled once, when nothing is waiting any more: no place is given to the next one.
        val p = DownloadStatus.PAUSED
        assertEquals(listOf(listOf(p, p, DownloadStatus.SAVING, p)), seen)

        val before = list.items.value
        assertTrue(list.transitionAll(setOf(DownloadStatus.FAILED)) { it.copy(status = DownloadStatus.WAITING) }.isEmpty())
        assertSame(before, list.items.value)
        assertEquals(1, saves)
    }

    @Test fun progressStaysOutOfTheListUntilTheStatusChanges() {
        val list = DownloadList(listOf(item(1, DownloadStatus.STARTING)), scope)
        list.transition(1, DownloadStatus.STARTING) { it.copy(status = DownloadStatus.DOWNLOADING) }
        val before = list.items.value
        list.setProgress(1, 400, 1_000)
        assertSame("a progress tick doesn't rebuild the list", before, list.items.value)
        assertEquals(DownloadProgress(400, 1_000), list.progressOf(1).value)
        assertEquals(400L, list.bytesNow(list.get(1)!!))
        // Pausing keeps what was received.
        val paused = list.transition(1, DownloadStatus.DOWNLOADING) { it.copy(status = DownloadStatus.PAUSED) }!!
        assertEquals(400L, paused.bytes)
        // A last tick of the stopped transfer changes nothing.
        list.setProgress(1, 900, 1_000)
        assertEquals(400L, list.bytesNow(list.get(1)!!))
        assertEquals(400L, list.snapshot().single().bytes)
    }

    @Test fun snapshotHasLiveBytes() {
        val list = DownloadList(listOf(item(1, DownloadStatus.STARTING)), scope)
        list.transition(1, DownloadStatus.STARTING) { it.copy(status = DownloadStatus.DOWNLOADING, bytes = 100) }
        list.setProgress(1, 700, 0)
        assertEquals(100L, list.items.value.single().bytes)
        assertEquals(700L, list.snapshot().single().bytes)
    }

    @Test fun progressOfANonRunningDownloadIsNotKept() {
        val list = DownloadList(listOf(item(1, DownloadStatus.PAUSED)), scope)
        list.progressOf(1)
        list.setProgress(1, 500, 0) // nothing to update
        assertEquals(0L, list.bytesNow(list.get(1)!!))
    }

    @Test fun viewsChangeOnlyWhenTheirAnswerDoes() = runBlocking {
        val list = DownloadList(listOf(item(1, DownloadStatus.WAITING), item(2, DownloadStatus.COMPLETED)), scope)
        val keys = list.keys.value
        assertEquals(setOf("u\u0000a\\1.flac", "u\u0000a\\2.flac"), keys)
        assertEquals(1, list.activeCount.value)
        list.mutate(1) { it.copy(status = DownloadStatus.CONNECTING) }
        assertSame("same files: same set", keys, list.keys.value)
        list.mutate(1) { it.copy(status = DownloadStatus.FAILED) }
        withTimeout(1_000) { list.activeCount.first { it == 0 } }
        list.update { it + item(3, DownloadStatus.WAITING) }
        withTimeout(1_000) { list.keys.first { it.size == 3 } }
        Unit
    }
}
