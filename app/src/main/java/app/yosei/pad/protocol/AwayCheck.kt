package app.yosei.pad.protocol

import android.net.Network
import app.yosei.pad.crypto.Curve25519
import app.yosei.pad.crypto.NoiseXXInitiator
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.tailnet.BuiltInTailnetManager
import app.yosei.pad.tailnet.BuiltInTailnetState
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class AwayResult { REACHABLE, NO_ROUTE, VPN_REQUIRED, DIFFERENT_MAC, FAILED, STOPPED }

internal data class AwayRoute(val endpoint: MacEndpoint, val vpnOnly: Boolean) {
    companion object {
        /** Never mistake a reachable LAN address for proof of away access. */
        fun from(mac: PairedMac): AwayRoute? {
            mac.privateVpn?.let { return AwayRoute(it, vpnOnly = true) }
            for (value in listOf(mac.tailscaleHost, mac.tailscaleDns, mac.host)) {
                if (!BuiltInTailnetManager.isTailscaleAddress(value)) continue
                val endpoint = MacEndpoint.parse(value, mac.port.toString()) ?: continue
                return AwayRoute(endpoint, vpnOnly = false)
            }
            return null
        }
    }
}

/** Lightweight discovery, scoped to one saved identity. No pairing, viewer hello or changes to the store. */
internal class AwayCheck(
    private val scope: CoroutineScope,
    private val idle: () -> Boolean,
    private val paired: (String) -> PairedMac?,
    private val tailnet: BuiltInTailnetManager?,
    private val systemVpn: () -> Network?,
    private val timeoutMillis: Long = 9_000
) {
    private class Attempt(val number: Long) {
        val socket = AtomicReference<Socket?>()
        val result = CompletableDeferred<AwayResult>()
        lateinit var job: Job
    }

    private val generation = AtomicLong()
    private var running: Attempt? = null

    suspend fun test(key: String): AwayResult {
        currentCoroutineContext().ensureActive()
        val attempt = synchronized(this) {
            if (key.isBlank() || running != null || !idle()) return AwayResult.STOPPED
            val a = Attempt(generation.incrementAndGet())
            a.job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val result = try {
                    checkActive(a)
                    val mac = paired(key)?.takeIf { it.keyBase64 == key }
                    val route = mac?.let(AwayRoute::from)
                    when {
                        mac == null -> AwayResult.STOPPED
                        route == null -> AwayResult.NO_ROUTE
                        else -> probe(a, mac, route)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    AwayResult.FAILED
                }
                checkActive(a)
                a.result.complete(result)
            }
            a.job.invokeOnCompletion { a.result.complete(AwayResult.STOPPED) }
            running = a
            a
        }
        return try {
            attempt.job.start()
            withTimeoutOrNull(timeoutMillis) { attempt.result.await() } ?: AwayResult.FAILED
        } finally {
            synchronized(this) { if (running === attempt) stop() }
        }
    }

    @Synchronized
    fun stop() {
        val a = running ?: return
        generation.incrementAndGet()
        running = null
        a.result.complete(AwayResult.STOPPED)
        a.job.cancel()
        // Cancellation alone cannot unblock a read. Never close a socket on the UI thread.
        a.socket.getAndSet(null)?.let { socket ->
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { socket.close() } }
        }
    }

    private suspend fun checkActive(a: Attempt) {
        currentCoroutineContext().ensureActive()
        if (generation.get() != a.number || !idle()) throw CancellationException("Away check ended")
    }

    private suspend fun probe(a: Attempt, mac: PairedMac, route: AwayRoute): AwayResult {
        checkActive(a)
        val target = route.endpoint
        val tm = tailnet.takeUnless { route.vpnOnly }
        if (tm?.status?.value?.state == BuiltInTailnetState.STARTING) {
            val ready = withTimeoutOrNull(2_500) { tm.status.first { it.state != BuiltInTailnetState.STARTING } }
            if (ready == null) return AwayResult.FAILED
        }
        checkActive(a)
        if (tm != null && tm.status.value.state == BuiltInTailnetState.RUNNING) {
            val port = tm.openTcpBridgeDetailed(target.host, target.port).localPort
            if (port <= 0) return AwayResult.FAILED
            var attached = false
            try {
                checkActive(a)
                return exchange(a, mac, Socket(), InetSocketAddress("127.0.0.1", port)) { attached = true }
            } finally {
                // Attached bridges drain on EOF. Closing by reused port could disrupt a new session.
                if (!attached) tm.closeTcpBridge(port)
            }
        }

        // Independent Tailscale / system VPN. Both name lookup and socket stay on the same Network.
        val vpn = systemVpn() ?: return AwayResult.VPN_REQUIRED
        val addresses = vpn.getAllByName(target.host).filterNot {
            it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress
        }
        for (addr in addresses.take(2)) {
            checkActive(a)
            if (systemVpn() != vpn) return AwayResult.VPN_REQUIRED
            val result = try {
                exchange(a, mac, vpn.socketFactory.createSocket(), InetSocketAddress(addr, target.port)) {}
            } catch (_: java.io.IOException) {
                continue
            }
            return if (systemVpn() == vpn) result else AwayResult.VPN_REQUIRED
        }
        return AwayResult.FAILED
    }

    private suspend fun exchange(
        a: Attempt, mac: PairedMac, socket: Socket, address: InetSocketAddress, connected: () -> Unit
    ): AwayResult = socket.use {
        a.socket.set(it)
        try {
            checkActive(a)
            it.soTimeout = 3_000
            it.connect(address, 3_000)
            connected()
            checkActive(a)
            val expected = mac.publicKeyBytes
            val noise = NoiseXXInitiator(Curve25519.generatePrivateKey())
            val output = DataOutputStream(it.getOutputStream())
            val input = DataInputStream(it.getInputStream())
            checkActive(a)
            YoseiWire.writeFrame(output, YoseiWire.encodeHandshakeFrame(noise.writeMessage1()))
            val reply = YoseiWire.readFrame(input)
            checkActive(a)
            if (reply.size < 2 || reply[0] != YoseiWire.TAG_HANDSHAKE || reply[1] != YoseiWire.WIRE_VERSION) {
                return AwayResult.FAILED
            }
            val (identity, _) = noise.readMessage2(reply.copyOfRange(2, reply.size))
            // Stop after message two, even for a matching identity.
            if (expected.contentEquals(identity)) AwayResult.REACHABLE else AwayResult.DIFFERENT_MAC
        } finally {
            a.socket.compareAndSet(it, null)
        }
    }
}
