package com.biskyt.myplexplayer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasText
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.testutil.FakeTmdb
import com.biskyt.myplexplayer.testutil.Navigators
import com.biskyt.myplexplayer.testutil.TestApp
import com.biskyt.myplexplayer.testutil.click
import com.biskyt.myplexplayer.testutil.createUiComposeRule
import com.biskyt.myplexplayer.testutil.settle
import com.biskyt.myplexplayer.testutil.waitAdvancingClock
import com.biskyt.myplexplayer.testutil.waitForText
import com.biskyt.myplexplayer.ui.settings.TmdbKeyPanel
import com.biskyt.myplexplayer.ui.theme.MyPlexTheme
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › TMDB's key panel: the help for a phone, and a fresh start each time it opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class, qualifiers = "+w960dp-h540dp-tvdpi")
class TmdbKeyPanelUiTest {
    @get:Rule val compose = createUiComposeRule()

    @get:Rule(order = Navigators.ORDER)
    val navigators = Navigators()

    private val tmdb = FakeTmdb()
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    @After
    fun tearDown() = tmdb.close()

    private fun shown(text: String) = compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `opened again, the panel no longer shows the last check's answer`() {
        tmdb.use(app.container)
        var open by mutableStateOf(true)
        val navigator = navigators.new(Screen.Settings)
        compose.setContent {
            MyPlexTheme { NavHost(remember { navigator }) { if (open) TmdbKeyPanel(FakeTmdb.TEST_KEY) { open = false } } }
        }
        compose.waitForText("Save")
        // A key TMDB accepts closes the panel.
        compose.click("Save")
        compose.waitAdvancingClock { !open }
        compose.settle()
        compose.runOnUiThread { open = true }
        compose.waitForText("Save")
        compose.settle()
        assertTrue(!shown("TMDB accepted the key"))
    }

    @Test
    fun `a key that TMDB refuses keeps the panel open, with what was wrong`() {
        tmdb.use(app.container, key = null)
        var open by mutableStateOf(true)
        val navigator = navigators.new(Screen.Settings)
        compose.setContent {
            MyPlexTheme { NavHost(remember { navigator }) { if (open) TmdbKeyPanel(REFUSED_KEY) { open = false } } }
        }
        compose.waitForText("Save")
        compose.click("Save")
        compose.waitForText("TMDB did not accept this key. Check it and try again.")
        assertTrue(open)
    }

    @Test
    fun `opened by an option that needs TMDB, the panel says so`() {
        tmdb.use(app.container, key = null)
        val navigator = navigators.new(Screen.Settings)
        compose.setContent { MyPlexTheme { NavHost(remember { navigator }) { TmdbKeyPanel("", needed = true) {} } } }
        compose.waitForText("The selected option requires TMDB integration to be configured.")
    }

    private companion object {
        /** A key that [FakeTmdb] refuses: it takes only its own test key. */
        const val REFUSED_KEY = "11111111111111111111111111111111"
    }
}
