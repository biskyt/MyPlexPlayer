package com.biskyt.myplexplayer.ui

import android.content.ComponentName
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.MainActivity
import com.biskyt.myplexplayer.data.LauncherTarget
import com.biskyt.myplexplayer.data.VodShow
import com.biskyt.myplexplayer.data.VodSort
import com.biskyt.myplexplayer.data.VodView
import com.biskyt.myplexplayer.data.db.FavouriteEntity
import com.biskyt.myplexplayer.data.db.VOD_MOVIE
import com.biskyt.myplexplayer.data.db.WatchProgressEntity
import com.biskyt.myplexplayer.testutil.FakePlex
import com.biskyt.myplexplayer.testutil.TestApp
import com.biskyt.myplexplayer.testutil.addSyncedHomePlex
import com.biskyt.myplexplayer.testutil.createUiComposeRule
import com.biskyt.myplexplayer.testutil.plexChannel
import com.biskyt.myplexplayer.testutil.settle
import com.biskyt.myplexplayer.testutil.waitAdvancingClock
import com.biskyt.myplexplayer.testutil.waitForText
import com.biskyt.myplexplayer.ui.home.LauncherScreen
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A card on the TV's home screen opens the app on its channel, film, episode or page, or a row's list, if it still may
 * (see LauncherSync). Another app can also open the TV guide or Search.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class, qualifiers = "+w960dp-h540dp-tvdpi")
class LauncherOpenUiTest {
    @get:Rule val compose = createUiComposeRule<ComponentActivity>()

    private val plex = FakePlex()
    private val app = ApplicationProvider.getApplicationContext<TestApp>()
    private var pid = 0L

    @Before
    fun setUp() = runBlocking {
        pid = app.container.addSyncedHomePlex(plex)
        app.container.db.favourites().add(FavouriteEntity(pid, plexChannel("1"), System.currentTimeMillis()))
        // Big Buck Bunny (11) part watched.
        app.container.vod.saveProgress(
            WatchProgressEntity(pid, VOD_MOVIE, 11, 600_000, 6_000_000, System.currentTimeMillis(), "Big Buck Bunny", null, pending = true)
        )
    }

    @After
    fun tearDown() = plex.close()

    private fun navigator() = ViewModelProvider(compose.activity)[RootViewModel::class.java].navigator

    /** The screens open now, from the first. */
    private fun screens() = navigator()?.stack?.map { it.screen }

    /** The app, opened from [target]: [screens] are open, and the card is taken. */
    private fun opens(target: LauncherTarget, vararg screens: Screen) {
        app.container.launcherTarget.value = target
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { screens() == screens.toList() }
        assertEquals("taken", null, app.container.launcherTarget.value)
    }

    @Test
    fun `a recently added film's card opens its page over Home`() =
        opens(LauncherTarget(LauncherTarget.MOVIE_PAGE, pid, 11), Screen.Home, Screen.MovieDetails(pid, 11))

    @Test
    fun `Back from a card's page goes back to the launcher, with Home under it`() {
        opens(LauncherTarget(LauncherTarget.MOVIE_PAGE, pid, 11), Screen.Home, Screen.MovieDetails(pid, 11))
        val nav = checkNotNull(navigator())
        val leave = checkNotNull(nav.onLeave) { "AppRoot takes the app back to the launcher" }
        var left = false
        nav.onLeave = {
            left = true
            leave()
        }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitAdvancingClock(50) { left }
        assertEquals(listOf<Screen>(Screen.Home), screens())
    }

    @Test
    fun `a screen chosen in the launcher's options opens over Home, and Back goes back to the launcher`() {
        app.container.launcherScreen.value = LauncherScreen(pid, Screen.MovieDetails(pid, 11))
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { screens() == listOf(Screen.Home, Screen.MovieDetails(pid, 11)) }
        assertEquals("taken", null, app.container.launcherScreen.value)
        val nav = checkNotNull(navigator())
        val leave = checkNotNull(nav.onLeave)
        var left = false
        nav.onLeave = {
            left = true
            leave()
        }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitAdvancingClock(50) { left }
        assertEquals(listOf<Screen>(Screen.Home), screens())
    }

    @Test
    fun `a series' card opens its page over Home`() =
        opens(LauncherTarget(LauncherTarget.SERIES_PAGE, pid, 21), Screen.Home, Screen.SeriesDetails(pid, 21))

    @Test
    fun `the favourite series' row opens their list`() =
        opens(LauncherTarget(LauncherTarget.FAVOURITE_SERIES, pid), Screen.Series(VodView(show = VodShow.FAVOURITES)))

    @Test
    fun `the recently added films' row opens their list, newest first`() =
        opens(LauncherTarget(LauncherTarget.NEWEST_MOVIES, pid), Screen.Movies(VodView(show = VodShow.UNWATCHED, sort = VodSort.NEWEST)))

    /** The app, opened from the card set: its player shows, and the card is taken. */
    private fun opensPlayer() {
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { playerShown() }
        assertEquals("taken", null, app.container.launcherTarget.value)
    }

    private fun playerShown() =
        compose.onAllNodes(hasContentDescription("Skip back"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a film's card opens the app on that film`() {
        app.container.launcherTarget.value = LauncherTarget(VOD_MOVIE, pid, 11)
        opensPlayer()
    }

    @Test
    fun `a card for another server switches to it and opens its film`() {
        // Another server in use (synced just now: no update of its own starts).
        runBlocking {
            val p = app.container.db.playlists().get(pid)!!
            val other = app.container.db.playlists().insert(p.copy(id = 0, name = "Other Plex", lastSyncAt = System.currentTimeMillis()))
            app.container.settings.update { it.copy(activePlaylistId = other) }
        }
        app.container.launcherTarget.value = LauncherTarget(VOD_MOVIE, pid, 11)
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { playerShown() }
        assertEquals("the card's server is the one in use", pid, runBlocking { app.container.settings.current().activePlaylistId })
    }

    @Test
    fun `a favourite channel's card opens the app on that channel`() {
        app.container.launcherTarget.value = LauncherTarget(LauncherTarget.CHANNEL, pid, plexChannel("1"))
        opensPlayer()
    }

    @Test
    fun `a card for a channel no longer a favourite opens Home`() {
        app.container.launcherTarget.value = LauncherTarget(LauncherTarget.CHANNEL, pid, plexChannel("2"))
        compose.setContent { AppRoot() }
        compose.waitForText("Home", stepMs = 50)
        compose.waitAdvancingClock(50) { app.container.launcherTarget.value == null }
        compose.settle()
        assertTrue("no player", !playerShown())
        assertTrue(compose.onAllNodes(hasText("Home")).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun `another app opens the TV guide over Home, as the remote's Guide button there`() =
        entryOpens("TV_GUIDE", MainActivity.GUIDE_ENTRY, Screen.Live(guide = true))

    @Test
    fun `another app opens Search over Home, as the search button on Home's bar`() =
        entryOpens("SEARCH", MainActivity.SEARCH_ENTRY, Screen.Search())

    /** Another app finds the entry [name] by its [action], and opens [screen] by that or by its name. */
    private fun entryOpens(action: String, name: String, screen: Screen) {
        val byAction = Intent("${app.packageName}.action.$action")
        val entry = app.packageManager.queryIntentActivities(byAction, 0).single().activityInfo
        assertEquals(name, entry.name)
        assertTrue(entry.exported)
        assertEquals(screen, MainActivity.entryScreen(app, byAction))
        assertEquals(screen, MainActivity.entryScreen(app, Intent().setComponent(ComponentName(app.packageName, entry.name))))
        assertNull(MainActivity.entryScreen(app, Intent(app, MainActivity::class.java)))

        app.container.openEntry.value = screen
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { screens() == listOf(Screen.Home, screen) }
        assertNull("taken", app.container.openEntry.value)
        val nav = checkNotNull(navigator())
        assertEquals("Back goes back to the launcher", nav.current.id, nav.launcherEntry)
    }

    @Test
    fun `with no Live TV on the server, another app's ask for the TV guide opens Home`() {
        plex.liveTv = false
        runBlocking { app.container.sync.refreshNow(pid).getOrThrow() }
        // The app starts for the guide, before it knows from the database that there is no Live TV.
        app.container.openEntry.value = Screen.Live(guide = true)
        compose.setContent { AppRoot() }
        compose.waitAdvancingClock(50) { app.container.openEntry.value == null }
        compose.settle()
        assertEquals(listOf(Screen.Home), screens())
    }
}
