package dev.seeksoul.ui.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class UniqueResultsTest {
    private val results = UniqueResults<Pair<String, String>>(max = 3) { "${it.first}\u0000${it.second}" }

    @Test fun repeatedHitsAreDroppedWithinAndAcrossBatches() {
        results.add(listOf("ann" to "a.mp3", "ann" to "a.mp3"))
        results.add(listOf("ann" to "a.mp3", "bob" to "a.mp3")) // the same path from another user stays
        assertEquals(listOf("ann" to "a.mp3", "bob" to "a.mp3"), results.items.value)
        val before = results.items.value
        results.add(listOf("bob" to "a.mp3"))
        assertSame("nothing new: no redraw", before, results.items.value)
    }

    @Test fun repeatsDontUseUpTheLimit() {
        results.add(List(10) { "ann" to "a.mp3" } + listOf("ann" to "b.mp3", "ann" to "c.mp3", "ann" to "d.mp3"))
        assertEquals(listOf("a.mp3", "b.mp3", "c.mp3"), results.items.value.map { it.second })
    }

    @Test fun theSameSearchAgainShowsItsResultsAgain() {
        results.add(listOf("ann" to "a.mp3"))
        results.clear()
        assertEquals(emptyList<Any>(), results.items.value)
        results.add(listOf("ann" to "a.mp3"))
        assertEquals(1, results.items.value.size)
    }
}
