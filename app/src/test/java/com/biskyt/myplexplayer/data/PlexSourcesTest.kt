package com.biskyt.myplexplayer.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.appString
import com.biskyt.myplexplayer.core.plex.PlexAutoDelete
import com.biskyt.myplexplayer.core.plex.PlexException
import com.biskyt.myplexplayer.data.db.AppDatabase
import com.biskyt.myplexplayer.data.db.CAT_MOVIE
import com.biskyt.myplexplayer.data.db.CAT_SERIES
import com.biskyt.myplexplayer.data.db.ChannelEntity
import com.biskyt.myplexplayer.data.db.KIND_PLEX
import com.biskyt.myplexplayer.data.db.PlaylistEntity
import com.biskyt.myplexplayer.data.db.VOD_MOVIE
import com.biskyt.myplexplayer.data.db.WatchProgressEntity
import com.biskyt.myplexplayer.testutil.FakePlex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Plex servers as sources: signing in, adding the account's servers, and their films and series. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.biskyt.myplexplayer.testutil.PlainApp::class)
class PlexSourcesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val fake = FakePlex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var db: AppDatabase
    private lateinit var settings: SettingsRepository
    private lateinit var plex: PlexSources
    private lateinit var playlists: PlaylistRepository
    private lateinit var vod: VodRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val http = OkHttpClient()
        settings = SettingsRepository(context)
        val categoryStore = CategoryStore(db)
        val epg = EpgRepository(db)
        plex = PlexSources(db, http, settings).apply {
            plexTv = fake.url
            plexGuide = fake.url
        }
        playlists = PlaylistRepository(db, settings, epg, categoryStore, plex)
        vod = VodRepository(db, playlists, categoryStore, plex, Notices())
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        fake.close()
    }

    private suspend fun homePlex() = db.playlists().all().single { it.machineId == FakePlex.MACHINE_ID }

    @Test
    fun `a code to enter at plex dot tv slash link, then the token once it's entered`() = runBlocking {
        val pin = plex.createPin()
        assertEquals("ABCD", pin.code)
        assertNull(plex.pin(pin.id).authToken)
        fake.claimed = true
        assertEquals(FakePlex.ACCOUNT_TOKEN, plex.pin(pin.id).authToken)
    }

    @Test
    fun `signing in adds each server that answers, and the first is used`() = runBlocking {
        val added = plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        assertEquals(PlexSources.Added(listOf(source.id), listOf("Friend's Plex")), added)
        assertEquals(KIND_PLEX, source.kind)
        assertEquals("Home Plex", source.name)
        assertEquals(fake.url, source.server)
        assertEquals("the server's own token, not the account's", FakePlex.SERVER_TOKEN, source.password)
        assertEquals("a local address", "LOCAL", source.addressKind)
        assertEquals(source.id, settings.current().activePlaylistId)
        assertEquals(FakePlex.ACCOUNT_TOKEN, settings.plexToken())

        // Again (from Settings): the same source, not a second one.
        plex.addServers(FakePlex.ACCOUNT_TOKEN)
        assertEquals(listOf(source.id), playlists.allIds())
    }

    @Test
    fun `a token plex dot tv no longer accepts says so`() = runBlocking {
        fake.tokenAccepted = false
        try {
            plex.addServers(FakePlex.ACCOUNT_TOKEN)
            fail("expected the token to be refused")
        } catch (e: PlexException) {
            assertEquals(PlexException.Reason.UNAUTHORIZED, e.reason)
        }
        assertTrue(playlists.allIds().isEmpty())
    }

    @Test
    fun `each library is a category, with its films or series`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        playlists.syncChannels(source.id)
        vod.sync(source)

        assertEquals(listOf("Films"), db.categories().all(source.id, CAT_MOVIE).map { it.name })
        assertEquals(listOf("TV Programmes"), db.categories().all(source.id, CAT_SERIES).map { it.name })
        val movies = db.vod().moviesSnapshot(source.id)
        assertEquals(listOf("Big Buck Bunny", "Sintel"), movies.map { it.title })
        assertEquals(listOf(11L, 12L), movies.map { it.streamId })
        assertEquals(2008, movies[0].year)
        val poster = movies[0].posterUrl!!.toHttpUrl()
        assertEquals("/library/metadata/11/thumb/1", poster.queryParameter("url"))
        assertEquals("the image loader sends no headers", FakePlex.SERVER_TOKEN, poster.queryParameter("X-Plex-Token"))
        assertNull(movies[1].posterUrl)
        assertEquals(listOf("Test Show"), db.vod().seriesSnapshot(source.id).map { it.title })
        assertTrue("the source counts as up to date", !playlists.get(source.id)!!.isStale())
    }

    @Test
    fun `a server that fails while loading says so, and keeps what it had`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        fake.libraryUp = false
        try {
            vod.sync(source)
            fail("expected the failure to show")
        } catch (e: PlexException) {
            assertEquals(PlexException.Reason.SERVER_ERROR, e.reason)
        }
        assertEquals(2, db.vod().moviesSnapshot(source.id).size)
    }

    @Test
    fun `every library is included whatever its name, and one deleted on the server goes`() = runBlocking {
        // On a UK device, a library named as French isn't left out.
        fake.libraries = listOf(FakePlex.Library("1", "movie", "FR: Films"), FakePlex.Library("2", "show", "TV Programmes"))
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        assertEquals(listOf(true), db.categories().all(source.id, CAT_MOVIE).map { it.included })
        assertEquals(2, db.vod().moviesSnapshot(source.id).size)

        fake.libraries = fake.libraries.filter { it.key != "1" }
        vod.sync(source)
        assertTrue(db.categories().all(source.id, CAT_MOVIE).isEmpty())
        assertTrue(db.vod().moviesSnapshot(source.id).isEmpty())
        assertEquals(1, db.vod().seriesSnapshot(source.id).size)
    }

    @Test
    fun `a server no longer at its address is found again`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val moved = MockWebServer().apply {
            repeat(4) { enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
            start()
        }
        try {
            val old = homePlex().copy(server = moved.url("/").toString().trimEnd('/'))
            db.playlists().upsert(old)
            vod.sync(old)
            assertEquals(fake.url, homePlex().server)
            assertEquals(2, db.vod().moviesSnapshot(old.id).size)
        } finally {
            moved.shutdown()
        }
    }

    @Test
    fun `when the app opens, a server no longer at its address is found again, and its pictures move with it`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        // The saved address is another network's now: another server answers there, and plex.tv lists the server's own.
        val elsewhere = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse().setBody("""{"MediaContainer":{"machineIdentifier":"another-server"}}""")
            }
            start()
        }
        try {
            val old = elsewhere.url("/").toString().trimEnd('/')
            val (oldStart, newStart) = "$old/" to "${fake.url}/"
            // What a sync at the old address saved: every picture there.
            db.playlists().upsert(source.copy(server = old))
            listOf("movie" to "posterUrl", "movie" to "artUrl", "series" to "coverUrl", "series" to "artUrl").forEach { (table, column) ->
                db.openHelper.writableDatabase.execSQL("UPDATE $table SET $column = replace($column, ?, ?)", arrayOf(newStart, oldStart))
            }
            val poster = db.vod().moviesSnapshot(source.id)[0].posterUrl!!
            assertTrue(poster.startsWith(oldStart))
            db.vod().saveProgress(WatchProgressEntity(source.id, VOD_MOVIE, 11, 1_000, 60_000, 1, "Big Buck Bunny", poster))
            val logos = listOf("${oldStart}photo/logo", "https://provider.example/logo.png")
            db.channels().upsert(logos.mapIndexed { i, logo -> ChannelEntity(source.id, 100L + i, 100 + i, "C$i", "c", logo, null) })
            // Another source's pictures at the same address stay as they are.
            val other = db.playlists().insert(PlaylistEntity(name = "Other", server = old, password = ""))
            db.vod().saveProgress(WatchProgressEntity(other, VOD_MOVIE, 11, 1_000, 60_000, 1, "Big Buck Bunny", poster))

            plex.checkAddress(source.id)

            assertEquals(fake.url, homePlex().server)
            val pictures = db.vod().moviesSnapshot(source.id).flatMap { listOf(it.posterUrl, it.artUrl) } +
                db.vod().seriesSnapshot(source.id).flatMap { listOf(it.coverUrl, it.artUrl) } +
                db.vod().progress(source.id, VOD_MOVIE, 11)!!.imageUrl
            assertTrue(pictures.filterNotNull().size >= 3)
            pictures.filterNotNull().forEach { assertTrue(it, it.startsWith(newStart)) }
            assertEquals("only the address's start changes", poster.removePrefix(oldStart), pictures[0]!!.removePrefix(newStart))
            assertEquals(
                listOf("${newStart}photo/logo", "https://provider.example/logo.png"),
                listOf(100L, 101L).map { db.channels().get(source.id, it)!!.logoUrl }
            )
            assertEquals(poster, db.vod().progress(other, VOD_MOVIE, 11)!!.imageUrl)

            // At its best address, it stays there, and its pictures stay as they are.
            plex.checkAddress(source.id)
            assertEquals(fake.url, homePlex().server)
            assertEquals(pictures[0], db.vod().moviesSnapshot(source.id)[0].posterUrl)
        } finally {
            elsewhere.shutdown()
        }
    }

    @Test
    fun `when the app opens at home, an outside address that still answers gives way to the home address`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        // The address kept from a trip: it still answers as the same server (a router that loops it back home).
        val outside = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    MockResponse().setBody("""{"MediaContainer":{"machineIdentifier":"${source.machineId}"}}""")
            }
            start()
        }
        try {
            db.playlists().upsert(source.copy(server = outside.url("/").toString().trimEnd('/')))
            plex.checkAddress(source.id)
            assertEquals(fake.url, homePlex().server)
        } finally {
            outside.shutdown()
        }
    }

    @Test
    fun `the address is found again once in each run of the app`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        plex.appShown = true // as after MainActivity.onStart: only then does a check count
        val source = homePlex()
        val gone = "http://127.0.0.1:9"
        plex.checkAddressOnce(source.id)
        assertEquals(fake.url, homePlex().server)
        // Back at the front: no new search, although the saved address changed meanwhile.
        db.playlists().upsert(homePlex().copy(server = gone))
        plex.checkAddressOnce(source.id)
        assertEquals(gone, homePlex().server)
    }

    @Test
    fun `a check cut short by the app going to the back runs again at the next start`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        val gone = "http://127.0.0.1:9"
        db.playlists().upsert(source.copy(server = gone))
        // It stops at its first read, as onStop cancels the look.
        launch(start = CoroutineStart.UNDISPATCHED) { plex.checkAddressOnce(source.id) }.apply { cancel() }.join()
        assertEquals(gone, homePlex().server)
        plex.checkAddressOnce(source.id)
        assertEquals(fake.url, homePlex().server)
    }

    @Test
    fun `when the app opens and plex dot tv refuses the sign-in, the address stays`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val gone = MockWebServer().apply {
            repeat(4) { enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
            start()
        }
        try {
            val old = homePlex().copy(server = gone.url("/").toString().trimEnd('/'))
            db.playlists().upsert(old)
            fake.tokenAccepted = false // plex.tv refuses the account's token
            plex.checkAddress(old.id)
            assertEquals(old.server, homePlex().server)
        } finally {
            gone.shutdown()
        }
    }

    @Test
    fun `a sign-in that plex dot tv refuses is forgotten, and Test connection asks for a new one`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        fake.tokenAccepted = false // the device was signed out on plex.tv
        assertEquals(ConnectionTest.NoSignIn, plex.testConnection(homePlex().id))
        assertEquals(null, settings.plexToken())
    }

    @Test
    fun `details, episodes and where they play from come from the server`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)

        val film = vod.movieDetails(source, 11)
        assertEquals("A giant rabbit takes on three bullies.", film.plot)
        assertEquals(596, film.durationSec)
        assertTrue(film.backdropUrl!!.contains("art"))

        val show = vod.seriesDetails(source, 21)
        assertEquals("Two episodes of colour bars.", show.info.plot)
        assertEquals(listOf(1), show.seasons.map { it.number })
        assertEquals(listOf("Pilot" to 1, "Second" to 2), show.episodes.map { it.title to it.number })

        val movie = db.vod().movie(source.id, 11)!!
        val stream = vod.movieStream(source, movie)
        val url = stream.url.toHttpUrl()
        assertEquals("the file as it is", "/library/parts/111/1/file.mp4", url.encodedPath)
        assertEquals("the token goes in a header", FakePlex.SERVER_TOKEN, stream.plex!!.stream.headers["X-Plex-Token"])
        assertEquals("not in the address", null, url.queryParameter("X-Plex-Token"))
        assertEquals("/library/parts/2102/1/file.mkv", vod.episodeStream(source, 212).url.toHttpUrl().encodedPath)
    }

    @Test
    fun `deleting a film or an episode, where the server allows it`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        vod.setFavourite(source.id, CAT_MOVIE, 11, true)
        val notices = Notices()
        vod = VodRepository(db, playlists, CategoryStore(db), plex, notices)

        fake.allowsDeletion = false
        assertFalse(vod.canDelete(source.id))
        assertFalse("refused: nothing changes", vod.deleteMovie(source.id, 11))
        assertNotNull(db.vod().movie(source.id, 11))
        assertEquals(appString(R.string.vod_not_deleted), notices.current.value?.title)

        fake.allowsDeletion = true
        assertFalse("still the answer from before: asked again after a sync", vod.canDelete(source.id))
        vod.sync(source)
        assertTrue(vod.canDelete(source.id))
        assertTrue(vod.deleteMovie(source.id, 11))
        assertEquals(listOf("11"), fake.deleted)
        assertNull(db.vod().movie(source.id, 11))
        assertEquals(emptyList<Long>(), vod.favouriteOrder(source.id, CAT_MOVIE))
        assertFalse("not on Home's recently added", vod.observeNewestCards(source.id, CAT_MOVIE, 10).first().any { it.id == 11L })

        vod.seriesDetails(source, 21)
        assertEquals(VodRepository.EpisodeDeleted.EPISODE, vod.deleteEpisode(source.id, 21, 212))
        assertEquals("the page is fetched again", listOf("Pilot"), vod.seriesDetails(source, 21).episodes.map { it.title })
        // The last one takes the series with it, on the server and here.
        assertEquals(VodRepository.EpisodeDeleted.SERIES, vod.deleteEpisode(source.id, 21, 211))
        assertNull(db.vod().series(source.id, 21))
    }

    @Test
    fun `recently added leaves out a watched film and a series with every episode watched`() = runBlocking {
        fake.shows += FakePlex.show("22", "Watched Show")
        fake.episodes += FakePlex.episode("22", "Watched Show", "221", 1, 1, "Only")
        fake.watched += listOf("11", "221", "211") // Test Show's second episode is not watched
        fake.viewOffset["12"] = 100_000 // Sintel part-watched
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        suspend fun newest(type: String) = vod.observeNewestCards(source.id, type, 10).first().map { it.id }

        assertEquals(listOf(12L), newest(CAT_MOVIE))
        assertEquals(listOf(21L), newest(CAT_SERIES))

        // The last episode not watched, marked watched here: the series goes.
        assertTrue(vod.setWatched(source.id, 212, 21, watched = true))
        assertEquals(emptyList<Long>(), newest(CAT_SERIES))
        // And a film marked watched here.
        assertTrue(vod.setWatched(source.id, 12, null, watched = true))
        assertEquals(emptyList<Long>(), newest(CAT_MOVIE))
    }

    @Test
    fun `a look finds titles added since, and a new episode updates its series without a sync`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        val lookedAt = System.currentTimeMillis()
        val now = lookedAt / 1000
        // A new episode of a series already here: no sync needed, its counts come now.
        val show = fake.shows.first().getValue("ratingKey").toString().trim('"')
        val before = db.vod().series(source.id, show.toLong())!!.episodes
        fake.episodes += FakePlex.episode(show, "x", "991", 9, 9, "New one", addedAt = now)
        assertFalse(vod.refreshPlayState(db.playlists().get(source.id)!!, lookedAt))
        assertEquals((before ?: 0) + 1, db.vod().series(source.id, show.toLong())!!.episodes)

        // A film not here yet: the look says so, for the caller to sync the films and series.
        fake.movies += FakePlex.film("13", "New Film", addedAt = now)
        assertTrue(vod.refreshPlayState(db.playlists().get(source.id)!!, lookedAt))
    }

    @Test
    fun `a series' delete watched episodes is read from and saved to its server`() = runBlocking {
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        val source = homePlex()
        vod.sync(source)
        assertEquals(PlexAutoDelete.NEVER, vod.autoDeleteWatched(source.id, 21))
        assertTrue(vod.setAutoDeleteWatched(source.id, 21, PlexAutoDelete.AFTER_A_WEEK))
        assertEquals(7, fake.autoDelete["21"])
        assertEquals(PlexAutoDelete.AFTER_A_WEEK, vod.autoDeleteWatched(source.id, 21))
    }
}
