package dev.seeksoul

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.seeksoul.data.BackupDocuments
import dev.seeksoul.data.BackupManager
import dev.seeksoul.data.DownloadManager
import dev.seeksoul.data.FileSaver
import dev.seeksoul.data.RestoredSettings
import dev.seeksoul.data.Settings
import dev.seeksoul.slsk.ConnectionState
import dev.seeksoul.slsk.SoulseekClient
import dev.seeksoul.slsk.fake.FakeNetwork
import dev.seeksoul.ui.settings.BackupCard
import dev.seeksoul.ui.settings.SettingsScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Backup and restore against documents in memory. Puts the app's own settings back afterwards. */
@RunWith(AndroidJUnit4::class)
class BackupTest {
    @get:Rule val rule = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = context.applicationContext as SeekSoulApp
    private val settings = app.settings
    private lateinit var original: Settings

    private class Documents : BackupDocuments {
        val files = ConcurrentHashMap<Uri, String>()
        val readOnly = ConcurrentHashMap.newKeySet<Uri>()
        override fun keepAccess(uri: Uri) { if (uri in readOnly) throw SecurityException("read-only") }
        override fun releaseAccess(uri: Uri) = Unit
        override fun canWrite(uri: Uri) = uri !in readOnly
        override fun read(uri: Uri) = files[uri] ?: throw FileNotFoundException()
        override fun write(uri: Uri, text: String) { files[uri] = text }
        override fun name(uri: Uri) = uri.lastPathSegment!!
    }

    private val docs = Documents()
    private val a = Uri.parse("content://test/a.json")
    private val b = Uri.parse("content://test/b.json")

    private lateinit var net: FakeNetwork
    private lateinit var scope: CoroutineScope
    private lateinit var client: SoulseekClient
    private lateinit var dir: File
    private lateinit var downloads: DownloadManager
    private lateinit var backup: BackupManager
    private val connects = AtomicInteger()

    @Before fun setUp(): Unit = runBlocking {
        original = settings.current()
        settings.setBackupFile(null, null)
        settings.setBackupAutoSync(true)
        settings.setBackupIncludePassword(false)
        settings.setCredentials("anna", "anna-pw")
        net = FakeNetwork()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        client = SoulseekClient(scope, net.host, net.serverPort)
        dir = File(context.cacheDir, "backup-test-${System.nanoTime()}").apply { mkdirs() }
        downloads = DownloadManager(context, client, settings, FileSaver(context), scope, File(dir, "downloads.json"), File(dir, "partials"))
        backup = BackupManager(context, settings, downloads, client, scope, docs, DEBOUNCE_MS) { connects.incrementAndGet() }
        docs.files[a] = backupOf("anna")
        docs.files[b] = backupOf("ben")
    }

    @After fun tearDown(): Unit = runBlocking {
        scope.cancel(); client.disconnect(); net.close(); dir.deleteRecursively()
        with(original) {
            settings.restore(RestoredSettings("-", "", autoConnect, theme, dynamicColor, subfolderPerAlbum, listenPort, downloadTreeUri, downloadFolderLabel))
            settings.setCredentials(username, password)
            settings.setBackupFile(backupUri, backupLabel)
            settings.setBackupAutoSync(backupAutoSync)
            settings.setBackupIncludePassword(backupIncludePassword)
        }
    }

    private fun backupOf(user: String, password: String? = null) = JSONObject().apply {
        put("format", BackupManager.FORMAT); put("version", BackupManager.FORMAT_VERSION)
        put("settings", JSONObject().put("username", user).apply { password?.let { put("password", it) } })
        put("downloads", org.json.JSONArray().put(JSONObject()
            .put("id", 1).put("user", "peer").put("file", "a\\$user.mp3").put("size", 5).put("status", "WAITING").put("bytes", 0)))
    }.toString()

    private suspend fun changeASetting() = settings.setDynamicColor(!settings.current().dynamicColor)
    private suspend fun autoSyncTime() = delay(DEBOUNCE_MS * 4)

    private suspend fun loginAsAnna() {
        client.login("anna", "anna-pw", ServerSocket(0).use { it.localPort }).getOrThrow()
    }

    @Test fun restoredFileBecomesTheTargetInsteadOfTheOldOne() = runBlocking {
        backup.replace(a).getOrThrow()
        val inA = docs.files[a]
        backup.restore(b).getOrThrow()
        assertEquals(b.toString(), settings.current().backupUri)
        changeASetting()
        autoSyncTime()
        assertEquals("the old file is left alone", inA, docs.files[a])
        assertTrue("the new one is synced", docs.files[b]!!.contains("exportedAt"))
    }

    @Test fun readOnlyFileIsRestoredButTheTargetStaysAndThisIsSaid() = runBlocking {
        backup.replace(a).getOrThrow()
        docs.readOnly += b
        val message = backup.restore(b).getOrThrow()
        assertEquals(a.toString(), settings.current().backupUri)
        assertTrue(message, message.contains("backups still go to a.json"))
    }

    @Test fun unreadableFileDoesNotBecomeTheTarget() = runBlocking {
        backup.replace(a).getOrThrow()
        docs.files[b] = "not a backup"
        assertTrue(backup.restore(b).isFailure)
        assertEquals(a.toString(), settings.current().backupUri)
        assertEquals("anna", settings.current().username)
    }

    @Test fun anotherAccountWithoutPasswordWaitsForTheUser() = runBlocking {
        loginAsAnna()
        val message = backup.restore(b).getOrThrow()
        val s = settings.current()
        assertEquals("ben", s.username)
        assertEquals("anna's password is not ben's", "", s.password)
        assertEquals(ConnectionState.Disconnected, client.state.value)
        delay(300)
        assertEquals("no login", 0, connects.get())
        assertTrue("nothing was asked for", downloads.items.value.none { it.inFlight })
        assertTrue(message, message.contains("Enter your password"))
    }

    @Test fun anotherAccountWithPasswordLogsIn() = runBlocking {
        loginAsAnna()
        docs.files[b] = backupOf("ben", "ben-pw")
        backup.restore(b).getOrThrow()
        assertEquals("ben" to "ben-pw", settings.current().let { it.username to it.password })
        withTimeout(5_000) { while (connects.get() == 0) delay(20) }
        assertEquals(1, connects.get())
    }

    @Test fun cleanInstallWithoutPasswordWaitsForTheUser() = runBlocking {
        settings.setCredentials("", "")
        backup.restore(b).getOrThrow()
        assertEquals("ben" to "", settings.current().let { it.username to it.password })
        delay(300)
        assertEquals(0, connects.get())
        assertEquals(b.toString(), settings.current().backupUri)
    }

    @Test fun sameAccountKeepsItsPasswordAndSession() = runBlocking {
        loginAsAnna()
        backup.restore(a).getOrThrow()
        assertEquals("anna-pw", settings.current().password)
        assertTrue(client.isLoggedIn)
    }

    @Test fun backupWithoutAnAccountKeepsTheCurrentOne() = runBlocking {
        docs.files[b] = backupOf("")
        backup.restore(b).getOrThrow()
        assertEquals("anna" to "anna-pw", settings.current().let { it.username to it.password })
    }

    // ------------------------------------------------------------------ the picker

    /** Shows the card; every file picker "returns" [picked] at once. */
    private fun showCard(picked: Uri) {
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    dispatchResult(requestCode, picked)
                }
            }
        }
        rule.setContent {
            val s by settings.settings.collectAsState(null)
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                Column(Modifier.verticalScroll(rememberScrollState())) { s?.let { BackupCard(it, backup, settings) } }
            }
        }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("Use existing…")).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Use existing…").performScrollTo().performClick()
        rule.onNodeWithText("Use this file?").assertExists()
    }

    @Test fun pickingAnExistingFileLeavesItAloneUntilTheUserChooses() = runBlocking {
        val before = docs.files[b]
        showCard(b)
        changeASetting()
        autoSyncTime()
        assertEquals(before, docs.files[b])
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        changeASetting()
        autoSyncTime()
        assertEquals(before, docs.files[b])
        assertNull(settings.current().backupUri)
    }

    @Test fun pendingWritesWaitWhileTheCurrentFileIsPickedAgain() = runBlocking {
        backup.replace(a).getOrThrow()
        autoSyncTime() // choosing the file was a change too
        val before = docs.files[a]
        showCard(a)
        changeASetting()
        autoSyncTime()
        assertEquals("held while the question is open", before, docs.files[a])
        rule.onNodeWithText("Cancel").performClick()
        rule.waitForIdle()
        withTimeout(5_000) { while (docs.files[a] == before) delay(20) }
    }

    @Test fun replaceOverwritesTheFile() = runBlocking {
        val before = docs.files[b]
        showCard(b)
        rule.onNodeWithText("Replace with this device's data").performClick()
        withTimeout(5_000) { while (docs.files[b] == before) delay(20) }
        assertEquals("anna", JSONObject(docs.files[b]!!).getJSONObject("settings").getString("username"))
        assertEquals(b.toString(), settings.current().backupUri)
        assertNotEquals(before, docs.files[b])
    }

    @Test fun restoreFromThePickerAppliesTheFile() = runBlocking {
        showCard(b)
        rule.onNodeWithText("Restore").performClick()
        withTimeout(5_000) { while (settings.current().username != "ben" || downloads.items.value.isEmpty()) delay(20) }
        withTimeout(5_000) { while (settings.current().backupUri != b.toString()) delay(20) }
    }

    @Test fun accountFormFollowsARestore() = runBlocking {
        rule.setContent { SettingsScreen() }
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("anna") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        backup.restore(b).getOrThrow()
        rule.waitUntil(5_000) { rule.onAllNodes(hasText("ben") and hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasText("Password") and hasSetTextAction()).assertTextContains("")
        Unit
    }

    private companion object {
        const val DEBOUNCE_MS = 300L
    }
}
