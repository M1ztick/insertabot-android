package org.mistykmedia.insertabot.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The address of an InsertaBot server, as a person types it.
 *
 * The app talks to whichever server its user chooses: the default one, or one
 * they run themselves. These rules turn what was typed into one canonical form,
 * so the same server is never stored, compared or connected to two ways.
 */
object ServerUrl {
    /**
     * Trims whitespace and trailing slashes, and assumes https:// when no scheme
     * was typed ("bot.example.com" is how people write addresses).
     */
    fun normalize(input: String): String {
        val raw = input.trim()
        if (raw.isEmpty()) return ""
        // Look for the scheme before trimming slashes: "https://" alone must
        // stay an empty address, not become a host called "https".
        val withScheme = if ("://" in raw) raw else "https://$raw"
        return withScheme.trimEnd('/')
    }

    /**
     * Why [input] can't be used, or null if it can. Only HTTPS is accepted:
     * the sign-in token travels with every request.
     */
    fun problem(input: String): String? {
        val normalized = normalize(input)
        if (normalized.isEmpty()) return "Enter the server's address."
        val url = normalized.toHttpUrlOrNull() ?: return "That isn't a web address."
        if (!url.isHttps) return "The address must start with https://"
        if (url.host.isBlank()) return "That isn't a web address."
        return null
    }

    /** Whether two addresses name the same server (the host is case-insensitive). */
    fun same(a: String, b: String): Boolean {
        val left = normalize(a).toHttpUrlOrNull()
        val right = normalize(b).toHttpUrlOrNull()
        return if (left != null && right != null) left == right else normalize(a) == normalize(b)
    }

    /** What to show a reader: the host, without the scheme. */
    fun display(input: String): String =
        normalize(input).toHttpUrlOrNull()?.let { url ->
            url.host + (if (url.port != 443) ":${url.port}" else "") +
                url.encodedPath.takeIf { it != "/" }.orEmpty()
        } ?: input.trim()
}
