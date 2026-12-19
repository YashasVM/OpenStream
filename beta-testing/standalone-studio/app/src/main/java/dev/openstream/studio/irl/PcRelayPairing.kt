package dev.openstream.studio.irl

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Validated pairing credentials for the Home PC IRL Relay (`beta-testing/pc-relay`).
 * Supports BOTH:
 * - Short URLs: `https://irl.yash0.in/p/<short-code>` (or `irl.yash0.in/p/<code>`)
 * - Full deep links: `openstreamirl://pair?relay=...&session=...&token=...`
 */
data class PcRelayPairing(val relay: String, val session: String, val token: String) {
    val base: String
        get() = "${relay.trimEnd('/')}/api/sessions/$session"

    init {
        val uri = try { URI(relay) } catch (_: Exception) {
            throw IllegalArgumentException("Enter a valid relay URL.")
        }
        val scheme = uri.scheme?.lowercase()
        val host = uri.host?.lowercase().orEmpty()
        require(host.isNotBlank() && uri.userInfo == null && uri.fragment == null &&
            uri.query == null && (uri.path.isNullOrEmpty() || uri.path == "/")) {
            "Relay origin must be a host URL without path, query, or fragment."
        }
        require(scheme == "https" || (scheme == "http" && isPrivateOrTailscaleHost(host))) {
            "Use https:// for public relays, or http:// for Tailscale/LAN Home PC relays."
        }
        require(UUID_REGEX.matches(session)) { "Invalid relay session ID." }
        require(TOKEN_REGEX.matches(token)) { "Invalid relay publish token." }
    }

    override fun toString(): String = "PcRelayPairing(relay=$relay, session=$session, token=[redacted])"

    data class ShortLink(val relay: String, val code: String) {
        val resolveUrl: String get() = "${relay.trimEnd('/')}/api/pair/$code"
    }

    companion object {
        private val UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        private val TOKEN_REGEX = Regex("^(?:[A-Za-z0-9_-]{43}|[0-9a-f]{64})$")
        private val SHORT_PATH_REGEX = Regex("^/p/([a-z0-9]{6,16})/?$")

        /** Validates either a short URL (`https://irl.yash0.in/p/<code>`) or full `openstreamirl://pair?...` link. */
        fun validateInput(text: String): String {
            val trimmed = text.trim()
            if (trimmed.startsWith("openstreamirl://", ignoreCase = true)) {
                parse(trimmed)
                return trimmed
            }
            val short = parseShortLink(trimmed)
            return "${short.relay}/p/${short.code}"
        }

        fun parseShortLink(text: String): ShortLink {
            val trimmed = text.trim()
            val normalized = if (trimmed.contains("://")) trimmed else "https://$trimmed"
            val uri = try { URI(normalized) } catch (_: Exception) {
                throw IllegalArgumentException("Paste your short relay link, e.g. https://irl.yash0.in/p/abc12345")
            }
            val scheme = uri.scheme?.lowercase()
            val host = uri.host?.lowercase().orEmpty()
            require(host.isNotBlank() && uri.userInfo == null && uri.fragment == null) {
                "Paste your short relay link, e.g. https://irl.yash0.in/p/abc12345"
            }
            require(scheme == "https" || (scheme == "http" && isPrivateOrTailscaleHost(host))) {
                "Use https:// for public relays, or http:// for Tailscale/LAN Home PC relays."
            }
            val match = SHORT_PATH_REGEX.matchEntire(uri.rawPath.orEmpty())
                ?: throw IllegalArgumentException("Paste your short relay link, e.g. https://irl.yash0.in/p/abc12345")
            val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
            return ShortLink(relay = "$scheme://$host$portSuffix", code = match.groupValues[1])
        }

        /** Resolves either a full pairing link (no I/O) or a short URL (over HTTPS). */
        fun resolve(text: String): PcRelayPairing {
            val trimmed = text.trim()
            if (trimmed.startsWith("openstreamirl://", ignoreCase = true)) {
                return parse(trimmed)
            }
            val short = parseShortLink(trimmed)
            val connection = URL(short.resolveUrl).openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "GET"
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 10_000
                connection.useCaches = false
                val code = connection.responseCode
                if (code !in 200..299) {
                    if (code == 404 || code == 410) {
                        throw IllegalArgumentException("Relay pairing link expired. Copy the current link from the Home PC.")
                    }
                    throw IOException("Relay short link rejected (HTTP $code)")
                }
                val json = JSONObject(connection.inputStream.use { it.readBytes() }.decodeToString())
                return PcRelayPairing(
                    relay = short.relay,
                    session = json.getString("sessionId"),
                    token = json.getString("publishToken"),
                )
            } finally {
                runCatching { connection.disconnect() }
            }
        }

        fun parse(text: String): PcRelayPairing {
            val trimmed = text.trim()
            val uri = try { URI(trimmed) } catch (_: Exception) {
                throw IllegalArgumentException("Paste your short relay link (https://irl.yash0.in/p/...) or pairing link.")
            }
            require(uri.scheme == "openstreamirl" && uri.host == "pair" && uri.fragment == null) {
                "Paste your short relay link (https://irl.yash0.in/p/...) or pairing link."
            }
            val query = linkedMapOf<String, String>()
            for (part in uri.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }) {
                val pair = part.split('=', limit = 2)
                require(pair.size == 2) { "Malformed pairing link." }
                val key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8.name())
                val value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8.name())
                require(key !in query) { "Duplicate pairing parameter." }
                query[key] = value
            }
            return PcRelayPairing(
                relay = requireNotNull(query["relay"]) { "Pairing link is missing relay URL." },
                session = requireNotNull(query["session"]) { "Pairing link is missing session ID." },
                token = requireNotNull(query["token"]) { "Pairing link is missing publish token." },
            )
        }

        internal fun isPrivateOrTailscaleHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" ||
                host.endsWith(".ts.net") || host.endsWith(".local")
            ) {
                return true
            }
            val octets = host.split('.').mapNotNull { it.toIntOrNull() }
            if (octets.size != 4 || octets.any { it !in 0..255 }) return false
            val (a, b) = octets[0] to octets[1]
            return a == 10 ||
                (a == 100 && b in 64..127) || // Tailscale CGNAT range 100.64.0.0/10
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) ||
                a == 127
        }
    }
}
