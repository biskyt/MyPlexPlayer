package com.biskyt.myplexplayer.baselineprofile

import java.net.InetAddress
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/**
 * Stands in for plex.tv on the device itself, for the benchmark builds of the app (their BenchmarkApp sends plex.tv's
 * requests here). Its Plex sign-in code is entered at once, and its one server is the real Plex Media Server that the
 * Benchmarks workflow starts on the runner (.github/scripts/start-plex.sh): the emulator reaches the runner at
 * 10.0.2.2. That server is unclaimed, so it gets no token: it answers local requests without one. Plex's other online services (the TV guide, Discover) answer 404.
 *
 * The port is fixed: the app keeps no address for plex.tv, and BenchmarkApp has the same port.
 */
object PlexTvStandIn {
    private const val PORT = 8765

    /** The runner's Plex Media Server, as the emulator reaches it. */
    private const val SERVER = "http://10.0.2.2:32400"

    private val machineId: String by lazy {
        val request = Request.Builder().url("$SERVER/identity").header("Accept", "application/json").build()
        val body = OkHttpClient().newCall(request).execute().use { it.body!!.string() }
        Regex("\"machineIdentifier\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1)
            ?: throw AssertionError("No Plex Media Server at $SERVER: $body")
    }

    private val server: MockWebServer by lazy {
        MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = answer(request.requestUrl!!.encodedPath, request.method.orEmpty())
            }
            start(InetAddress.getByName("127.0.0.1"), PORT)
        }
    }

    /** Starts the stand-in, once the server is known to answer. */
    fun start() {
        machineId
        server
    }

    private fun answer(path: String, method: String): MockResponse = when {
        path == "/api/v2/pins" && method == "POST" -> json("""{"id":1,"code":"BNCH","expiresIn":900}""").setResponseCode(201)
        path == "/api/v2/pins/1" -> json("""{"id":1,"code":"BNCH","authToken":"benchmark"}""")
        path == "/api/v2/resources" -> json(
            """[{"name":"Benchmark Plex","clientIdentifier":"$machineId","provides":"server","owned":true,""" +
                """"connections":[{"uri":"$SERVER","local":true,"relay":false}]}]"""
        )
        else -> MockResponse().setResponseCode(404)
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
}
