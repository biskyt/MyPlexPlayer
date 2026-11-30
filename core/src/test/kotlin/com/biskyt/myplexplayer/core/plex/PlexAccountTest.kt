package com.biskyt.myplexplayer.core.plex

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Sign-in and servers, against plex.tv's replies on the owner's account (spikes/plex_spike.py, sanitised). Real
 * time throughout (runBlocking): picking an address races real connections.
 */
class PlexAccountTest {
    private val plexTv = MockWebServer()
    private val home = MockWebServer()
    private val outside = MockWebServer()
    private val relay = MockWebServer()
    private val more = mutableListOf<MockWebServer>()

    /**
     * A server of its own, for a test's next case: a probe cut off before it reached the last case's server leaves that
     * server's queued answer unused, which the next request to it would get.
     */
    private fun fresh() = MockWebServer().also { more += it }
    private val device = PlexDevice(clientId = "client-1", product = "MyPlexPlayer", version = "0.1.0")
    private lateinit var account: PlexAccount

    private val identity = MockResponse().setBody(fixture("identity"))

    @Before
    fun setUp() {
        plexTv.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.requestUrl!!.encodedPath) {
                "/api/v2/pins" -> MockResponse().setResponseCode(201).setBody(fixture("pins-create"))
                "/api/v2/pins/1001" -> MockResponse().setBody(fixture("pins-claimed"))
                "/api/v2/resources" ->
                    if (request.getHeader("X-Plex-Token") == "account-token") {
                        MockResponse().setBody(fixture("resources"))
                    } else {
                        MockResponse().setResponseCode(401)
                    }
                "/settings/favoriteChannels" ->
                    if (request.getHeader("X-Plex-Token") == "account-token" && request.getHeader("X-Plex-Provider-Version") == "5.1") {
                        MockResponse().setBody(fixture("favourite-channels"))
                    } else {
                        MockResponse().setResponseCode(401)
                    }
                else -> MockResponse().setResponseCode(404)
            }
        }
        account = PlexAccount(OkHttpClient(), device, plexTv.url("/").toString(), guideUrl = plexTv.url("/").toString())
    }

    @After
    fun tearDown() = (listOf(plexTv, home, outside, relay) + more).forEach { it.shutdown() }

    @Test
    fun `the account's favourite channels, each with its server`() = runBlocking {
        val favourites = account.favouriteChannels("account-token")
        // One without an id is kept (to be saved back as it was), with no id.
        assertEquals(listOf("5fc705db-ch1", "5fc705db-ch9", null), favourites.map { it.id })
        assertEquals(listOf("MACHINEID0", "MACHINEID1", "MACHINEID0"), favourites.map { it.machineId })
        assertNull(PlexFavouriteChannel.of("x", "elsewhere", "X", "1", null).machineId)
    }

    @Test
    fun `favourite channels are saved as Plex keeps them, every field read sent back`() = runBlocking {
        val favourites = account.favouriteChannels("account-token")
        plexTv.takeRequest()
        account.saveFavouriteChannels("account-token", favourites.reversed())
        val put = plexTv.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("5.1", put.getHeader("X-Plex-Provider-Version"))
        assertTrue(put.getHeader("Content-Type")!!.startsWith("application/json"))
        // A JSON array, as Plezy sends it, of each as Plex sent it: one this app can't use (no id) included.
        val sent = Json.parseToJsonElement(put.body.readUtf8()).jsonArray
        val read = Json.parseToJsonElement(fixture("favourite-channels")).jsonObject["MediaContainer"]!!.jsonObject["FavoriteChannel"]!!
        assertEquals(read.jsonArray.reversed(), sent.toList())
        assertEquals("server://M/p:1", PlexFavouriteChannel.source("M", "p:1"))
    }

    @Test
    fun `a short code to enter at plex dot tv slash link, then the token once it's entered`() = runBlocking {
        val pin = account.createPin()
        assertEquals("ABCD", pin.code)
        assertEquals(900, pin.expiresIn)
        assertNull(pin.authToken)
        val created = plexTv.takeRequest()
        assertEquals("POST", created.method)
        assertNull("the short code, not a strong one", created.requestUrl!!.queryParameter("strong"))
        assertEquals("client-1", created.getHeader("X-Plex-Client-Identifier"))
        assertEquals("MyPlexPlayer", created.getHeader("X-Plex-Product"))
        assertNull(created.getHeader("X-Plex-Token"))

        assertEquals("TOKEN", account.pin(pin.id).authToken)
    }

    @Test
    fun `the account's servers, its own and shared, with their own tokens`() = runBlocking {
        val servers = account.servers("account-token")
        assertEquals("players aren't servers", listOf("MACHINEID0", "MACHINEID1"), servers.map { it.clientIdentifier })
        assertEquals(listOf(true, false), servers.map { it.owned })
        assertEquals(listOf("TOKEN0", "TOKEN1"), servers.map { it.accessToken })
        assertEquals(listOf(true, false, true), servers[0].connections.map { it.local || it.relay })
        val url = plexTv.takeRequest().requestUrl!!
        assertEquals(listOf("1", "1"), listOf("includeHttps", "includeIPv6").map { url.queryParameter(it) })
        assertNull("no relay addresses: the relay is never used", url.queryParameter("includeRelay"))
    }

    @Test
    fun `a refused account token says so`() = runBlocking {
        try {
            account.servers("old-token")
            fail("expected a failure")
        } catch (e: PlexException) {
            assertEquals(PlexException.Reason.UNAUTHORIZED, e.reason)
        }
    }

    @Test
    fun `the home address wins even when another answers first, and gets the server's token`() = runBlocking {
        // The outside address answers at once, and the home one a second later: the home one still wins.
        home.enqueue(identity.clone().setBodyDelay(1_000, TimeUnit.MILLISECONDS))
        outside.enqueue(identity.clone())
        val chosen = account.connection(server(home to Kind.HOME, outside to Kind.OUTSIDE))
        assertEquals(uri(home), chosen?.uri)
        assertEquals(PlexAddressKind.LOCAL, chosen?.kind)
        assertEquals("server-token", home.takeRequest().getHeader("X-Plex-Token"))
    }

    @Test
    fun `an outside address when no home one answers, and never the relay`() = runBlocking {
        relay.enqueue(identity.clone())
        outside.enqueue(identity.clone().setBodyDelay(300, TimeUnit.MILLISECONDS))
        repeat(2) {
            // a shared server's, from outside its home (twice: OkHttp may try again)
            home.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        }
        val all = server(home to Kind.HOME, relay to Kind.RELAY, outside to Kind.OUTSIDE)
        assertEquals(uri(outside), account.connection(all)?.uri)

        // The relay alone answers: no address, as the relay is never used.
        val gone = fresh().apply { repeat(2) { enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) } }
        val onlyRelay = fresh().apply { enqueue(identity.clone()) }
        assertNull(account.connection(server(gone to Kind.HOME, onlyRelay to Kind.RELAY)))
        assertEquals("the relay is not asked", 0, onlyRelay.requestCount)
    }

    @Test
    fun `an address that answers doesn't wait long for others`() = runBlocking {
        home.enqueue(identity.clone())
        outside.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // still waiting
        assertQuick { assertEquals(uri(home), account.connection(server(home to Kind.HOME, outside to Kind.OUTSIDE))?.uri) }

        // Away from home: the home address hangs, and the outside one, which answered first, is taken once the home
        // one's own, shorter time runs out.
        val away = fresh().apply { enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) }
        val reached = fresh().apply { enqueue(identity.clone()) }
        assertQuick {
            val chosen = account.connection(server(away to Kind.HOME, reached to Kind.OUTSIDE), localTimeoutMs = 500)
            assertEquals(uri(reached), chosen?.uri)
            assertEquals(PlexAddressKind.REMOTE, chosen?.kind)
        }

        // An address that sends its headers and then stalls is cut off too (the home one, slow, answers once it's stalled).
        val slow = fresh().apply { enqueue(identity.clone().setHeadersDelay(300, TimeUnit.MILLISECONDS)) }
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { stalls ->
            thread(isDaemon = true) {
                runCatching {
                    stalls.accept().use { socket ->
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\n{".toByteArray())
                        socket.getInputStream().readBytes() // until the client gives up and closes the socket
                    }
                }
            }
            val stalled = PlexConnection("http://127.0.0.1:${stalls.localPort}")
            val both = server(slow to Kind.HOME).let { it.copy(connections = it.connections + stalled) }
            assertQuick { assertEquals(uri(slow), account.connection(both)?.uri) }
        }
    }

    private inline fun assertQuick(block: () -> Unit) {
        val started = System.nanoTime()
        block()
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 3_000)
    }

    @Test
    fun `an address where another server answers isn't the server's`() = runBlocking {
        // Another server at a shared server's home address, on this home network.
        home.enqueue(MockResponse().setBody(fixture("identity").replace("MACHINEID", "OTHERSERVER")))
        outside.enqueue(identity.clone())
        assertEquals(uri(outside), account.connection(server(home to Kind.HOME, outside to Kind.OUTSIDE))?.uri)
    }

    @Test
    fun `no address when none answers as a Plex server in time`() = runBlocking {
        home.enqueue(MockResponse().setBody("<html>a router's page</html>"))
        outside.enqueue(MockResponse().setResponseCode(401))
        relay.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val none = account.connection(
            server(home to Kind.HOME, outside to Kind.OUTSIDE, relay to Kind.RELAY),
            timeoutMs = 500
        )
        assertNull(none)
    }

    @Test
    fun `a test of the connection tries every address but the relay, and says what happened at each`() = runBlocking {
        home.enqueue(identity.clone())
        outside.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)) // still waiting
        relay.enqueue(identity.clone())
        val other = fresh().apply { enqueue(MockResponse().setBody(fixture("identity").replace("MACHINEID", "OTHERSERVER"))) }
        // A port that nothing listens on: the connection is refused.
        val closed = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val refused = PlexConnection("http://127.0.0.1:$closed?X-Plex-Token=secret")
        val all = server(relay to Kind.RELAY, outside to Kind.OUTSIDE, home to Kind.HOME, other to Kind.OUTSIDE)
            .let { it.copy(connections = it.connections + refused) }

        val probes = account.probe(all, timeoutMs = 500)

        assertEquals(
            listOf(
                Triple(PlexAddressKind.LOCAL, uri(home), PlexProbe.Outcome.ANSWERED),
                Triple(PlexAddressKind.REMOTE, uri(outside), PlexProbe.Outcome.NO_ANSWER),
                Triple(PlexAddressKind.REMOTE, uri(other), PlexProbe.Outcome.OTHER_SERVER),
                // Its address with no token.
                Triple(PlexAddressKind.REMOTE, "http://127.0.0.1:$closed", PlexProbe.Outcome.REFUSED),
                Triple(PlexAddressKind.RELAY, uri(relay), PlexProbe.Outcome.NOT_USED),
            ),
            probes.map { Triple(it.kind, it.address, it.outcome) }
        )
        assertEquals("the relay is not asked", 0, relay.requestCount)
        assertTrue("the time limit, not the client's own", probes[1].ms in 400L..2_900L)
        assertTrue(probes.none { "secret" in it.toString() })
    }

    @Test
    fun `a relay listed first with the same address does not hide the direct address`() = runBlocking {
        repeat(2) { home.enqueue(identity.clone()) }
        val direct = server(home to Kind.HOME)
        val both = direct.copy(connections = listOf(PlexConnection(uri(home), relay = true)) + direct.connections)

        assertEquals(uri(home), account.connection(both)?.uri)
        assertEquals(
            listOf(PlexAddressKind.LOCAL to PlexProbe.Outcome.ANSWERED, PlexAddressKind.RELAY to PlexProbe.Outcome.NOT_USED),
            account.probe(both).map { it.kind to it.outcome }
        )
    }

    @Test
    fun `a failed try names its kind of failure`() {
        fun outcome(cause: Throwable?, reason: PlexException.Reason = PlexException.Reason.UNREACHABLE, code: Int = 0) =
            probeFailure(PlexException("failed", cause, reason, code))
        assertEquals(PlexProbe.Outcome.NO_DNS to null, outcome(java.net.UnknownHostException("plex.example")))
        assertEquals(PlexProbe.Outcome.REFUSED to null, outcome(java.net.ConnectException("refused")))
        assertEquals(PlexProbe.Outcome.NO_ANSWER to null, outcome(java.net.SocketTimeoutException("timeout")))
        assertEquals(
            PlexProbe.Outcome.TLS_FAILED to "SSLHandshakeException",
            outcome(javax.net.ssl.SSLHandshakeException("bad certificate"))
        )
        // Deeper in the cause chain too: OkHttp can wrap one failure in another.
        assertEquals(
            PlexProbe.Outcome.NO_DNS to null,
            outcome(java.io.IOException("wrapped", java.io.IOException("again", java.net.UnknownHostException("plex.example"))))
        )
        assertEquals(PlexProbe.Outcome.FAILED to "HTTP 401", outcome(null, PlexException.Reason.UNAUTHORIZED, 401))
        assertEquals(PlexProbe.Outcome.FAILED to "HTTP 503", outcome(null, PlexException.Reason.SERVER_ERROR, 503))
        assertEquals(
            PlexProbe.Outcome.FAILED to "IllegalArgumentException",
            outcome(IllegalArgumentException("not JSON"), PlexException.Reason.UNEXPECTED_RESPONSE)
        )
        // An unknown failure is named by its root cause.
        assertEquals(PlexProbe.Outcome.FAILED to "EOFException", outcome(java.io.IOException("wrapped", java.io.EOFException())))
    }

    private enum class Kind { HOME, OUTSIDE, RELAY }

    private fun server(vararg connections: Pair<MockWebServer, Kind>) = PlexResource(
        clientIdentifier = "MACHINEID",
        provides = "server",
        accessToken = "server-token",
        connections = connections.map { (at, kind) -> PlexConnection(uri(at), kind == Kind.HOME, kind == Kind.RELAY) },
    )

    private fun uri(server: MockWebServer) = server.url("/").toString().trimEnd('/')

    private fun fixture(name: String) = javaClass.getResource("/plex/$name.json")!!.readText()
}
