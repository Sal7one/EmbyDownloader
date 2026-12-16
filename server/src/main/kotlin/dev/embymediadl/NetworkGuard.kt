package dev.embymediadl

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class BadServerAddressException(message: String) : Exception(message)
class HostNotAllowedException(message: String) : Exception(message)

/** Normalized Emby server origin paired with the IP address pinned at connect time. */
data class PinnedServer(
    val baseUrl: String,
    val host: String,
    val pinnedAddress: String,
) {
    fun inetAddress(): InetAddress = InetAddress.getByName(pinnedAddress)
}

object NetworkGuard {
    /**
     * Validates [rawUrl], checks [allowedHosts], resolves DNS once, and enforces HTTPS for
     * public addresses (plain HTTP is allowed only for loopback or RFC 1918 private hosts
     * unless [allowInsecurePublicHttp] is enabled).
     */
    fun resolveAndPin(
        rawUrl: String,
        allowedHosts: Set<String> = emptySet(),
        allowInsecurePublicHttp: Boolean = false,
        resolver: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): PinnedServer {
        val base = normalizeServerUrl(rawUrl)
        val uri = URI(base)
        val host = uri.host.lowercase()

        if (allowedHosts.isNotEmpty() && host !in allowedHosts) {
            throw HostNotAllowedException("This Emby host is not allowed by configuration")
        }

        val resolved = try {
            resolver(host).toList()
        } catch (_: Exception) {
            throw BadServerAddressException("Could not resolve Emby server host")
        }
        if (resolved.isEmpty()) {
            throw BadServerAddressException("Could not resolve Emby server host")
        }

        // Prefer IPv4 to avoid flaky dual-stack stalls during multi-gigabyte media transfers.
        val address = resolved.firstOrNull { it is Inet4Address } ?: resolved.first()
        val isLocalOrPrivate = address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress
        if (uri.scheme == "http" && !isLocalOrPrivate && !allowInsecurePublicHttp) {
            throw BadServerAddressException("Public Emby servers require HTTPS")
        }

        return PinnedServer(
            baseUrl = base,
            host = host,
            pinnedAddress = address.hostAddress,
        )
    }

    fun normalizeServerUrl(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) throw BadServerAddressException("Server address is empty")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) {
            throw BadServerAddressException("Server address contains control characters")
        }
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            throw BadServerAddressException("Server address is not a valid URL")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            throw BadServerAddressException("Server address must use http or https")
        }
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: throw BadServerAddressException("Server address has no host")
        if (uri.userInfo != null) throw BadServerAddressException("Server address must not embed credentials")
        if (uri.rawQuery != null) throw BadServerAddressException("Server address must not carry a query")
        if (uri.rawFragment != null) throw BadServerAddressException("Server address must not carry a fragment")

        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = uri.rawPath.orEmpty().trimEnd('/')
        return "$scheme://$host$port$path"
    }

    /**
     * Builds an OkHttp client locked to [server]'s pinned IP: no DNS re-resolution, no proxy,
     * no redirect (prevents leaking X-Emby-Token), and HTTP/1.1 for resilient range streaming.
     */
    fun pinnedClient(
        server: PinnedServer,
        connectTimeoutSeconds: Long = 15,
        readTimeoutSeconds: Long = 60,
        callTimeoutSeconds: Long = 0,
    ): OkHttpClient {
        val expectedHost = server.host.lowercase()
        val pinned = server.inetAddress()
        val builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(8, 20, TimeUnit.SECONDS))
            .dns(Dns { hostname ->
                if (hostname.lowercase() == expectedHost) listOf(pinned)
                else throw UnknownHostException("Refused unpinned host: $hostname")
            })
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
        if (callTimeoutSeconds > 0) {
            builder.callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        }
        return builder.build()
    }
}
