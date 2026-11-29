package com.biskyt.myplexplayer.core.plex

import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Where a server's address is: on the server's own network (local), outside it (remote), or Plex's relay. */
enum class PlexAddressKind { LOCAL, REMOTE, RELAY }

/** The kind of this address, as plex.tv lists it. */
val PlexConnection.kind: PlexAddressKind
    get() = when {
        relay -> PlexAddressKind.RELAY
        local -> PlexAddressKind.LOCAL
        else -> PlexAddressKind.REMOTE
    }

/**
 * One address of a server, tried (see [PlexAccount.probe]): its [kind], the [address] with no token, what happened
 * ([outcome]) and after how long ([ms]). [error] names a failure of no known kind: an exception's class name, or the
 * server's HTTP status. Nothing in it holds a token, so it can be shown and logged.
 */
data class PlexProbe(
    val kind: PlexAddressKind,
    val address: String,
    val outcome: Outcome,
    val ms: Long = 0,
    val error: String? = null
) {
    enum class Outcome {
        /** The server answered as itself. */
        ANSWERED,

        /** Another Plex server answered (a shared server's local address, on this network). */
        OTHER_SERVER,

        /** Nothing came in the time limit. */
        NO_ANSWER,

        /** The connection was refused: nothing listens there. */
        REFUSED,

        /** The address's name could not be found (DNS). */
        NO_DNS,

        /** The secure connection (TLS) failed. */
        TLS_FAILED,

        /** Another failure: see [PlexProbe.error]. */
        FAILED,

        /** Not tried: Plex's relay is never used. */
        NOT_USED
    }
}

/** [uri] with no query (where a token could be) and no trailing slash. */
internal fun addressWithoutToken(uri: String): String =
    uri.toHttpUrlOrNull()?.newBuilder()?.query(null)?.build()?.toString()?.trimEnd('/') ?: uri.substringBefore('?')

/**
 * What [e], from a try of an address, means for [PlexProbe]: its outcome, and its error for [PlexProbe.Outcome.FAILED]
 * and [PlexProbe.Outcome.TLS_FAILED]. A reply that came is named by [PlexException.reason], as PlexHttp sorts it. A
 * failure with no reply is named by the first known exception in the whole cause chain, as OkHttp can wrap one in
 * another.
 */
internal fun probeFailure(e: PlexException): Pair<PlexProbe.Outcome, String?> {
    val causes = generateSequence(e.cause) { it.cause }.take(MAX_CAUSES).toList()
    fun <T : Throwable> first(type: Class<T>): Throwable? = causes.firstOrNull { type.isInstance(it) }
    return when (e.reason) {
        PlexException.Reason.UNAUTHORIZED, PlexException.Reason.SERVER_ERROR -> PlexProbe.Outcome.FAILED to "HTTP ${e.code}"
        // A reply that is not a Plex server's (a router's page, say): the reader's failure names it.
        PlexException.Reason.UNEXPECTED_RESPONSE -> PlexProbe.Outcome.FAILED to (e.cause ?: e).javaClass.simpleName
        else -> {
            val tls = first(SSLException::class.java)
            when {
                first(UnknownHostException::class.java) != null -> PlexProbe.Outcome.NO_DNS to null
                first(ConnectException::class.java) != null -> PlexProbe.Outcome.REFUSED to null
                tls != null -> PlexProbe.Outcome.TLS_FAILED to tls.javaClass.simpleName
                // A time-out (SocketTimeoutException is one), or the call's own time limit.
                first(InterruptedIOException::class.java) != null -> PlexProbe.Outcome.NO_ANSWER to null
                else -> PlexProbe.Outcome.FAILED to (causes.lastOrNull() ?: e).javaClass.simpleName
            }
        }
    }
}

/** How far down the cause chain [probeFailure] looks: a chain that loops back on itself must end. */
private const val MAX_CAUSES = 16
