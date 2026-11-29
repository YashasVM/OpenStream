package dev.openstream.app.stream

import android.net.Uri
import dev.openstream.app.discovery.DiscoveredObsDevice
import java.net.URLEncoder

data class ConnectionTarget(
    val name: String,
    val host: String,
    val port: Int,
    val latencyMs: Int,
    val bitrateMbps: Int? = null,
    val passphrase: String? = null,
    val pbkeylen: Int = 32,
) {
    fun toSrtCallerUrl(): String {
        val base = "srt://${bracketForUrl(host)}:$port?mode=caller&latency=$latencyMs"
        val secret = passphrase?.takeIf { it.isNotEmpty() } ?: return base
        val bytes = secret.toByteArray(Charsets.UTF_8)
        require(bytes.size in 10..79 && '\u0000' !in secret) {
            "SRT passphrase must be 10-79 UTF-8 bytes without NUL"
        }
        require(pbkeylen in setOf(16, 24, 32)) { "SRT pbkeylen must be 16, 24, or 32" }
        val encoded = URLEncoder.encode(secret, "UTF-8").replace("+", "%20")
        return "$base&passphrase=$encoded&pbkeylen=$pbkeylen"
    }

    override fun toString(): String =
        "ConnectionTarget(name=$name, host=$host, port=$port, latencyMs=$latencyMs, bitrateMbps=$bitrateMbps, encrypted=${!passphrase.isNullOrEmpty()})"

    companion object {
        const val DEFAULT_NAME = "OpenStream Camera"
        const val DEFAULT_HOST = "192.168.1.2"
        const val DEFAULT_PORT = 9100
        const val DEFAULT_LATENCY_MS = 120

        /** Brackets a bare IPv6 literal so it is safe to embed in a URL authority. */
        internal fun bracketForUrl(host: String): String {
            return if (':' in host && !(host.startsWith("[") && host.endsWith("]"))) {
                "[$host]"
            } else {
                host
            }
        }

        fun fromDiscoveredDevice(device: DiscoveredObsDevice): ConnectionTarget {
            return ConnectionTarget(
                name = device.displayLabel,
                host = device.host,
                port = device.port,
                latencyMs = device.latencyMs,
                bitrateMbps = device.bitrateMbps,
            )
        }

        fun fromPairingUri(uri: Uri): ConnectionTarget? {
            if (uri.scheme != "shin" || uri.host != "connect") return null
            val host = uri.getQueryParameter("host")?.trim().orEmpty()
            if (host.isBlank()) return null
            val port = uri.getQueryParameter("port")?.toIntOrNull()?.coerceIn(1, 65535) ?: DEFAULT_PORT
            val latencyMs = uri.getQueryParameter("latency")?.toIntOrNull()?.coerceIn(80, 200) ?: DEFAULT_LATENCY_MS
            val bitrateMbps = uri.getQueryParameter("bitrateMbps")?.toIntOrNull()
                ?.coerceIn(StreamConfig.MIN_BITRATE_MBPS, StreamConfig.MAX_BITRATE_MBPS)
            val name = uri.getQueryParameter("name")?.ifBlank { DEFAULT_NAME } ?: DEFAULT_NAME
            return ConnectionTarget(
                name = name,
                host = host,
                port = port,
                latencyMs = latencyMs,
                bitrateMbps = bitrateMbps,
            )
        }
    }
}
