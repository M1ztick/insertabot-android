package org.mistykmedia.insertabot.network

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The app's OkHttp clients, all derived from one base so every request shares
 * a single connection pool and dispatcher. Each `OkHttpClient()` built from
 * scratch owns its own of both, and the app used to build one per API class
 * (and another per "Check connection" tap).
 *
 * Neither client follows redirects. The Worker never issues one; the only
 * redirect on this route is Cloudflare Access sending a missing, expired or
 * revoked sign-in to its login page. Followed, that page's `200 OK` is what the
 * caller sees: a JSON parser gets HTML, and a WebSocket upgrade fails as
 * "expected 101 but was 200", which reads as a network fault and is retried
 * instead of being reported as [Credentials.isAuthRejection].
 */
internal object HttpClients {

    /**
     * Keepalive cadence for the agent socket. Without pings an idle socket
     * that a carrier NAT, a VPN or the edge has silently dropped still looks
     * open: sends appear to succeed and the reply simply never comes. OkHttp
     * fails the socket when a pong does not come back within one interval,
     * which hands the drop to the reconnect loop instead of leaving the chat
     * stuck.
     */
    private const val PING_INTERVAL_SECONDS = 25L

    /** For the Worker's HTTP endpoints (`/health`, `/api/conversations`). */
    val api: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    /** For the agent WebSocket: [api] plus keepalive pings. */
    val socket: OkHttpClient by lazy {
        api.newBuilder()
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
