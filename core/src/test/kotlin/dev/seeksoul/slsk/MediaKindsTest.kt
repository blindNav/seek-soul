package dev.seeksoul.slsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaKindsTest {
    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun text(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test fun editableImageFormatsAreRecognized() {
        assertEquals(ImageFormat.SVG, ImageFormat.fromExtension("SVG"))
        assertEquals(ImageFormat.TIFF, ImageFormat.fromExtension("tif"))
        assertEquals(ImageFormat.PSD, ImageFormat.fromExtension("psd"))
        listOf("dng", "cr2", "nef", "arw").forEach { assertEquals(ImageFormat.RAW, ImageFormat.fromExtension(it)) }
        assertFalse(ImageFormat.SVG.previewable)
        assertTrue(ImageFormat.JPEG.previewable)
    }

    @Test fun headersMatchClaimedFormat() {
        assertTrue(ImageMagic.matches(ImageFormat.PSD, text("8BPS\u0000\u0001")))
        assertTrue(ImageMagic.matches(ImageFormat.TIFF, bytes(0x49, 0x49, 0x2A, 0x00, 1, 2)))
        assertTrue(ImageMagic.matches(ImageFormat.RAW, bytes(0x4D, 0x4D, 0x00, 0x2A, 1, 2)))
        assertFalse(ImageMagic.matches(ImageFormat.PSD, bytes(0x4D, 0x5A, 0x90, 0x00))) // Windows .exe ("MZ")
        assertFalse(ImageMagic.matches(ImageFormat.TIFF, text("8BPS")))
        assertTrue(ImageMagic.matchesAnyPreviewable(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertFalse(ImageMagic.matchesAnyPreviewable(text("8BPS")))
    }

    @Test fun svgNeedsAnSvgRootAndNoScripts() {
        val svg = "﻿<?xml version=\"1.0\"?>\n<!-- Generator: x -->\n<svg xmlns=\"http://www.w3.org/2000/svg\"><rect/></svg>"
        assertTrue(ImageMagic.matches(ImageFormat.SVG, text(svg)))
        assertFalse(ImageMagic.matches(ImageFormat.SVG, text("<html><body>hi</body></html>")))
        assertFalse(ImageMagic.matches(ImageFormat.SVG, bytes(0x3C, 0x73, 0x76, 0x67, 0x00))) // "<svg" + NUL
        assertFalse(ImageMagic.svgHasActiveContent(svg))
        assertTrue(ImageMagic.svgHasActiveContent("<svg><script>alert(1)</script></svg>"))
        assertTrue(ImageMagic.svgHasActiveContent("<svg onload=\"x()\"></svg>"))
        assertTrue(ImageMagic.svgHasActiveContent("<svg><a href=\"javascript:x()\"/></svg>"))
        assertTrue(ImageMagic.svgHasActiveContent("<svg><foreignObject><div/></foreignObject></svg>"))
        assertFalse(ImageMagic.svgHasActiveContent("<svg><text>on top = yes</text></svg>"))
    }

    @Test fun anyFileResultsAndFilter() {
        val resp = SearchResponse(
            "u", 1,
            listOf(
                SearchFile("a\\song.flac", 1, ""), SearchFile("a\\cover.jpg", 1, ""),
                SearchFile("a\\setup.exe", 1, ""), SearchFile("a\\notes.pdf", 1, ""), SearchFile("a\\book.pdf", 1, ""),
            ),
            slotFree = true, avgSpeed = 1, queueLength = 0,
        )
        val all = MediaKinds.toFileResults(resp)
        assertEquals(listOf(FileKind.AUDIO, FileKind.IMAGE, FileKind.OTHER, FileKind.OTHER, FileKind.OTHER), all.map { it.kind })
        assertEquals(listOf("pdf", "exe"), MediaKinds.topExtensions(all, 2))
        assertEquals(3, all.count(FileFilter(otherOnly = true)::matches))
        assertEquals(2, all.count(FileFilter(extension = "pdf")::matches))
        assertTrue(MediaKinds.isExecutable("APK"))
        assertFalse(MediaKinds.isExecutable("pdf"))
    }
}
