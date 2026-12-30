package app.yosei.pad.protocol

import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.ui.matchesDiscovery
import org.junit.Assert.*
import org.junit.Test

class MacEndpointTest {
    @Test fun formsAcceptNamesIpAndUnambiguousIpv6WithPortSeparate() {
        assertEquals("mac-mini.example:7700", MacEndpoint.parse("  mac-mini.example. ", "7700")?.address)
        assertEquals("retina:1", MacEndpoint.parse("retina", "1")?.address)
        assertEquals("192.0.2.21:65535", MacEndpoint.parse("192.0.2.21", "65535")?.address)
        assertEquals("[2001:db8::2]:7700", MacEndpoint.parse("[2001:db8::2]", "7700")?.address)
        assertEquals("2001:db8::2", MacEndpoint.parse("2001:db8::2", "7700")?.host)
        assertEquals("a:b:c:d:1:2:3:4", MacEndpoint.parse("a:b:c:d:1:2:3:4", "7700")?.host)
    }

    @Test fun invalidFormsAreNeverSilentlyReplacedWithAnEmulatorAddressOrDefaultPort() {
        for (host in listOf("", "  ", ".", "1.2", "..", "10.0.0.256", "01.02.03.04", "1.2.3.4.",
            "-host", "host-", "ho st", "a..b", "user@host", "host:7700", "https://host", "mac.local/path",
            "[2001::", "::ff::1", ":::", ":1", "1:2:3", "a:b:c:d:e:f:1:2::", "host\nother", "x".repeat(64))) {
            assertNull(host, MacEndpoint.parse(host, "7700"))
        }
        for (port in listOf("", "-1", "0", "65536", "999999", "+1", "7 700", "7700.0", "４")) {
            assertNull(port, MacEndpoint.parse("host", port))
        }
    }

    @Test fun explicitVpnRequiresThatExactExistingPairing() {
        assertTrue(acceptsPrivateRoute(null, "new", false))
        assertTrue(acceptsPrivateRoute("A", "A", true))
        assertFalse(acceptsPrivateRoute("A", "B", true))
        assertFalse(acceptsPrivateRoute("A", "A", false))
        assertFalse(acceptsPrivateRoute("", "", true))
    }

    @Test fun matchingUsesIdentityBeforeAnAddressAndNeverJustTheName() {
        val mac = PairedMac("A", "MacBook Pro", "192.0.2.20", 7700, tailscaleHost = "100.64.0.20")
        val peer = DiscoveredMac("1", mac.name, mac.host, mac.port)
        assertTrue(mac.matchesDiscovery(peer))
        assertTrue(mac.matchesDiscovery(peer.copy(host = mac.tailscaleHost)))
        assertFalse(mac.matchesDiscovery(peer.copy(port = 7701)))
        assertFalse(mac.matchesDiscovery(peer.copy(host = "192.0.2.21")))
        assertFalse(mac.matchesDiscovery(peer.copy(hostKeyBase64 = "B")))
        assertTrue(mac.matchesDiscovery(peer.copy(host = "192.0.2.21", hostKeyBase64 = "A")))
    }

    @Test fun diagnosticsDoNotConfuseDiscoveryPortPairingAndPresentation() {
        val seen = ConnectionChecks(7700, true, false, false, false, false, SessionMode.DESKTOP)
        assertTrue(seen.summary(true).contains("已发现设备 · TCP 7700 未连通 · 未检查配对"))
        val open = seen.copy(tcp = true)
        assertTrue(open.summary(true).contains("加密握手未完成"))
        val ready = open.copy(handshake = true)
        assertTrue(ready.summary(true).contains("配对未确认"))
        val paired = ready.copy(authenticated = true)
        assertTrue(paired.summary(true).contains("首帧未确认"))
        assertTrue(paired.copy(presented = true).summary(true).contains("首帧已显示"))
        assertFalse(paired.copy(mode = SessionMode.KEYS_ONLY).summary(true).contains("首帧"))
        assertFalse(paired.copy(mode = SessionMode.CONTROLLER_ONLY).summary(false).contains("Frame"))
    }
}
