package dev.embymediadl

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NetworkGuardTest {
    @Test
    fun `normalizes valid http and https urls and rejects malformed inputs`() {
        assertEquals("https://media.example.test:8920/emby", NetworkGuard.normalizeServerUrl("https://media.example.test:8920/emby/"))
        assertEquals("http://127.0.0.1:8096", NetworkGuard.normalizeServerUrl("  http://127.0.0.1:8096/  "))

        for (bad in listOf(
            "",
            "ftp://media.example.test",
            "https://user:pass@media.example.test",
            "https://media.example.test?api_key=123",
            "https://media.example.test#frag",
            "https://media.example.test\nheader",
        )) {
            assertFailsWith<BadServerAddressException>(bad) {
                NetworkGuard.normalizeServerUrl(bad)
            }
        }
    }

    @Test
    fun `enforces https for public addresses while allowing http for loopback and private networks`() {
        val publicIp = arrayOf(InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
        val privateIp = arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        val loopbackIp = arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))

        assertFailsWith<BadServerAddressException> {
            NetworkGuard.resolveAndPin("http://media.example.test", resolver = { publicIp })
        }

        val httpsPublic = NetworkGuard.resolveAndPin("https://media.example.test", resolver = { publicIp })
        assertEquals("93.184.216.34", httpsPublic.pinnedAddress)

        val httpPrivate = NetworkGuard.resolveAndPin("http://nas.local:8096", resolver = { privateIp })
        assertEquals("192.168.1.50", httpPrivate.pinnedAddress)

        val httpLoopback = NetworkGuard.resolveAndPin("http://localhost:8096", resolver = { loopbackIp })
        assertEquals("127.0.0.1", httpLoopback.pinnedAddress)
    }

    @Test
    fun `enforces configured host allowlist`() {
        val loopbackIp = arrayOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        assertFailsWith<HostNotAllowedException> {
            NetworkGuard.resolveAndPin(
                rawUrl = "https://unlisted.example.test",
                allowedHosts = setOf("allowed.example.test"),
                resolver = { loopbackIp },
            )
        }
        val ok = NetworkGuard.resolveAndPin(
            rawUrl = "https://allowed.example.test",
            allowedHosts = setOf("allowed.example.test"),
            resolver = { loopbackIp },
        )
        assertEquals("allowed.example.test", ok.host)
    }
}
