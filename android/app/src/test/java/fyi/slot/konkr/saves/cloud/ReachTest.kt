package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException

class ReachTest {
    private val host = "pc.example.ts.net"
    private val wifi = ReachNetwork(wifi = true)
    private val vpn = ReachNetwork(wifi = true, vpn = true)

    private fun cause(h: String, vararg nets: ReachNetwork, unresolved: Boolean = false) =
        Reach.cause(ReachFacts(h, nets.toList(), unresolved))

    @Test
    fun noNetwork() {
        assertEquals(ReachCause.NO_NETWORK, cause(host))
        assertEquals(ReachCause.NO_NETWORK, cause("example.com", ReachNetwork()))
    }

    @Test
    fun vpnOnlyNetworkIsNoNetwork() =
        assertEquals(ReachCause.NO_NETWORK, cause(host, ReachNetwork(vpn = true), unresolved = true))

    @Test
    fun eachTransportIsANetwork() {
        for (n in listOf(wifi, ReachNetwork(cellular = true), ReachNetwork(ethernet = true))) {
            assertEquals(ReachCause.SERVER_SILENT, cause("example.com", n))
        }
    }

    @Test
    fun tailnetWithoutAVpnIsTailscaleDown() {
        assertEquals(ReachCause.TAILSCALE_DOWN, cause(host, wifi))
        assertEquals(ReachCause.TAILSCALE_DOWN, cause("100.100.1.2", wifi))
    }

    @Test
    fun tailnetWithAVpnIsTheServer() {
        assertEquals(ReachCause.SERVER_SILENT, cause(host, vpn))
        // the VPN is its own network and slot's Wi-Fi is left out of the tunnel
        assertEquals(ReachCause.SERVER_SILENT, cause(host, wifi, ReachNetwork(vpn = true)))
    }

    @Test
    fun otherVpnWithAnUnresolvedNameIsTailscaleDown() =
        assertEquals(ReachCause.TAILSCALE_DOWN, cause(host, vpn, unresolved = true))

    @Test
    fun nonTailnetHostNeverBlamesTailscale() {
        assertEquals(ReachCause.SERVER_SILENT, cause("example.com", wifi, unresolved = true))
        assertEquals(ReachCause.SERVER_SILENT, cause("192.168.1.10", wifi))
    }

    @Test
    fun tailnetAddressRange() {
        for (h in listOf("100.64.0.0", "100.127.255.255", "PC.Example.TS.NET", "pc.example.ts.net.")) {
            assertTrue(h, Reach.isTailnetHost(h))
        }
        for (h in listOf(
            "100.63.255.255", "100.128.0.0", "101.64.0.1", "100.64.0.256", "100.64.0", "100.64.0.0.1",
            "100.64.a.1", "ts.net", "example.ts.net.example.com", "notts.net", "",
        )) {
            assertFalse(h, Reach.isTailnetHost(h))
        }
    }

    @Test
    fun tailscaleIpv6AndMagicDnsShortNames() {
        for (h in listOf("[fd7a:115c:a1e0::1]", "[FD7A:115C:A1E0:ab12::5]", "fd7a:115c:a1e0::1")) {
            assertEquals(h, ReachCause.TAILSCALE_DOWN, cause(h, wifi))
        }
        for (h in listOf("[fd7a:115c:a1e1::1]", "[fd00::1]", "[::1]")) assertEquals(h, ReachCause.SERVER_SILENT, cause(h, wifi))
        assertEquals(ReachCause.TAILSCALE_DOWN, cause("gaming-pc", wifi, unresolved = true))
        // A home network's name that resolves and does not answer is the server, not Tailscale.
        assertEquals(ReachCause.SERVER_SILENT, cause("gaming-pc", wifi))
        assertEquals(ReachCause.SERVER_SILENT, cause("localhost", wifi, unresolved = true))
        assertEquals("[fd7a:115c:a1e0::1]", Reach.hostOf("https://[fd7a:115c:a1e0::1]:8443/"))
        // None of this allows http.
        for (h in listOf("pc.example.ts.net", "gaming-pc", "100.64.0.1", "[fd7a:115c:a1e0::1]")) {
            assertFalse(h, MiniHttp.isLoopbackHost(h))
        }
    }

    @Test
    fun hostOfTheConfiguredAddress() {
        assertEquals("pc.example.ts.net", Reach.hostOf(" https://pc.example.ts.net:8443/dav/ "))
        assertEquals("", Reach.hostOf("not an address"))
        assertEquals("", Reach.hostOf(""))
    }

    @Test
    fun onlyNoAnswerHasACause() {
        val nets = listOf(wifi)
        for (f in listOf(
            DavFailure.Unauthorized(), DavFailure.Forbidden(), DavFailure.ServerError(503),
            DavFailure.Tls("x"), DavFailure.Refused("x"), DavFailure.Protocol(0, "x"),
        )) {
            assertNull(f.toString(), Reach.cause(f, host, nets))
        }
        assertNull(Reach.cause(DavFailure.Unauthorized(), host, emptyList()))
        assertEquals(ReachCause.TAILSCALE_DOWN, Reach.cause(DavFailure.Network("x"), host, nets))
        assertEquals(ReachCause.TAILSCALE_DOWN, Reach.cause(DavFailure.Network("x", unresolved = true), host, listOf(vpn)))
    }

    @Test
    fun words() {
        assertEquals("This device has no network connection.", Reach.sentence(ReachCause.NO_NETWORK))
        assertEquals("Tailscale isn't connected on this device.", Reach.sentence(ReachCause.TAILSCALE_DOWN))
        assertEquals(
            "The server isn't answering. The PC may be off, asleep or restarting.",
            Reach.sentence(ReachCause.SERVER_SILENT),
        )
        assertEquals(ReachNotice("Offline: cloud not checked", "slot syncs when you're connected"), Reach.notice(ReachCause.NO_NETWORK))
        assertEquals(ReachNotice("Tailscale isn't connected", "Trying to start it"), Reach.notice(ReachCause.TAILSCALE_DOWN))
        assertEquals(ReachNotice("The server isn't answering", "slot keeps trying"), Reach.notice(ReachCause.SERVER_SILENT))
    }

    @Test
    fun noticeLinesFit() {
        for (c in ReachCause.values()) {
            val n = Reach.notice(c)
            assertTrue(n.line1, n.line1.length <= Reach.NOTICE_LINE_MAX)
            assertTrue(n.line2, n.line2.length <= Reach.NOTICE_LINE_MAX)
        }
    }

    private fun failureWhenTheTransportThrows(e: Exception): DavFailure.Network {
        val transport = object : HttpTransport {
            override fun execute(request: HttpRequest, limits: HttpLimits): HttpResponse = throw e
        }
        val client = WebDavClient("https://pc.example.ts.net/", "", "", transport)
        return client.options() as DavFailure.Network
    }

    @Test
    fun clientSaysWhenTheNameDidNotResolve() {
        assertTrue(failureWhenTheTransportThrows(UnknownHostException("pc.example.ts.net")).unresolved)
        assertTrue(failureWhenTheTransportThrows(UnresolvedAddressException()).unresolved)
        assertFalse(failureWhenTheTransportThrows(IOException("connection reset")).unresolved)
    }
}
