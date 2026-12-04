package com.biskyt.myplexplayer.data

import android.util.Log
import androidx.annotation.StringRes
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.appString
import com.biskyt.myplexplayer.core.plex.BeforeRequests
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What a background refresh is doing, for the small status line in the UI. */
sealed interface SyncState {
    data object Idle : SyncState

    /** [playlist]'s channels, [loaded] so far. */
    data class Channels(val playlist: String, val loaded: Int) : SyncState

    /** [playlist]'s movies and series, [loaded] so far. */
    data class Vod(val playlist: String, val loaded: Int) : SyncState

    /** Updates that run at the same time ([Channels] and [Vod]), in the order they show. */
    data class Together(val parts: List<SyncState>) : SyncState

    /** [message] is worked out when shown, so it's in the language shown then. */
    data class Failed(val error: Throwable, @param:StringRes val fallback: Int) : SyncState {
        val message: String get() = userMessage(error) ?: appString(fallback)
    }
}

/**
 * Runs channel and guide refreshes one at a time in the app's scope and reports progress.
 * Used both from the UI (e.g. after adding a playlist) and the daily background worker.
 */
@OptIn(FlowPreview::class) // debounce
class SyncManager(
    private val scope: CoroutineScope,
    private val playlists: PlaylistRepository,
    private val vod: VodRepository,
    private val epg: EpgRepository,
    private val settings: SettingsRepository,
    /**
     * Finds a source's address again, once in each run of the app ([PlexSources.checkAddressOnce]): every sync and every
     * look waits for it first (see checkFirst), so that it reads the source's address after the check, not before.
     */
    private val checkAddress: suspend (playlistId: Long) -> Unit = {},
    /** What each of an update's requests waits for first (the app: the first seconds of playback, see AppContainer). */
    private val updatesWait: suspend () -> Unit = {}
) {
    /**
     * The context of an update's work: a lower priority than playback and the screens (see UpdatePriority), and its
     * requests wait for [updatesWait] first. A request that runs already goes on.
     */
    private val updateWork = UpdatePriority + BeforeRequests { updatesWait() }

    private val mutex = Mutex()
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> = _state.asStateFlow()

    /** The number of players open now (a film, an episode, a trailer or a channel), paused or not. */
    private val _playersOpen = MutableStateFlow(0)
    val playersOpen: StateFlow<Int> = _playersOpen.asStateFlow() // before init, which reads it at once

    init {
        // A switch to another source (from any screen) stops the old one's running work.
        scope.launch { settings.activePlaylistId.drop(1).collect { id -> running?.takeIf { it.playlistId != id }?.stop() } }
        // When the last player closes, a look brings what was played and any titles added meanwhile. The wait lets
        // one player replace another (the old one closes before the new one opens) without a look between them.
        scope.launch {
            _playersOpen.map { it > 0 }.distinctUntilChanged().debounce(PLAYER_GAP_MS).drop(1).filter { !it }.collect {
                refreshPlayState(settings.current().activePlaylistId, syncIfDue = false, whileOpen = true)
            }
        }
    }

    /** Refreshes a source's channels (and its guide), and its movies and series at the same time. */
    fun refresh(playlistId: Long): Job = scope.launch { refreshNow(playlistId) }

    fun refreshAll(): Job = scope.launch { refreshAllNow() }

    /** The source in use: its channels and guide, movies and series. Sources not in use are left alone. */
    suspend fun refreshAllNow() {
        refreshNow(settings.current().activePlaylistId)
    }

    /** Runs [block] while no refresh is running, e.g. replacing everything from a backup. */
    suspend fun <T> whileIdle(block: suspend () -> T): T = mutex.withLock { block() }

    /**
     * [refresh], waiting for it: the outcome is returned (with why its guide couldn't be loaded, if it couldn't), and
     * also shows in [state]. Nothing for a source not in use: it is refreshed when switched to.
     */
    suspend fun refreshNow(playlistId: Long): Result<String?> {
        checkFirst(playlistId)
        return attempt(R.string.data_refresh_failed) { ifInUse(playlistId) { refreshSource(playlistId) } }
    }

    /**
     * The address check ([checkAddress]) for the source in use, before a sync takes [mutex]: the first check waits up
     * to 10 s for the network, and the lock must not stop other work for that time. The sync then reads the source,
     * and its address, after the check. After the first check, this does nothing.
     */
    private suspend fun checkFirst(playlistId: Long) {
        if (settings.current().activePlaylistId == playlistId) checkAddress(playlistId)
    }

    /**
     * The channels and guide, and the movies and series, at the same time: Home's Continue watching and recently added
     * rows do not wait for the guide, which is slow on a low-powered server (the owner, 2026-11-08). While a player is
     * open, the movies and series go first, then the channels: one at a time leaves more of the processor to it (the
     * owner, 2026-12-04). Each part shows its progress while it runs ([SyncState.Together] while both do). If one part
     * fails, the other part continues to its end. Then the channels' failure is thrown, else the films'.
     */
    private suspend fun refreshSource(playlistId: Long): String? = supervisorScope {
        val name = playlists.get(playlistId)?.name.orEmpty()
        var channelsNow: SyncState? = null
        var filmsNow: SyncState? = null
        val shown = Any()

        // Changes what runs now, and shows it. With neither part running, the last state stays until the end.
        fun show(change: () -> Unit) = synchronized(shown) {
            change()
            val now = listOfNotNull(channelsNow, filmsNow)
            if (now.isNotEmpty()) _state.value = now.singleOrNull() ?: SyncState.Together(now)
        }
        val alone = _playersOpen.value > 0
        val films = async {
            try {
                syncVod(playlistId) { loaded -> show { filmsNow = loaded } }
            } finally {
                show { filmsNow = null }
            }
        }
        if (alone) films.join()
        show { channelsNow = SyncState.Channels(name, 0) }
        val channels = async {
            try {
                playlists.syncChannels(playlistId) { loaded -> show { channelsNow = SyncState.Channels(name, loaded) } }
                epg.pruneProgrammes()
                // The guide came with the channels: whether it loaded is kept with it.
                epg.plexGuideError(playlistId)
            } finally {
                show { channelsNow = null }
            }
        }
        joinAll(channels, films)
        channels.await().also { films.await() }
    }

    /**
     * When each Plex source's play state was last brought up to date: by [refreshPlayState], or by a sync (when its
     * listing began: what plays elsewhere while it runs is after that).
     */
    private val playStateAt = ConcurrentHashMap<Long, Long>()

    /** The films and series sync that a look started for new titles (see [refreshPlayState]), while it runs. */
    @Volatile private var placing: Job? = null

    fun playerOpened() = _playersOpen.update { it + 1 }

    fun playerClosed() = _playersOpen.update { it - 1 }

    /**
     * Back in the app (from another app, or opened again): play state changed meanwhile on a Plex source (in the
     * owner's other Plex apps) is brought here, quickly, without a sync. Not while a sync runs (it brings the same),
     * nor within seconds of the last; out of reach, it waits for next time. Due a sync, [syncIfDue] starts one (the
     * app opening starts its own). [whileOpen]: a later look while the app stays open, which looks even when a sync is
     * due (a full sync never starts from there, in the middle of a film; only the films and series one for new titles).
     * Returns the sync it started, if any (see HomeRowsWorker, which waits for it), or the one for new titles that runs.
     */
    @Suppress("TooGenericExceptionCaught") // as a sync: whatever goes wrong (a full disk, say) mustn't end the app
    suspend fun refreshPlayState(playlistId: Long, syncIfDue: Boolean, whileOpen: Boolean = false): Job? {
        // Not while new titles sync (they set the time of this look), nor alongside other work.
        placing?.takeIf { it.isActive }?.let { return it }
        return try {
            checkFirst(playlistId)
            if (!mutex.tryLock()) return null
            try {
                // As an update's work: it can run while a video plays (see updateWork).
                withContext(updateWork) { look(playlistId, syncIfDue, whileOpen) }
            } finally {
                mutex.unlock()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Play state not brought in; next time", e)
            null
        }
    }

    /** [refreshPlayState]'s look, under [mutex]: the sync it starts, if any. */
    private suspend fun look(playlistId: Long, syncIfDue: Boolean, whileOpen: Boolean): Job? {
        val p = playlists.get(playlistId)?.takeIf { it.lastSyncAt > 0 } ?: return null
        val now = System.currentTimeMillis()
        val since = playStateAt[p.id] ?: p.lastSyncAt
        return when {
            p.isStale() && !whileOpen -> if (syncIfDue) refresh(p.id) else null // (it starts once the look lets go)
            now - since < PLAY_STATE_GAP_MS -> null
            !vod.refreshPlayState(p, since) -> {
                playStateAt[p.id] = now
                null
            }
            // The new titles go in their places when the look lets go. The sync then sets the time of the last look.
            // A sync that does not run, or fails, leaves that time, so the next look finds the same titles again.
            // While a player is open, no sync starts (the owner, 2026-11-11). The look when it closes starts it.
            _playersOpen.value <= 0 -> refreshVod(p.id, markSynced = false).also { placing = it }
            else -> null
        }
    }

    /** Only movies and series (after their categories change; [markSynced] false: for new titles, see [refreshPlayState]). */
    fun refreshVod(playlistId: Long, markSynced: Boolean = true): Job = scope.launch {
        checkFirst(playlistId)
        guarded(R.string.data_vod_failed) { ifInUse(playlistId) { syncVod(playlistId, markSynced) } }
    }

    /** The work running now, for a source: a switch to another source stops it. */
    @Volatile private var running: Work? = null

    /** [job], the work for [playlistId]. [stopped]: a switch stopped it (not a cancellation from within the work). */
    private class Work(val playlistId: Long, val job: Job) {
        @Volatile var stopped = false

        fun stop() {
            stopped = true
            job.cancel()
        }
    }

    /**
     * [block], the work for [playlistId], when it is the source in use (null, without running it, for one that is
     * not: those are left alone). A switch to another source stops it (see init), and the caller then gets null: the
     * work runs in a job of its own, so the caller (for example the daily refresh's housekeeping after it) carries on.
     */
    private suspend fun <T> ifInUse(playlistId: Long, block: suspend () -> T): T? {
        // A job of the app's scope, as an update's work (see updateWork): it does not get the caller's context by itself.
        val job = scope.async(updateWork, start = CoroutineStart.LAZY) { block() }
        val work = Work(playlistId, job)
        // Seen by a switch before the check below, so a switch between the two still stops it.
        running = work
        try {
            if (settings.current().activePlaylistId != playlistId) return null
            return job.await()
        } catch (e: CancellationException) {
            if (work.stopped && currentCoroutineContext().isActive) {
                // Stopped by a switch. Its channels can show it as updated (with its films and series not loaded).
                playlists.markDue(playlistId)
                return null
            }
            throw e
        } finally {
            job.cancel() // the caller stopped waiting: the work stops too (no effect once it has finished)
            if (running === work) running = null
        }
    }

    /** The movies and series of [playlistId], [show]ing their progress. */
    private suspend fun syncVod(playlistId: Long, markSynced: Boolean = true, show: (SyncState.Vod) -> Unit = { _state.value = it }) {
        val p = playlists.get(playlistId) ?: return
        show(SyncState.Vod(p.name, 0))
        val started = System.currentTimeMillis()
        vod.sync(p, markSynced) { show(SyncState.Vod(p.name, it)) }
        playStateAt[p.id] = started
    }

    /** [attempt] when only the state needs to show the outcome. */
    private suspend fun <T> guarded(@StringRes failure: Int, block: suspend () -> T): T? = attempt(failure, block).getOrNull()

    /**
     * Runs one refresh at a time; any failure (network, bad data, full storage) is shown in [state] and returned
     * (with its message for the user), never allowed to crash the app.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> attempt(@StringRes failure: Int, block: suspend () -> T): Result<T> = mutex.withLock {
        try {
            Result.success(block().also { _state.value = SyncState.Idle })
        } catch (e: CancellationException) {
            // Stopped (a worker that lost its network, say): it no longer runs, so it no longer shows.
            _state.value = SyncState.Idle
            throw e
        } catch (e: Exception) {
            val failed = SyncState.Failed(e, failure)
            _state.value = failed
            Result.failure(Exception(failed.message, e))
        }
    }

    private companion object {
        const val TAG = "SyncManager"

        /** How long no player must be open before the look after playback. */
        const val PLAYER_GAP_MS = 1_000L
    }
}

/** Back in the app sooner than this after the last look (or a sync), play state isn't asked for again. */
internal const val PLAY_STATE_GAP_MS = 5_000L
