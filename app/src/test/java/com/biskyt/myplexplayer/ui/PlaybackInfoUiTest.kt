package com.biskyt.myplexplayer.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.remember
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.data.ChannelFilter
import com.biskyt.myplexplayer.data.plexChannelId
import com.biskyt.myplexplayer.testutil.FakePlex
import com.biskyt.myplexplayer.testutil.Navigators
import com.biskyt.myplexplayer.testutil.TestApp
import com.biskyt.myplexplayer.testutil.addSyncedHomePlex
import com.biskyt.myplexplayer.testutil.createUiComposeRule
import com.biskyt.myplexplayer.testutil.waitAdvancingClock
import com.biskyt.myplexplayer.testutil.waitForText
import com.biskyt.myplexplayer.ui.player.PlaybackViewModel
import com.biskyt.myplexplayer.ui.player.PlayerViewModel
import com.biskyt.myplexplayer.ui.theme.MyPlexTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The download speed is counted only while Playback info is open (the owner, 2026-12-01). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class, qualifiers = "+w960dp-h540dp-tvdpi")
class PlaybackInfoUiTest {
    @get:Rule val compose = createUiComposeRule<ComponentActivity>()

    @get:Rule(order = Navigators.ORDER)
    val navigators = Navigators()

    private val plex = FakePlex().apply { liveTrickles = true }
    private val app = ApplicationProvider.getApplicationContext<TestApp>()
    private var playlistId = 0L

    @Before
    fun setUp() = runBlocking<Unit> { playlistId = app.container.addSyncedHomePlex(plex) }

    @After
    fun tearDown() = plex.close()

    @Test
    fun `the download speed is counted only while Playback info is open`() {
        val navigator = navigators.new(Screen.Player(playlistId, plexChannelId("ch-1"), ChannelFilter.All))
        compose.setContent { MyPlexTheme { NavHost(remember { navigator }) { ScreenContent(it) } } }
        val vm = ViewModelProvider(navigator.current)[PlayerViewModel::class.java]
        compose.waitAdvancingClock(stepMs = 50) { vm.engine != null }
        val rate = vm.engine!!.downloadRate
        assertFalse(rate.on)

        compose.runOnUiThread { vm.sheet = PlaybackViewModel.Sheet.INFO }
        compose.waitForText("Playback info")
        compose.waitAdvancingClock { rate.on }

        compose.runOnUiThread { vm.sheet = null }
        compose.waitAdvancingClock { !rate.on }
    }
}
