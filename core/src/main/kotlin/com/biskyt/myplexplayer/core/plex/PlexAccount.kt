package com.biskyt.myplexplayer.core.plex

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * A sign-in code: the user enters [code] at plex.tv/link; [authToken] is set once they have. It lasts [expiresIn]
 * seconds (15 minutes on the owner's account), after which a new one is needed.
 */
@Serializable
data class PlexPin(val id: Long, val code: String, val expiresIn: Int = 0, val authToken: String? = null)

/**
 * A server the account can use, from plex.tv: [clientIdentifier] is its machine identifier, [accessToken] the token
 * for it (its own, not the account's), and [owned] false for a server shared by someone else.
 */
@Serializable
data class PlexResource(
    val name: String = "",
    val clientIdentifier: String,
    val provides: String = "",
    val owned: Boolean = false,
    val accessToken: String? = null,
    val connections: List<PlexConnection> = emptyList(),
)

/** One address of a server: on the home network ([local]), from outside, or through Plex's [relay] (never used). */
@Serializable
data class PlexConnection(val uri: String, val local: Boolean = false, val relay: Boolean = false)

/**
 * One of the account's favourite Live TV channels, kept as Plex sent it ([json], every field), so a save sends it back
 * unchanged: [id] is the channel's id in its server's lineup (as [PlexChannel.tuneKey]), and [source] says which
 * server and guide (`server://{machine id}/{provider}`).
 */
class PlexFavouriteChannel(val json: JsonObject) {
    val id: String? get() = text("id")
    val source: String get() = text("source").orEmpty()

    /** The machine identifier of the server the channel is on, or null if [source] doesn't name one. */
    val machineId: String?
        get() = source.removePrefix(SERVER).takeIf { it != source }?.substringBefore('/')?.ifEmpty { null }

    private fun text(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    override fun equals(other: Any?) = other is PlexFavouriteChannel && other.json == json

    override fun hashCode() = json.hashCode()

    companion object {
        private const val SERVER = "server://"

        /** The [source] of a channel of server [machineId]'s guide [provider]. */
        fun source(machineId: String, provider: String) = "$SERVER$machineId/$provider"

        /** A new favourite, named as Plex's apps name it: [id], [source], its [title], number ([vcn]) and logo ([thumb]). */
        fun of(id: String, source: String, title: String, vcn: String, thumb: String?) = PlexFavouriteChannel(
            buildJsonObject {
                put("id", id)
                put("source", source)
                put("title", title)
                put("vcn", vcn)
                thumb?.let { put("thumb", it) }
            }
        )
    }
}

@Serializable
internal class PlexFavouritesResponse(@SerialName("MediaContainer") val container: JsonObject = JsonObject(emptyMap()))

/**
 * The account side of Plex, on plex.tv: sign-in with a short code entered at plex.tv/link, then the account's
 * servers and the best address for each. Proven on the owner's account (`spikes/plex_spike.py`; see
 * docs/plex-api.md).
 */
class PlexAccount(
    private val http: OkHttpClient,
    private val device: PlexDevice,
    baseUrl: String = PLEX_TV,
    guideUrl: String = EPG_PROVIDER,
    discoverUrl: String = DISCOVER,
) {

    private val base: HttpUrl = plexBase(baseUrl)
    private val guide: HttpUrl = plexBase(guideUrl)
    private val discover: HttpUrl = plexBase(discoverUrl)

    /** A new short code for plex.tv/link ("strong" codes are longer, for a link the app opens itself). */
    suspend fun createPin(): PlexPin = call("POST", url("api/v2/pins"), token = null)

    /** [id]'s code as it stands: [PlexPin.authToken] stays null until the user enters it. Ask every second or two. */
    suspend fun pin(id: Long): PlexPin = call("GET", url("api/v2/pins/$id"), token = null)

    /** The servers the account ([token]) can use, its own and shared ones, with every address of each. */
    suspend fun servers(token: String): List<PlexResource> = call<List<PlexResource>>(
        "GET",
        url("api/v2/resources") {
            addQueryParameter("includeHttps", "1")
            addQueryParameter("includeIPv6", "1")
        },
        token
    ).filter { "server" in it.provides.split(',') }

    /**
     * [server] at its best address. Plex's relay is never used: it is slow and limited, and the owner's server is never
     * far enough away to need it (the owner, 2026-11-29). Every other address is tried at once:
     * - The first home address ([PlexConnection.local]) that answers wins at once. A home address gets [localTimeoutMs]:
     *   on the home network the server answers in milliseconds, and away from home a private address only times out.
     * - An outside address is used only when no home address answers: the first one to answer, within [timeoutMs].
     *
     * Null if no address answers in time (a shared server's home addresses do not answer from outside its home).
     */
    suspend fun connect(server: PlexResource, timeoutMs: Long = CONNECT_TIMEOUT_MS, localTimeoutMs: Long = LOCAL_TIMEOUT_MS): PlexServer? =
        coroutineScope {
            // Its own dispatcher: probes are not queued behind other calls to the same host.
            val dispatcher = Dispatcher()
            fun probe(connections: List<PlexConnection>, waitMs: Long): Channel<PlexConnection> {
                val quick = http.newBuilder().dispatcher(dispatcher).callTimeout(waitMs, TimeUnit.MILLISECONDS).build()
                val answered = Channel<PlexConnection>(Channel.UNLIMITED)
                val probes = connections.map { connection ->
                    launch { if (isServer(quick, connection.uri, server)) answered.send(connection) }
                }
                launch {
                    probes.joinAll()
                    answered.close()
                }
                return answered
            }
            val (home, outside) = server.connections.filterNot { it.relay }.distinctBy { it.uri }.partition { it.local }
            val homeAnswers = probe(home, localTimeoutMs)
            val outsideAnswers = probe(outside, timeoutMs)
            // An outside address only once every home one has failed: an outside answer that came first waits in its channel.
            val best = try {
                homeAnswers.receiveCatching().getOrNull() ?: outsideAnswers.receiveCatching().getOrNull()
            } finally {
                coroutineContext.cancelChildren() // cancels the calls still waiting
                dispatcher.executorService.shutdown() // its threads end once those calls do, also after a cancel
            }
            best?.let { PlexServer(it.uri, server.accessToken) }
        }

    /**
     * The account's ([token]) favourite Live TV channels, kept by Plex's guide service rather than a server (as
     * Plezy reads them): each names its server ([PlexFavouriteChannel.machineId]) and channel.
     */
    private val favouritesUrl get() = guide.at("settings/favoriteChannels")

    suspend fun favouriteChannels(token: String): List<PlexFavouriteChannel> {
        val list = call<PlexFavouritesResponse>("GET", favouritesUrl, token, PROVIDER_HEADER).container["FavoriteChannel"]
        // A lone one may come as an object rather than a list.
        return when (list) {
            is JsonArray -> list.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(list)
            else -> emptyList()
        }.map(::PlexFavouriteChannel)
    }

    /**
     * Saves [channels] as the account's favourite Live TV channels, every server's, in this order: Plex keeps the
     * whole list, so one added or taken off is the list as read with it changed, every other one sent back as Plex
     * sent it. Sent as Plezy does (a JSON array), proven on the owner's account (docs/plex-api.md, row 17).
     */
    suspend fun saveFavouriteChannels(token: String, channels: List<PlexFavouriteChannel>) {
        val request = plexRequest(
            "PUT",
            favouritesUrl,
            plexHeaders(device, token) + PROVIDER_HEADER,
            JsonArray(channels.map { it.json }).toString().toRequestBody(JSON)
        )
        http.execute(request) { }
    }

    /**
     * A person on Plex's Discover service, by their [tagKey] ([PlexTag.tagKey]), with the account's [token] (a shared
     * server's user has one too): biography, birth and kinds of work. Null if Discover has no such person.
     */
    suspend fun person(token: String, tagKey: String): PlexPerson? =
        call<PlexPersonResponse>("GET", discover.at("library/people/$tagKey"), token).container.people.firstOrNull()

    /**
     * Every credit of a person on Discover, in groups by kind ([PlexCreditGroup.type]). Discover sends all of them in one
     * reply: it does not page them (docs/plex-api.md 29).
     */
    suspend fun credits(token: String, tagKey: String): List<PlexCreditGroup> = call<PlexCreditsResponse>(
        "GET",
        discover.at("library/people/$tagKey/credits") { addQueryParameter("includeMeta", "1") },
        token
    ).container.groups

    /**
     * A title on Discover, by its id there (a credit's [PersonCredit.ratingKey], or the end of a server title's guid,
     * [plexGuidId]), with the account's [token]. Null if Discover sends no title.
     */
    suspend fun discoverTitle(token: String, ratingKey: String): DiscoverTitle? = call<PlexGuidsResponse>(
        "GET",
        discover.at("library/metadata/$ratingKey") { addQueryParameter("includeGuids", "1") },
        token
    ).container.items.firstOrNull()?.toTitle()

    /**
     * Whether [uri] is [server]: its /identity gives the machine identifier plex.tv listed it under (the same on
     * the owner's server). Another server can answer at an address, such as a shared server's home address on
     * this home network.
     */
    private suspend fun isServer(client: OkHttpClient, uri: String, server: PlexResource): Boolean = try {
        PlexClient(client, PlexServer(uri, server.accessToken), device).identity() == server.clientIdentifier
    } catch (ignored: PlexException) { // doesn't answer (in time), or isn't a Plex server
        false
    }

    private fun url(path: String, query: HttpUrl.Builder.() -> Unit = {}): HttpUrl = base.at(path, query)

    private suspend inline fun <reified T> call(method: String, url: HttpUrl, token: String?, vararg extra: Pair<String, String>): T =
        http.fetch(method, url, plexHeaders(device, token) + extra)

    companion object {
        const val PLEX_TV = "https://plex.tv/"

        /** Plex's guide service, which keeps the account's favourite channels. */
        const val EPG_PROVIDER = "https://epg.provider.plex.tv/"

        /** Plex's Discover service, which knows every person's biography and credits. */
        const val DISCOVER = "https://discover.provider.plex.tv/"

        /** Without it the guide service answers with no favourites, not an error. */
        private val PROVIDER_HEADER = "X-Plex-Provider-Version" to "5.1"
        private val JSON = "application/json".toMediaType()

        /** How long an outside address has to answer. */
        const val CONNECT_TIMEOUT_MS = 6_000L

        /** How long a home address has to answer: on the home network, the server answers in milliseconds. */
        const val LOCAL_TIMEOUT_MS = 2_000L
    }
}
