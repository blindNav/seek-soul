package dev.seeksoul

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Smoke test of the main screens. Doesn't change any setting. */
@RunWith(AndroidJUnit4::class)
class NavigationTest {
    // Pre-grant notifications so the permission dialog doesn't cover the app.
    @get:Rule(order = 0) val notifications: GrantPermissionRule = GrantPermissionRule.grant("android.permission.POST_NOTIFICATIONS")
    @get:Rule(order = 1) val rule = createAndroidComposeRule<MainActivity>()

    private fun tab(label: String) = rule.onAllNodes(hasText(label) and hasClickAction()).onFirst().performClick()

    @Test fun tabsAndDiagnostics() {
        tab("Downloads")
        rule.waitForIdle()
        tab("Settings")
        // Scroll first: on small screens (CI emulators) it starts below the fold.
        rule.onNodeWithText("Save location").performScrollTo().assertIsDisplayed()
        rule.onNode(hasText("Diagnostics") and hasClickAction()).performScrollTo().performClick()
        rule.onNodeWithTag("diagnostics").assertIsDisplayed()
        rule.onNodeWithText("Copy report").assertExists()
    }

    @Test fun searchScreenShows() {
        tab("Settings")
        tab("Search")
        rule.onNodeWithText("Artist, album or track").assertExists()
    }
}
