package com.biskyt.myplexplayer.ui.settings

import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.testutil.FakePlex
import com.biskyt.myplexplayer.testutil.Navigators
import com.biskyt.myplexplayer.testutil.TestApp
import com.biskyt.myplexplayer.testutil.addSyncedHomePlex
import com.biskyt.myplexplayer.testutil.createUiComposeRule
import com.biskyt.myplexplayer.testutil.waitAdvancingClock
import com.biskyt.myplexplayer.testutil.waitForText
import com.biskyt.myplexplayer.ui.NavHost
import com.biskyt.myplexplayer.ui.Screen
import com.biskyt.myplexplayer.ui.ScreenContent
import com.biskyt.myplexplayer.ui.theme.MyPlexTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings › Servers: Update now shows how the update is going, then how it went; Test connection; the address kind; sign-in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class, qualifiers = "+w960dp-h540dp-tvdpi")
class PlaylistsScreenTest {
    @get:Rule val compose = createUiComposeRule()

    @get:Rule(order = Navigators.ORDER)
    val navigators = Navigators()

    private val plex = FakePlex()
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    @Before
    fun setUp() = runBlocking {
        app.container.addSyncedHomePlex(plex)
        Unit
    }

    @After
    fun tearDown() = plex.close()

    private fun updateNow() {
        compose.setContent { MyPlexTheme { NavHost(remember { navigators.new(Screen.Playlists) }) { ScreenContent(it) } } }
        compose.waitAdvancingClock { compose.onAllNodes(hasText("Update now") and hasClickAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText("Update now") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun waitFor(text: String) = compose.waitForText(text, stepMs = 50)

    @Test
    fun `update now says when the playlist is up to date`() {
        updateNow()
        waitFor("Home Plex updated")
    }

    @Test
    fun `update now says when the playlist couldn't be updated`() {
        plex.close() // the server is gone
        updateNow()
        waitFor("Couldn't update Home Plex")
    }

    @Test
    fun `update now says when the playlist updated but its guide didn't`() {
        plex.guideFails = true
        updateNow()
        waitFor("Home Plex updated, but its TV guide couldn't be loaded")
        // And on the server's row, till its guide loads.
        waitFor("TV guide not loaded: Server returned error 500")
    }

    @Test
    fun `with no sign-in, the page and Test connection offer it`() {
        runBlocking { app.container.settings.setPlexToken(null) }
        val nav = navigators.new(Screen.Playlists)
        compose.setContent { MyPlexTheme { NavHost(remember { nav }) { ScreenContent(it) } } }
        waitFor("Not signed in to Plex. Away from home, the app cannot find your server.")
        compose.onNode(hasText("Test connection") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("Sign in to Plex to test the connection.")
        compose.onAllNodes(hasText("Test again")).assertCountEquals(0)
        compose.onAllNodes(hasText("Sign in to Plex") and hasClickAction()).assertCountEquals(2)
        compose.onNode(hasText("Sign in to Plex") and hasClickAction() and hasAnyAncestor(isDialog()))
            .performSemanticsAction(SemanticsActions.OnClick)
        compose.waitAdvancingClock { nav.current.screen == Screen.PlexSignIn() }
    }

    @Test
    fun `signed in, the page does not ask for it`() {
        compose.setContent { MyPlexTheme { NavHost(remember { navigators.new(Screen.Playlists) }) { ScreenContent(it) } } }
        waitFor("Plex · Local · ")
        compose.onAllNodes(hasText("Not signed in", substring = true)).assertCountEquals(0)
    }

    @Test
    fun `the server's row says which kind of address is in use, and Test connection says what happened at each`() {
        compose.setContent { MyPlexTheme { NavHost(remember { navigators.new(Screen.Playlists) }) { ScreenContent(it) } } }
        waitFor("Plex · Local · ")
        compose.onNode(hasText("Test connection") and hasClickAction()).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("Connection to Home Plex")
        waitFor("Local · Answered in ")
        waitFor(plex.url)
        // An address's row is information, not a button.
        compose.onAllNodes(hasText("Local · Answered in ", substring = true) and hasClickAction()).assertCountEquals(0)
    }
}
