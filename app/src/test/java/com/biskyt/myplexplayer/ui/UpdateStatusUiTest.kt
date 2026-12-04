package com.biskyt.myplexplayer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.tv.material3.MaterialTheme
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.data.ChannelFilter
import com.biskyt.myplexplayer.data.SyncState
import com.biskyt.myplexplayer.testutil.TestApp
import com.biskyt.myplexplayer.testutil.createUiComposeRule
import com.biskyt.myplexplayer.testutil.waitForText
import com.biskyt.myplexplayer.ui.common.SyncText
import com.biskyt.myplexplayer.ui.common.UpdateName
import com.biskyt.myplexplayer.ui.common.UpdateOverlay
import com.biskyt.myplexplayer.ui.common.UpdatePart
import com.biskyt.myplexplayer.ui.common.UpdatePhase
import com.biskyt.myplexplayer.ui.common.UpdateStatus
import com.biskyt.myplexplayer.ui.common.syncText
import com.biskyt.myplexplayer.ui.common.syncTexts
import com.biskyt.myplexplayer.ui.theme.FormFactor
import com.biskyt.myplexplayer.ui.theme.LocalFormFactor
import com.biskyt.myplexplayer.ui.theme.MyPlexTheme
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The background updates (the owner, 2026-12-04, from MyTVPlayer 1.53.0): a ring around the server switcher's initial, a card with each task
 * while it has focus, and a line at the bottom on a phone. Never over playback, and never where focus can go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class, qualifiers = "+w960dp-h540dp-tvdpi")
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent and advanceTimeBy
class UpdateStatusUiTest {
    @get:Rule val compose = createUiComposeRule()

    private val both = SyncState.Together(listOf(SyncState.Channels("Home Plex", 1_234), SyncState.Vod("Home Plex", 500)))
    private val failed = SyncState.Failed(IOException("offline"), R.string.data_refresh_failed)

    private fun show(status: UpdateStatus, nav: Navigator = Navigator(Screen.Home), form: FormFactor = FormFactor.TV) = compose.setContent {
        MyPlexTheme {
            CompositionLocalProvider(LocalFormFactor provides form) {
                Box(Modifier.fillMaxSize()) { UpdateOverlay(status, nav, PaddingValues(), PaddingValues()) }
            }
        }
    }

    /** Text shown in any window (a phone's sheet is a window of its own). */
    private fun shown(text: String) =
        compose.onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `each part is done when it no longer runs, and a failure seen does not show again`() {
        val status = UpdateStatus(playing = { false })
        status.show(SyncState.Channels("Home Plex", 0))
        assertEquals(UpdatePhase.RUNNING, status.phase)
        status.show(both)
        status.show(SyncState.Vod("Home Plex", 600))
        assertEquals(listOf(UpdatePart.CHANNELS to false, UpdatePart.VOD to true), status.parts.map { it.part to it.running })
        status.show(failed)
        assertEquals(UpdatePhase.FAILED, status.phase)
        status.seen()
        assertEquals(UpdatePhase.NONE, status.phase)
        // The same failure, read again (as when the screen is made again): it was seen.
        status.show(failed)
        assertEquals(UpdatePhase.NONE, status.phase)
        // A new run starts with no parts from the last one.
        status.show(SyncState.Vod("Home Plex", 0))
        assertEquals(listOf(UpdatePart.VOD), status.parts.map { it.part })
    }

    @Test
    fun `a run says Updating for its first seconds, goes on through a short stop, and its tick goes after a moment`() = runTest {
        val updates = MutableStateFlow<SyncState>(SyncState.Idle)
        val status = UpdateStatus(playing = { false })
        val following = launch { status.follow(updates) }
        runCurrent()
        assertEquals(UpdatePhase.NONE, status.phase)
        updates.value = SyncState.Channels("Home Plex", 0)
        runCurrent()
        assertTrue(status.flash)
        advanceTimeBy(UpdateStatus.FLASH_MS + 1)
        assertFalse(status.flash)
        // The update ends, and a films and series update starts just after: the same run, with no new flash.
        updates.value = SyncState.Idle
        runCurrent()
        advanceTimeBy(UpdateStatus.SETTLE_MS / 2)
        updates.value = SyncState.Vod("Home Plex", 0)
        runCurrent()
        assertEquals(UpdatePhase.RUNNING, status.phase)
        assertFalse(status.flash)
        assertEquals(listOf(UpdatePart.CHANNELS to false, UpdatePart.VOD to true), status.parts.map { it.part to it.running })
        updates.value = SyncState.Idle
        runCurrent()
        assertEquals(UpdatePhase.RUNNING, status.phase)
        assertTrue(status.parts.none { it.running })
        advanceTimeBy(UpdateStatus.SETTLE_MS + 1)
        assertEquals(UpdatePhase.DONE, status.phase)
        advanceTimeBy(UpdateStatus.DONE_SHOWN_MS + 1)
        assertEquals(UpdatePhase.NONE, status.phase)
        following.cancel()
    }

    @Test
    fun `no flash during playback`() = runTest {
        val updates = MutableStateFlow<SyncState>(SyncState.Channels("Home Plex", 0))
        val status = UpdateStatus(playing = { true })
        val following = launch { status.follow(updates) }
        runCurrent()
        assertEquals(UpdatePhase.RUNNING, status.phase)
        assertFalse(status.flash)
        following.cancel()
    }

    @Test
    fun `the switcher's width is the same with its name and with Updating`() {
        val status = UpdateStatus(playing = { false })
        val updates = MutableStateFlow<SyncState>(SyncState.Idle)
        compose.setContent {
            MyPlexTheme {
                LaunchedEffect(status) { status.follow(updates) }
                UpdateName(status, "My Plex", MaterialTheme.typography.bodyMedium, Color.White)
            }
        }
        val width = { compose.onRoot().fetchSemanticsNode().size.width }
        compose.waitForText("My Plex")
        val before = width()
        updates.value = SyncState.Channels("Home Plex", 0)
        compose.waitForText("Updating") // the run's flash
        assertTrue(status.flash)
        assertEquals(before, width())
    }

    @Test
    fun `with focus on the switcher, the card shows every task, and never takes focus`() {
        val status = UpdateStatus(playing = { false })
        status.show(both)
        show(status)
        assertFalse(shown("Movies and series"))
        compose.runOnUiThread {
            status.show(SyncState.Vod("Home Plex", 600))
            status.focused = true
        }
        compose.waitForText("Movies and series")
        compose.waitForText("Home Plex: 600 loaded")
        assertTrue(shown("Channels and guide"))
        assertTrue(shown("Updated")) // the channels
        assertTrue(compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `a failure shows on the card until it is seen`() {
        val status = UpdateStatus(playing = { false })
        status.show(failed)
        show(status)
        compose.runOnUiThread { status.focused = true }
        compose.waitForText("The last update failed")
        compose.runOnUiThread { status.focused = false }
        compose.waitForIdle()
        assertEquals(UpdatePhase.NONE, status.phase)
    }

    @Test
    fun `nothing shows over playback`() {
        val status = UpdateStatus(playing = { false })
        status.show(SyncState.Channels("Home Plex", 0))
        status.focused = true
        show(status, Navigator(Screen.Player(1, 101, ChannelFilter.All)))
        compose.waitForIdle()
        assertFalse(shown("Channels and guide"))
        assertFalse(shown("Updating"))
    }

    @Test
    fun `on a phone, a sheet left open closes for playback and does not open again after it`() {
        val status = UpdateStatus(playing = { false })
        status.show(guides)
        status.sheetOpen = true
        show(status, Navigator(Screen.Player(1, 101, ChannelFilter.All)), form = FormFactor.PHONE)
        compose.waitForIdle()
        assertFalse(status.sheetOpen)
    }

    @Test
    fun `on a phone, a line at the bottom opens the details`() {
        val status = UpdateStatus(playing = { false })
        status.show(both)
        show(status, form = FormFactor.PHONE)
        compose.waitForText("Updating")
        assertFalse(shown("Home Plex: 500 loaded"))
        compose.onNode(hasText("Updating"), useUnmergedTree = true).performClick()
        compose.waitForText("Home Plex: 500 loaded")
        assertTrue(compose.onAllNodes(isRoot()).fetchSemanticsNodes().size > 1) // on a sheet
    }

    @Test
    fun `each update in words`() {
        assertEquals(SyncText("Updating channels…", "Home Plex"), syncText(SyncState.Channels("Home Plex", 0)))
        assertEquals(SyncText("Updating movies and series…", "Home Plex: 1,234 loaded"), syncText(SyncState.Vod("Home Plex", 1_234)))
        // Updates at the same time: each in its own words.
        assertEquals(listOf("Updating channels…", "Updating movies and series…"), syncTexts(both).map { it.title })
        assertEquals(null, syncText(SyncState.Idle))
        // A server gone meanwhile: no empty line.
        assertEquals(null, syncText(SyncState.Channels("", 0))!!.detail)
    }
}
