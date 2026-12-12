package com.biskyt.myplexplayer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.ui.input.key.Key
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.biskyt.myplexplayer.data.LauncherSync
import com.biskyt.myplexplayer.ui.AppRoot
import com.biskyt.myplexplayer.ui.GUIDE
import com.biskyt.myplexplayer.ui.Screen
import com.biskyt.myplexplayer.ui.common.hasTouchScreen
import com.biskyt.myplexplayer.ui.common.isActing
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val touch by lazy { hasTouchScreen() }

    /** Whether the system bars are hidden now, on a touch screen (see AppRoot's systemBarsHidden): kept for when they come back. */
    var barsHidden = false
        set(value) {
            if (field == value) return
            field = value
            if (touch) window.setSystemBarsHidden(value)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (touch) {
            // A phone or tablet: drawn behind the system bars (the screens keep clear of them), the same way on every
            // Android version. The app hides the bars while watching, or always (see AppRoot); light icons on the dark app.
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            enableEdgeToEdge(SystemBarStyle.dark(Color.TRANSPARENT), SystemBarStyle.dark(Color.TRANSPARENT))
        }
        // Only when first opened with it: recreated, or reopened from Recents, it's the same file, already dealt with.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) takeOpenedFile(intent)
        setContent { InAppLanguage { AppRoot() } }
    }

    // Already running (it's the only one, singleTask): a file opened with it arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeOpenedFile(intent)
    }

    /**
     * What another app opened MyPlexPlayer with, for AppRoot to show. This is a card on the TV's home screen, or a screen
     * of an entry for other apps (the TV guide or Search). Otherwise, it is a backup file, for Backup & restore to offer.
     */
    private fun takeOpenedFile(intent: Intent) {
        LauncherSync.target(this, intent)?.let {
            container.launcherTarget.value = it
            return
        }
        entryScreen(this, intent)?.let {
            container.openEntry.value = it
            return
        }
        intent.openedFile()?.let { container.openedFile.value = it }
    }

    companion object {
        /**
         * The screen that [intent] asks for through an entry for other apps (such as a launcher), an alias of this activity
         * in the manifest: by its name or by its action. Null for another intent.
         */
        fun entryScreen(context: Context, intent: Intent): Screen? = ENTRIES.firstOrNull {
            intent.action == "${context.packageName}.action.${it.action}" || intent.component?.className == it.name
        }?.screen

        /** The entries' names: as in the manifest (the app's namespace and the alias's name). */
        const val GUIDE_ENTRY = "com.biskyt.myplexplayer.TvGuide"
        const val SEARCH_ENTRY = "com.biskyt.myplexplayer.Search"

        private class Entry(val name: String, val action: String, val screen: Screen)

        /** The TV guide, as the remote's Guide button on Home, and Search, as the search button on Home's bar. */
        private val ENTRIES = listOf(
            Entry(GUIDE_ENTRY, "TV_GUIDE", GUIDE),
            Entry(SEARCH_ENTRY, "SEARCH", Screen.Search())
        )
    }

    // Back in the app, from another app or opened again: what played elsewhere meanwhile (another Plex app), and what
    // was added to the server, shows here. The first start is the app opening (or this screen made again), which
    // starts a sync if one is due. While the app stays open, the server is asked again every so often.
    // The look checks the server's address first, once each time the app starts (see PlexSources.checkAddressOnce).
    override fun onStart() {
        super.onStart()
        val syncIfDue = started
        started = true
        val c = container
        // From now on, an address check counts as the one for this run (see PlexSources.appShown).
        c.plex.appShown = true
        lookAgain = c.appScope.launch {
            c.sync.refreshPlayState(c.settings.current().activePlaylistId, syncIfDue)
            while (true) {
                delay(LOOK_AGAIN_MS)
                c.sync.refreshPlayState(c.settings.current().activePlaylistId, syncIfDue = false, whileOpen = true)
            }
        }
        // While shown: recordings starting and stopping (toasts, see AppRoot).
        container.recordings.startWatching(container.settings.activePlaylistId)
    }

    override fun onStop() {
        lookAgain?.cancel()
        container.recordings.stopWatching()
        super.onStop()
    }

    private var started = false

    /** The server asked again while the app stays open (see [onStart]). */
    private var lookAgain: Job? = null

    /** OK, Options and Guide presses that began in this window (see [dispatchKeyEvent]). */
    private val pressedHere = mutableSetOf<Int>()

    /**
     * The rest of an OK, Options or Guide press that began in another window is kept from the TV and from this window:
     * a panel (a window of its own) acted on that press and closed, e.g. Options pressed in the player's Audio panel.
     * The TV would act on its release (Options: its own menu), and this window on its repeats.
     */
    // (Activity's own, public method: lint takes androidx's ComponentActivity override of it for a restricted one.)
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (Key(event.keyCode).isActing()) {
            when {
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> pressedHere += event.keyCode
                event.action == KeyEvent.ACTION_DOWN -> if (event.keyCode !in pressedHere) return true
                event.action == KeyEvent.ACTION_UP -> if (!pressedHere.remove(event.keyCode)) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    // Back from a picker or another app, the bars may have come back.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Another window (a panel) has the keys now: a press begun here ends there, so it's no longer this window's.
        if (!hasFocus) pressedHere.clear()
        if (hasFocus && touch) window.setSystemBarsHidden(barsHidden)
    }
}

/** The system bars (status and navigation) hidden ([hidden]: a swipe from the edge brings them back for a moment) or shown. */
fun Window.setSystemBarsHidden(hidden: Boolean) = WindowCompat.getInsetsController(this, decorView).run {
    systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    if (hidden) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
}

/** The file in a file manager's "Open with" (VIEW) or "Share" (SEND). */
fun Intent.openedFile(): Uri? = when (action) {
    Intent.ACTION_VIEW -> data
    Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
    else -> null
}

/** How often the server is asked again for what changed while the app stays open (see MainActivity.onStart). */
private const val LOOK_AGAIN_MS = 15 * 60_000L
