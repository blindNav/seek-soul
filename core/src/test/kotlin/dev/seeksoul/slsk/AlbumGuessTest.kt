package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlbumGuessTest {
    private fun guess(p: String) = AlbumGuess.fromPath(p)

    @Test fun artistFolderThenAlbumFolder() {
        assertEquals(AlbumQuery("Boards of Canada", "Geogaddi"),
            guess("@@share\\Music\\Boards of Canada\\Geogaddi (2002) [FLAC]\\01 Ready Lets Go.flac"))
    }

    @Test fun artistDashAlbumFolder() {
        assertEquals(AlbumQuery("Boards of Canada", "Geogaddi"),
            guess("Music\\Boards of Canada - Geogaddi [2002] 24-96\\02 Music Is Math.flac"))
    }

    @Test fun skipsDiscFolders() {
        assertEquals(AlbumQuery("Radiohead", "OK Computer"),
            guess("x\\Radiohead\\OK Computer (1997)\\CD1\\01 Airbag.mp3"))
    }

    @Test fun skipsVinylAndSideFolders() {
        assertEquals(AlbumQuery("Boards of Canada", "Geogaddi"),
            guess("@@x\\Music\\Boards of Canada\\Geogaddi (2002)\\12 Vinyl 01\\01.flac"))
        assertEquals(AlbumQuery("Boards of Canada", "Geogaddi"),
            guess("@@x\\Music\\Boards of Canada\\Geogaddi (2002)\\Side A\\01.flac"))
    }

    @Test fun stripsLeadingYear() {
        assertEquals(AlbumQuery("Aphex Twin", "Selected Ambient Works 85-92"),
            guess("Aphex Twin\\1992 - Selected Ambient Works 85-92\\01 Xtal.flac"))
    }

    @Test fun artistYearAlbumWithTags() {
        assertEquals(AlbumQuery("Boards of Canada", "Geogaddi"),
            guess("@@x\\Boards of Canada - 2002 - Geogaddi (2013 Repress) [24;96 FLAC]\\01.flac"))
    }

    @Test fun rejectsGenericParents() {
        assertNull(guess("@@abcd\\Music\\Some Album\\01.mp3"))
        assertNull(guess("song.mp3"))
    }
}
