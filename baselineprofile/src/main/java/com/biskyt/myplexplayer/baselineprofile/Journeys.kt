package com.biskyt.myplexplayer.baselineprofile

import android.os.SystemClock
import androidx.benchmark.macro.MacrobenchmarkScope

const val PACKAGE = "com.biskyt.myplexplayer"

// The journeys find items by their English (US) text: the emulator's own language.
private const val HOME_TAB = "Home"
private const val MOVIES_TAB = "Movies"
private const val SHOWS_TAB = "TV Shows"
private const val SIGN_IN = "Sign in to Plex"

/** Shown only on Home, and only on the films and series grids (the pages have the menu bar's tabs too). */
private const val HOME_ROW = "Recently added movies"
private const val GRID_PILL = "Filter:"

/** The film and the series that .github/scripts/start-plex.sh puts on the server. */
private const val FILM = "Test Movie"
private const val SHOW = "Test Show"

/** How long the sign-in, then the server's films and series, can take to load on a slow emulator. */
private const val LOAD_MS = 90_000L

/** How long the film is left to play before Back. */
private const val PLAY_MS = 5_000L

/** How long a page can take to show again after Back. */
private const val BACK_MS = 5_000L

/** How many episodes the remote moves down the series' page, and back. */
private const val LIST_ROWS = 5

/**
 * Starts the app and, on a fresh install, signs in as a user does (to the stand-in for plex.tv, [PlexTvStandIn]).
 * Then waits until Home shows the server's film. A benchmark's set-up calls it once: Gradle installs the app again for
 * each run, with no data.
 */
fun MacrobenchmarkScope.setUpServer() {
    PlexTvStandIn.start()
    startActivityAndWait()
    val screen = AppScreen()
    val shown = screen.firstShown(SIGN_IN, HOME_TAB)
        ?: throw AssertionError("Neither the sign-in nor Home showed. On screen: ${screen.onScreen()}")
    if (shown == SIGN_IN) screen.click(SIGN_IN)
    // Signed in, the server found and its films and series read.
    screen.waitFor(HOME_TAB, LOAD_MS)
    screen.click(HOME_TAB)
    screen.waitFor(FILM, LOAD_MS)
}

/** Presses Back until [text] shows (the first Back can only close the player's controls or a message). */
private fun MacrobenchmarkScope.backTo(screen: AppScreen, text: String) {
    device.pressBack()
    if (screen.firstShown(text, timeoutMs = BACK_MS) == null) device.pressBack()
    screen.waitFor(text)
}

/**
 * The main journeys on a TV, for the baseline profile: Home, the film's page, the film playing, the Movies grid, the TV
 * Shows grid and the series' page. The app has the server already ([setUpServer]).
 */
fun MacrobenchmarkScope.mainJourneys() {
    val screen = AppScreen()
    startActivityAndWait()
    screen.waitFor(FILM, LOAD_MS)

    // The film's page from Home, then the film for a few seconds. Back stops playback.
    screen.click(FILM)
    screen.waitFor("Play")
    screen.click("Play")
    SystemClock.sleep(PLAY_MS)
    backTo(screen, "Play")
    backTo(screen, HOME_ROW)

    // The Movies and TV Shows grids, then the series' page, where the remote moves down the episodes and back.
    screen.click(MOVIES_TAB)
    screen.waitFor(GRID_PILL)
    screen.waitFor(FILM)
    screen.click(SHOWS_TAB)
    screen.waitFor(SHOW)
    screen.click(SHOW)
    // A series with one season can show no season list: the journey goes on without it.
    screen.firstShown("Season 1", timeoutMs = BACK_MS)
    repeat(LIST_ROWS) { device.pressDPadDown() }
    repeat(LIST_ROWS) { device.pressDPadUp() }
    device.waitForIdle()
    backTo(screen, GRID_PILL)

    screen.click(HOME_TAB)
    device.waitForIdle()
}
