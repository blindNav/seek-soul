package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransfersTest {
    private val album = "@@share\\Music\\Artist\\Album"

    @Test fun retryWaitsGrowAndThenEnd() {
        assertEquals(60_000L, RetryPolicy.nextDelayMs(0))
        assertEquals(RetryPolicy.delaysMs.sorted(), RetryPolicy.delaysMs)
        assertEquals(RetryPolicy.delaysMs.last(), RetryPolicy.nextDelayMs(RetryPolicy.delaysMs.size - 1))
        assertNull(RetryPolicy.nextDelayMs(RetryPolicy.delaysMs.size))
    }

    @Test fun onlyRefusalsAboutLimitsAreRetried() {
        for (r in listOf("Too many files", "Too many megabytes", "Pending shutdown.", "User limit of 500 megabytes exceeded")) {
            assertTrue(r, RetryPolicy.isTransientDenial(r))
        }
        for (r in listOf("File not shared.", "Banned", "Cancelled", "File read error.", "Share something first", "")) {
            assertFalse(r, RetryPolicy.isTransientDenial(r))
        }
    }

    @Test fun fileInAnAlbumFolder() {
        assertEquals(listOf("Album"), SavePath.folders("$album\\01 Song.flac"))
        assertEquals(listOf("Album"), SavePath.folders("$album\\01 Song.flac", baseFolder = album))
        assertEquals(listOf("Album"), SavePath.folders("@@share/Music/Artist/Album/01 Song.flac"))
    }

    @Test fun discAndScanFoldersStayInsideTheirAlbum() {
        // A single file: its own folder is "CD1", which says nothing without the album above it.
        assertEquals(listOf("Album", "CD1"), SavePath.folders("$album\\CD1\\01 Song.flac"))
        assertEquals(listOf("Album", "Scans"), SavePath.folders("$album\\Scans\\front.jpg"))
        // A whole album: everything below the chosen folder keeps its place.
        assertEquals(listOf("Album", "CD2"), SavePath.folders("$album\\CD2\\01 Song.flac", baseFolder = album))
        assertEquals(listOf("Album", "CD2", "Scans"), SavePath.folders("$album\\CD2\\Scans\\a.jpg", baseFolder = album))
        assertEquals(listOf("Album", "Bonus"), SavePath.folders("$album\\Bonus\\x.flac", baseFolder = album))
        // The chosen folder is itself a disc folder.
        assertEquals(listOf("Album", "Disc 2"), SavePath.folders("$album\\Disc 2\\x.flac", baseFolder = "$album\\Disc 2"))
    }

    @Test fun artistFolderKeepsItsAlbums() {
        val artist = "@@share\\Music\\Artist"
        assertEquals(listOf("Artist", "Album", "CD1"), SavePath.folders("$album\\CD1\\x.flac", baseFolder = artist))
    }

    @Test fun oddPaths() {
        assertEquals(emptyList<String>(), SavePath.folders("song.flac"))
        assertEquals(listOf("CD1"), SavePath.folders("CD1\\song.flac"))
        // A base folder the file is not in is ignored.
        assertEquals(listOf("Album"), SavePath.folders("$album\\x.flac", baseFolder = "@@share\\Other"))
        val deep = (1..20).joinToString("\\") { "d$it" }
        assertEquals(SavePath.MAX_DEPTH, SavePath.folders("$deep\\x.flac", baseFolder = "d1").size)
    }
}
