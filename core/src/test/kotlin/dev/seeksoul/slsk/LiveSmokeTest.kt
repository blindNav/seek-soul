package dev.seeksoul.slsk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue

/** Real-network check. Runs only with SLSK_USER / SLSK_PASS set. */
class LiveSmokeTest {
    @Test
    fun loginAndSearch() = runBlocking {
        val user = System.getenv("SLSK_USER")
        val pass = System.getenv("SLSK_PASS")
        assumeTrue(!user.isNullOrBlank() && !pass.isNullOrBlank())
        val query = System.getenv("SLSK_QUERY") ?: "aphex twin selected ambient"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val client = SoulseekClient(scope, log = { println("[client] $it") })
        try {
            val login = client.login(user!!, pass!!, 52234)
            println("LOGIN: $login state=${client.state.value}")
            check(login.isSuccess)
            val got = ConcurrentLinkedQueue<SearchResponse>()
            scope.launch { client.searchResponses.collect { got += it } }
            delay(500)
            client.search(query)
            delay(25_000)
            val audio = got.flatMap { ResultProcessor.toAudioResults(it) }
            println("RESPONSES=${got.size} USERS=${got.map { it.username }.toSet().size} FILES=${got.sumOf { it.files.size }} AUDIO=${audio.size}")
            println("STATS=" + client.stats.toSortedMap())
            println("FORMATS=" + audio.groupingBy { it.format }.eachCount())
            println("LOSSLESS_24BIT=" + audio.count { AudioFilter(minBitDepth = 24).matches(it) })
            ResultProcessor.process(audio, AudioFilter(), SortOrder.QUALITY).take(5).forEach {
                println("  ${it.format.label} ${it.qualityLabel} slot=${it.slotFree} ${it.file.baseName}")
            }
            check(got.isNotEmpty()) { "no search responses" }
            if (System.getenv("SLSK_BROWSE") == "1") {
                // Try a few free-slot responders: folder contents, then full browse.
                for (resp in got.filter { it.slotFree }.sortedByDescending { it.avgSpeed }.take(4)) {
                    val folder = resp.files.first().folder
                    val fc = runCatching { client.folderContents(resp.username, folder) }
                    println("FOLDER ${resp.username}: " + fc.fold({ "${it.size} dirs, ${it.values.sumOf { l -> l.size }} files" }, { "ERR $it" }))
                    val t0 = System.currentTimeMillis()
                    val br = runCatching { client.browse(resp.username) }
                    println("BROWSE ${resp.username}: " + br.fold(
                        { "${it.folders.size} dirs, ${it.totalFiles} files in ${System.currentTimeMillis() - t0} ms; folder known=${it.exists(folder)} siblings=${it.siblings(folder).size}" },
                        { "ERR $it" },
                    ))
                    if (fc.isSuccess && br.isSuccess) break
                }
            }
        } finally {
            client.disconnect()
            scope.cancel()
        }
    }
}
