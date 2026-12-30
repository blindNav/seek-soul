package dev.seeksoul

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.seeksoul.data.Settings
import dev.seeksoul.slsk.fake.FakeNetwork
import dev.seeksoul.slsk.fake.FakePeer
import dev.seeksoul.ui.search.SearchScreen
import dev.seeksoul.ui.search.SearchViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The search screen with the app's own client, connected to the fake network. */
@RunWith(AndroidJUnit4::class)
class SearchFolderTest {
    @get:Rule val rule = createComposeRule()

    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SeekSoulApp
    private val net = FakeNetwork()
    private lateinit var original: Settings
    private val user = "peer-${System.nanoTime()}"
    private val album = "@@share\\Music\\Artist\\Album"
    private val tracks = listOf("01 Needle.mp3", "02 Other.mp3", "03 Third.mp3").map { "$album\\$it" }

    @Before fun setUp(): Unit = runBlocking {
        original = app.settings.current()
        app.settings.setServer(net.host, net.serverPort)
        app.settings.setCredentials("search-test", "pw")
        app.connect().getOrThrow()
    }

    @After fun tearDown(): Unit = runBlocking {
        mine().forEach { app.downloads.remove(it.id) }
        app.client.disconnect()
        net.close()
        app.settings.setServer(original.serverHost, original.serverPort)
        app.settings.setCredentials(original.username, original.password)
    }

    private fun mine() = app.downloads.items.value.filter { it.username == user }

    @Test fun allStaysUntilTheWholeFolderIsQueued() {
        net.addPeer(FakePeer(user, tracks.associateWith { ByteArray(1_000) }).apply { holdUploads = true })
        lateinit var vm: SearchViewModel
        rule.runOnUiThread { vm = SearchViewModel(app) }
        rule.setContent { SearchScreen(onOpenSettings = {}, vm = vm) }
        rule.runOnUiThread {
            vm.folderNameMatch.value = false
            vm.query.value = "needle"
            vm.search()
        }
        rule.waitUntil(15_000) { rule.onAllNodes(hasText("All")).fetchSemanticsNodes().isNotEmpty() }

        // The only track that matched is queued by itself: the folder has two more.
        rule.runOnUiThread { vm.download(vm.ui.value.files.single()) }
        rule.waitUntil(5_000) { vm.queuedKeys.value.contains("$user\u0000${tracks[0]}") }
        rule.waitForIdle()
        rule.onNodeWithText("All").assertExists().performClick()

        rule.waitUntil(15_000) { mine().size == 3 }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("All")).fetchSemanticsNodes().isEmpty() }
        rule.onNodeWithContentDescription("Queued").assertExists()
        assertEquals(tracks, mine().map { it.filename }.sorted())
    }
}
