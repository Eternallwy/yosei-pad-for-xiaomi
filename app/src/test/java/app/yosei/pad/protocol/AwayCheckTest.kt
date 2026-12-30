package app.yosei.pad.protocol

import app.yosei.pad.crypto.PairedMac
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AwayCheckTest {
    private val mac = PairedMac("key", "Laptop", "192.0.2.8", 7755)
    private val tail = mac.copy(tailscaleHost = "100.64.0.17", tailscaleDns = "tests.ts.net")

    @Test fun localSavedAddressesCannotProveAwayAccess() {
        assertNull(AwayRoute.from(mac))
        assertNull(AwayRoute.from(mac.copy(host = "host.local")))
        assertNull(AwayRoute.from(mac.copy(tailscaleHost = "192.0.2.3", tailscaleDns = "not.tail")))
        assertNull(AwayRoute.from(tail.copy(port = 0)))
        assertEquals("100.64.0.17:7755", AwayRoute.from(tail)!!.endpoint.address)
        assertEquals("tests.ts.net:7755", AwayRoute.from(tail.copy(tailscaleHost = ""))!!.endpoint.address)
        assertEquals("100.64.0.18:7755", AwayRoute.from(mac.copy(host = "100.64.0.18"))!!.endpoint.address)
    }

    @Test fun privateAddressAlwaysWinsAndNeverFallsBackToAnAutomaticRoute() = runBlocking {
        val address = MacEndpoint.parse("vpn.example", "8833")!!
        val saved = tail.copy(privateVpn = address)
        assertEquals(AwayRoute(address, vpnOnly = true), AwayRoute.from(saved))
        var resolutions = 0
        val checks = AwayCheck(this, { true }, { saved }, null, { resolutions++; null })
        assertEquals(AwayResult.VPN_REQUIRED, checks.test(mac.keyBase64))
        assertEquals(1, resolutions)
        assertEquals(AwayResult.STOPPED, checks.test("not-saved"))
        assertEquals(1, resolutions)
    }

    @Test fun onlyIdlePairedMacMayOpenAnAwayRoute() = runBlocking {
        var idle = false
        val counts = AtomicInteger()
        val checks = AwayCheck(this, { idle }, { counts.incrementAndGet(); mac }, null,
            { error("a local address must not consult the VPN") })
        assertEquals(AwayResult.STOPPED, checks.test(mac.keyBase64))
        idle = true
        assertEquals(AwayResult.STOPPED, checks.test(""))
        assertEquals(0, counts.get())
        assertEquals(AwayResult.NO_ROUTE, checks.test(mac.keyBase64))
        assertEquals(1, counts.get())
    }

    @Test fun backgroundCancelsAndOldWorkerCannotPublishIntoANewCheck() = runBlocking {
        val joined = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val vpnCalls = AtomicInteger()
        val checks = AwayCheck(this, { true }, {
            if (it == mac.keyBase64) {
                joined.countDown()
                resume.await(2, TimeUnit.SECONDS)
                tail
            } else mac.copy(keyBase64 = it)
        }, null, { vpnCalls.incrementAndGet(); null })
        val first = async(start = CoroutineStart.UNDISPATCHED) { checks.test(mac.keyBase64) }
        try {
            assertTrue(joined.await(2, TimeUnit.SECONDS))
            assertEquals(AwayResult.STOPPED, checks.test("second"))
            checks.stop()
            assertEquals(AwayResult.NO_ROUTE, checks.test("second"))
            assertEquals(AwayResult.STOPPED, first.await())
        } finally {
            resume.countDown()
        }
        assertEquals(0, vpnCalls.get())
    }
}
