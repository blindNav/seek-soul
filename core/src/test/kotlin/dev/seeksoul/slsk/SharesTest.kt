package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharesTest {
    private fun dir(b: MessageBuilder, name: String, files: List<Pair<String, Long>>) {
        b.str(name).u32(files.size)
        files.forEach { (n, size) -> b.u8(1).str(n).u64(size).str("").u32(1).u32(FileAttr.BITRATE).u32(320) }
    }

    @Test fun parsesShareListAndBuildsTree() {
        val b = MessageBuilder().u32(3)
        dir(b, "@@abc\\Music\\Artist\\Album A", listOf("01.mp3" to 5_000_000L, "cover.jpg" to 200_000L))
        dir(b, "@@abc\\Music\\Artist\\Album B", listOf("01.flac" to 30_000_000L))
        dir(b, "@@abc\\Music\\Other", listOf("x.mp3" to 1L))
        b.u32(0) // unknown
        b.u32(1)
        dir(b, "@@abc\\Private", listOf("p.mp3" to 2L))

        val idx = ShareParser.parseShareList("bob", deflate(b.bytes()))
        assertEquals(5, idx.totalFiles)
        assertEquals(listOf("@@abc"), idx.subfolders(""))
        assertEquals(listOf("@@abc\\Music", "@@abc\\Private"), idx.subfolders("@@abc"))
        assertEquals(listOf("@@abc\\Music\\Artist\\Album A", "@@abc\\Music\\Artist\\Album B"), idx.subfolders("@@abc\\Music\\Artist"))
        assertEquals(listOf("@@abc\\Music\\Artist\\Album B"), idx.siblings("@@abc\\Music\\Artist\\Album A"))
        val a = idx.filesIn("@@abc\\Music\\Artist\\Album A")
        assertEquals("@@abc\\Music\\Artist\\Album A\\01.mp3", a[0].filename)
        assertEquals(320, a[0].bitrate)
        assertTrue(MediaKinds.isImage(a[1]))
        assertTrue(idx.filesIn("@@abc\\Private")[0].isPrivate)
        assertTrue(idx.exists("@@abc\\Music"))
    }

    @Test fun parsesFolderContents() {
        val b = MessageBuilder().u32(77).str("@@abc\\Music\\Artist\\Album A").u32(1)
        dir(b, "@@abc\\Music\\Artist\\Album A", listOf("01.mp3" to 5L, "folder.png" to 6L))
        val (token, folder, contents) = ShareParser.parseFolderContents(deflate(b.bytes()))
        assertEquals(77, token)
        assertEquals("@@abc\\Music\\Artist\\Album A", folder)
        assertEquals(2, contents.values.single().size)
    }

    @Test fun imageFormatsAndFilter() {
        assertEquals(ImageFormat.JPEG, ImageFormat.fromExtension("JPEG"))
        val r = ImageResult("u", SearchFile("a\\b.png", 50_000, ""), ImageFormat.PNG, false, 1, 3)
        assertFalse(ImageFilter(freeSlotOnly = true).matches(r))
        assertFalse(ImageFilter(minSizeKb = 100).matches(r))
        assertTrue(ImageFilter(formats = setOf(ImageFormat.PNG)).matches(r))
    }

    @Test fun folderQueryMatch() {
        assertTrue(MediaKinds.folderMatchesQuery("@@x\\Boards of Canada\\Geogaddi", "boards geogaddi"))
        assertFalse(MediaKinds.folderMatchesQuery("@@x\\Boards of Canada\\Other", "boards geogaddi"))
        assertFalse(MediaKinds.folderMatchesQuery("@@x\\BoC\\Geogaddi live", "geogaddi -live"))
    }
}
