package com.biskyt.myplexplayer.launcher

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import com.biskyt.myplexplayer.testutil.BoardTitles
import com.biskyt.myplexplayer.testutil.TestApp
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The launcher's pictures come from the app's picture loader and its cache (its User-Agent, the server's token), and
 * only those of the app's own cards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LauncherImagesTest {
    private val app = ApplicationProvider.getApplicationContext<TestApp>()

    /** A real picture: the loader decodes what it downloads, and keeps only what it can read. */
    private val poster = BoardTitles.art("/art/poster.jpg")

    /** What the server sends for poster.jpg. */
    @Volatile private var posterBody = poster

    /** A server with one picture, poster.jpg: what it was asked for is in [requests]. */
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<String>()
    private val base get() = server.url("/").toString()

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty().also(requests::add)
                return if (path.endsWith("poster.jpg")) {
                    MockResponse().setBody(Buffer().write(posterBody))
                } else {
                    MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        // The loader is the whole JVM's: this test's own, with this app's client and cache.
        SingletonImageLoader.reset()
        Robolectric.setupContentProvider(LauncherImageProvider::class.java, LauncherImages.authority(app))
    }

    @After
    fun tearDown() {
        LauncherImages.clear(app)
        // The picture cache is the whole JVM's: a later test can get this server's port again.
        SingletonImageLoader.get(app).diskCache?.remove(base + "art/poster.jpg")
        server.shutdown()
        SingletonImageLoader.reset()
    }

    private fun read(uri: Uri) = app.contentResolver.openInputStream(uri)!!.use { it.readBytes() }

    private fun posterRequests() = requests.count { it.contains("poster.jpg") }

    @Test
    fun `a card's picture is downloaded once, then served from the app's picture cache`() {
        val url = base + "art/poster.jpg"
        val uri = LauncherImages.publish(app, listOf(url)).getValue(url)
        assertEquals("content", uri.scheme)
        assertArrayEquals(poster, read(uri))
        assertEquals("one request", 1, posterRequests())
        // Kept: no second request.
        assertArrayEquals(poster, read(uri))
        assertEquals(1, posterRequests())
    }

    @Test
    fun `a picture that the app's screens showed already is not downloaded again`() {
        val url = base + "art/poster.jpg"
        runBlocking { SingletonImageLoader.get(app).execute(ImageRequest.Builder(app).data(url).build()) }
        assertEquals(1, posterRequests())
        val uri = LauncherImages.publish(app, listOf(url)).getValue(url)
        assertArrayEquals(poster, read(uri))
        assertEquals(1, posterRequests())
    }

    @Test
    fun `a server's answer that is not a picture is not served`() {
        posterBody = "<html>Not found</html>".toByteArray()
        val url = base + "art/poster.jpg"
        val uri = LauncherImages.publish(app, listOf(url)).getValue(url)
        assertThrows(FileNotFoundException::class.java) { read(uri) }
        // Nor when it is asked for again, and the server is not asked again soon.
        assertThrows(FileNotFoundException::class.java) { read(uri) }
        assertEquals(1, posterRequests())
    }

    @Test
    fun `a picture is downloaded again some time after the server sent something else`() =
        downloadedAgainAfterErrorPage(System.currentTimeMillis() - LauncherImages.RETRY_MS)

    @Test
    fun `a picture is downloaded again when the clock was put back after the server sent something else`() =
        downloadedAgainAfterErrorPage(System.currentTimeMillis() + LauncherImages.RETRY_MS)

    /** The server sends an error page, then the picture; the cache's copy of the error page is dated [savedAt]. */
    private fun downloadedAgainAfterErrorPage(savedAt: Long) {
        posterBody = "<html>Busy</html>".toByteArray()
        val url = base + "art/poster.jpg"
        val uri = LauncherImages.publish(app, listOf(url)).getValue(url)
        assertThrows(FileNotFoundException::class.java) { read(uri) }
        posterBody = poster
        SingletonImageLoader.get(app).diskCache!!.openSnapshot(url)!!.use { it.data.toFile().setLastModified(savedAt) }
        assertArrayEquals(poster, read(uri))
        assertEquals(2, posterRequests())
    }

    @Test
    fun `the launcher's own copies from before are deleted`() {
        val old = File(app.cacheDir, "launcher-images").apply { mkdirs() }
        File(old, "0".repeat(32)).writeBytes(poster)
        LauncherImages.publish(app, emptyList())
        assertFalse(old.exists())
    }

    @Test
    fun `an address that is not a card's is not fetched`() {
        val stranger = Uri.parse("content://${LauncherImages.authority(app)}/${LauncherImages.keyOf(base + "art/other.jpg")}")
        assertThrows(FileNotFoundException::class.java) { read(stranger) }
        // A card's picture, then no longer a card's.
        val url = base + "art/poster.jpg"
        val uri = LauncherImages.publish(app, listOf(url)).getValue(url)
        LauncherImages.publish(app, emptyList())
        assertThrows(FileNotFoundException::class.java) { read(uri) }
        assertEquals(0, posterRequests() + requests.count { it.contains("other.jpg") })
    }
}
