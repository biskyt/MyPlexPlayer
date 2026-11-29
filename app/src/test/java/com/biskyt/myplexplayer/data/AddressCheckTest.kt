package com.biskyt.myplexplayer.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.biskyt.myplexplayer.core.plex.PlexAddressKind
import com.biskyt.myplexplayer.data.db.AppDatabase
import com.biskyt.myplexplayer.data.db.PlaylistEntity
import com.biskyt.myplexplayer.testutil.FakePlex
import com.biskyt.myplexplayer.testutil.plexResources
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Away from home, the saved address does not answer. Every sync waits for the address check first (the owner,
 * 2026-11-29), so that no sync uses the old address, also one that starts before the app's own check.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.biskyt.myplexplayer.testutil.PlainApp::class)
class AddressCheckTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val fake = FakePlex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var db: AppDatabase
    private lateinit var plex: PlexSources
    private lateinit var vod: VodRepository
    private lateinit var sync: SyncManager
    private lateinit var source: PlaylistEntity

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val settings = SettingsRepository(context)
        val categoryStore = CategoryStore(db)
        val epg = EpgRepository(db)
        plex = PlexSources(db, OkHttpClient(), settings).apply {
            plexTv = fake.url
            plexGuide = fake.url
            appShown = true // as after MainActivity.onStart
        }
        val playlists = PlaylistRepository(db, settings, epg, categoryStore, plex)
        vod = VodRepository(db, playlists, categoryStore, plex, Notices())
        sync = SyncManager(scope, playlists, vod, epg, settings, plex::checkAddressOnce)
        plex.signIn(FakePlex.ACCOUNT_TOKEN)
        source = saved()
        settings.update { it.copy(activePlaylistId = source.id) }
    }

    @After
    fun tearDown() {
        scope.cancel()
        fake.close()
        db.close()
    }

    private suspend fun saved() = db.playlists().all().single { it.machineId == FakePlex.MACHINE_ID }

    /** The address kept from home, which does not answer here; its kind not known (as saved before 1.23.0). */
    private suspend fun away() = db.playlists().upsert(saved().copy(server = GONE, addressKind = null))

    @Test
    fun `a sync started before the app's own check uses the address that the check finds`() = runBlocking {
        away()
        assertTrue(sync.refreshNow(source.id).isSuccess)
        assertEquals(fake.url, saved().server)
        assertEquals(PlexAddressKind.LOCAL.name, saved().addressKind)
        assertTrue(db.vod().moviesSnapshot(source.id).isNotEmpty())
    }

    @Test
    fun `the look when the app comes to the front checks the address first too`() = runBlocking {
        vod.sync(saved()) // a sync before, at the address that answered then
        away()
        sync.refreshPlayState(source.id, syncIfDue = false)
        assertEquals(fake.url, saved().server)
    }

    @Test
    fun `a sync that starts while the check runs waits for it, and the check runs once`() = runBlocking {
        // plex.tv answers slowly, so the sync starts while the check waits for it.
        val asked = AtomicInteger()
        val slowPlexTv = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = if (request.requestUrl!!.encodedPath == "/api/v2/resources") {
                    asked.incrementAndGet()
                    MockResponse().setBody(plexResources(fake.url).toString()).setBodyDelay(1, TimeUnit.SECONDS)
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
            start()
        }
        try {
            plex.plexTv = slowPlexTv.url("/").toString()
            away()
            val check = scope.launch { plex.checkAddressOnce(source.id) }
            withTimeout(10_000) { while (asked.get() == 0) delay(10) }
            assertTrue(sync.refreshNow(source.id).isSuccess)
            check.join()
            assertEquals(fake.url, saved().server)
            assertEquals("one check for the two", 1, asked.get())
        } finally {
            slowPlexTv.shutdown()
        }
    }

    @Test
    fun `a check while the app is not shown does not count, so the first check once it is shown runs again`() = runBlocking {
        // A worker started the app's process in the background: its sync still gets the address found now.
        plex.appShown = false
        away()
        plex.checkAddressOnce(source.id)
        assertEquals(fake.url, saved().server)

        // The user opens the app later in the same process, on another network.
        away()
        plex.appShown = true
        plex.checkAddressOnce(source.id)
        assertEquals(fake.url, saved().server)
    }

    @Test
    fun `a check that fails does not count, so the next call checks again`() = runBlocking {
        away()
        plex.plexTv = GONE // plex.tv out of reach
        plex.checkAddressOnce(source.id)
        assertEquals(GONE, saved().server)

        plex.plexTv = fake.url
        plex.checkAddressOnce(source.id)
        assertEquals(fake.url, saved().server)
    }

    private companion object {
        /** Nothing listens there. */
        const val GONE = "http://127.0.0.1:9"
    }
}
