package app.yosei.pad.tailnet

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Base64
import android.util.Log
import app.yosei.pad.crypto.Curve25519
import app.yosei.pad.crypto.NoiseXXInitiator
import app.yosei.pad.protocol.YoseiWire
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class BuiltInTailnetState {
    OFF,
    STARTING,
    NEEDS_SIGN_IN,
    NEEDS_APPROVAL,
    RUNNING,
    FAILED
}

data class TailnetPeer(
    val id: String,
    val hostName: String,
    val dnsName: String,
    val tailscaleIps: List<String>,
    val os: String,
    val online: Boolean,
    val active: Boolean,
    val relay: String,
    val curAddr: String
) {
    val primaryIp: String?
        get() = tailscaleIps.firstOrNull { it.isNotBlank() }

    val isMac: Boolean
        get() = os.equals("macOS", ignoreCase = true) || os.equals("darwin", ignoreCase = true)
}

data class BuiltInTailnetStatus(
    val state: BuiltInTailnetState = BuiltInTailnetState.OFF,
    val authUrl: String = "",
    val selfIp: String = "",
    val selfDns: String = "",
    val tailnetName: String = "",
    val error: String = "",
    val lastBridgeError: String = "",
    val peers: List<TailnetPeer> = emptyList(),
    val nativeAvailable: Boolean = TsnetNative.isAvailable,
    val systemTailscaleIp: String = ""
)

data class TcpBridgeResult(
    val localPort: Int,
    val error: String = ""
)

enum class TailnetYoseiProbeState {
    UNKNOWN,
    PROBING,
    AVAILABLE,
    UNAVAILABLE
}

data class TailnetPeerProbe(
    val ip: String,
    val state: TailnetYoseiProbeState,
    val hostKeyBase64: String = "",
    val hostName: String = "",
    val checkedAtMs: Long = 0L
)

/**
 * Manages Yosei Pad's embedded install-free Tailscale node (Go tsnet), matching macOS/iOS
 * Yosei's BuiltInTailnet (TailscaleKit.framework).
 *
 * - Runs completely in user-space (zero VpnService / no external Tailscale app needed).
 * - Persists WireGuard node keys & login state in app-private storage (filesDir/BuiltInTailnet).
 * - Bridges TCP 7700 and UDP 7703 via high-speed localhost loopback relays to tsnet.Server.Dial.
 * - Automatically discovers online macOS peers in the user's Tailnet.
 */
class BuiltInTailnetManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val prefs = context.getSharedPreferences("yosei_builtin_tailnet", Context.MODE_PRIVATE)
    private val stateDir: File = File(context.filesDir, "BuiltInTailnet")

    private val _status = MutableStateFlow(
        BuiltInTailnetStatus(
            nativeAvailable = TsnetNative.isAvailable,
            systemTailscaleIp = detectSystemTailscaleIp()
        )
    )
    val status: StateFlow<BuiltInTailnetStatus> = _status.asStateFlow()

    private val _peerProbes = MutableStateFlow<Map<String, TailnetPeerProbe>>(emptyMap())
    val peerProbes: StateFlow<Map<String, TailnetPeerProbe>> = _peerProbes.asStateFlow()

    private val probeJobs = ConcurrentHashMap<String, Job>()
    private val probingSuppressed = AtomicBoolean(false)

    private val lifecycleGen = AtomicLong(0L)
    private val engineToken = Any()
    private var startJob: Job? = null
    private var pollJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    val isEnabledPref: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)

    private val hostname: String
        get() {
            val raw = Build.MODEL?.takeIf { it.isNotBlank() && !it.startsWith("sdk_gphone") }
                ?: "yosei-pad"
            return "yosei-$raw"
        }

    fun autoStartIfEnabled() {
        refreshSystemTailscaleOnly()
        if (isEnabledPref && TsnetNative.isAvailable) {
            start(triggerInteractiveSignIn = false)
        }
    }

    fun start(triggerInteractiveSignIn: Boolean = true) {
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        if (!TsnetNative.isAvailable) {
            _status.value = _status.value.copy(
                state = BuiltInTailnetState.FAILED,
                error = "Built-in Tailscale native engine unavailable on this ABI",
                nativeAvailable = false,
                systemTailscaleIp = detectSystemTailscaleIp()
            )
            return
        }

        _status.value = _status.value.copy(
            state = BuiltInTailnetState.STARTING,
            error = "",
            systemTailscaleIp = detectSystemTailscaleIp()
        )

        val myGen = lifecycleGen.incrementAndGet()
        startJob?.cancel()
        startJob = scope.launch(Dispatchers.IO) {
            try {
                registerNetworkCallback()
                pushAndroidInterfacesToGo()
                stateDir.mkdirs()
                val rc = synchronized(engineLock) {
                    if (!isActive || lifecycleGen.get() != myGen) return@launch
                    engineOwner = engineToken
                    TsnetNative.nativeStart(stateDir.absolutePath, hostname)
                }
                Log.i(TAG, "TsnetNative.nativeStart(dir=${stateDir.absolutePath}, host=$hostname) -> $rc")
                if (!isActive || lifecycleGen.get() != myGen) return@launch
                if (rc != 0) {
                    pollOnce()
                    return@launch
                }
                startPolling(myGen)
                if (triggerInteractiveSignIn) {
                    // Wait for tsnet LocalClient initialization with bounded retry instead of one-shot delay
                    for (attempt in 0 until 15) {
                        if (!isActive || lifecycleGen.get() != myGen) return@launch
                        delay(400L)
                        if (!isActive || lifecycleGen.get() != myGen) return@launch
                        val signInRc = TsnetNative.nativeSignIn()
                        if (signInRc == 0) {
                            pollOnce()
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start built-in Tailnet", e)
                if (lifecycleGen.get() == myGen) {
                    _status.value = _status.value.copy(
                        state = BuiltInTailnetState.FAILED,
                        error = e.message ?: "Failed to start"
                    )
                }
            }
        }
    }

    fun requestSignIn() {
        if (!TsnetNative.isAvailable) return
        if (_status.value.state == BuiltInTailnetState.OFF || _status.value.state == BuiltInTailnetState.FAILED) {
            start(triggerInteractiveSignIn = true)
            return
        }
        scope.launch(Dispatchers.IO) {
            TsnetNative.nativeSignIn()
            pollOnce()
        }
    }

    fun signOut() {
        lifecycleGen.incrementAndGet()
        prefs.edit().putBoolean(KEY_ENABLED, false).apply()
        startJob?.cancel()
        startJob = null
        pollJob?.cancel()
        pollJob = null
        cancelAllPeerProbes()
        _peerProbes.value = emptyMap()
        unregisterNetworkCallback()
        scope.launch(Dispatchers.IO) {
            if (TsnetNative.isAvailable) {
                try {
                    TsnetNative.nativeSignOut()
                } catch (e: Exception) {
                    Log.w(TAG, "SignOut warning: ${e.message}")
                }
            }
            _status.value = BuiltInTailnetStatus(
                state = BuiltInTailnetState.OFF,
                nativeAvailable = TsnetNative.isAvailable,
                systemTailscaleIp = detectSystemTailscaleIp()
            )
        }
    }

    fun stop(after: Job? = null) {
        val myGen = lifecycleGen.incrementAndGet()
        startJob?.cancel()
        startJob = null
        pollJob?.cancel()
        pollJob = null
        cancelAllPeerProbes()
        unregisterNetworkCallback()
        _status.value = _status.value.copy(state = BuiltInTailnetState.OFF, authUrl = "")
        if (TsnetNative.isAvailable) {
            // Activity teardown can cancel lifecycleScope. Let the last writer
            // finish before stopping the process-wide engine on an IO thread.
            CoroutineScope(Dispatchers.IO).launch {
                if (after != null) withTimeoutOrNull(1_500L) { after.join() }
                synchronized(engineLock) {
                    if (engineOwner !== engineToken || lifecycleGen.get() != myGen) return@launch
                    engineOwner = null
                    try {
                        TsnetNative.nativeStop()
                    } catch (e: Exception) {
                        Log.w(TAG, "Stopping tsnet failed", e)
                    }
                }
            }
        }
    }

    /**
     * Opens a local 127.0.0.1 TCP bridge forwarding through embedded tsnet to remoteTailnetHost:port.
     * Pre-dials the remote Tailscale endpoint before returning so connection-refused and timeout errors
     * are surfaced immediately instead of turning into an opaque EOFException during handshake.
     */
    fun openTcpBridgeDetailed(remoteTailnetHost: String, port: Int): TcpBridgeResult {
        if (!TsnetNative.isAvailable) {
            return TcpBridgeResult(-1, "Built-in Tailscale native engine unavailable")
        }
        if (_status.value.state != BuiltInTailnetState.RUNNING) {
            return TcpBridgeResult(-1, "Built-in Tailscale is not running (${_status.value.state})")
        }
        val target = formatHostPort(remoteTailnetHost, port)
        val localPort = TsnetNative.nativeOpenTcpBridge(target)
        if (localPort > 0) {
            Log.i(TAG, "Opened tsnet TCP bridge 127.0.0.1:$localPort -> $target")
            return TcpBridgeResult(localPort)
        }
        val bridgeErr = try {
            val raw = TsnetNative.nativeGetStatusJson()
            parseStatusJson(raw, detectSystemTailscaleIp()).lastBridgeError
        } catch (_: Exception) {
            ""
        }
        Log.w(TAG, "Failed to open tsnet TCP bridge -> $target: ${bridgeErr.ifBlank { "unknown error" }}")
        return TcpBridgeResult(-1, bridgeErr)
    }

    fun openTcpBridge(remoteTailnetHost: String, port: Int): Int =
        openTcpBridgeDetailed(remoteTailnetHost, port).localPort

    fun closeTcpBridge(localPort: Int) {
        if (localPort > 0 && TsnetNative.isAvailable) {
            TsnetNative.nativeCloseTcpBridge(localPort)
        }
    }

    /**
     * Opens a local 127.0.0.1 UDP bridge forwarding encrypted Yosei datagrams through embedded tsnet
     * to remoteTailnetHost:udpPort (typically 7703).
     */
    fun openUdpBridge(remoteTailnetHost: String, udpPort: Int): Int {
        if (!TsnetNative.isAvailable || _status.value.state != BuiltInTailnetState.RUNNING) return -1
        val target = formatHostPort(remoteTailnetHost, udpPort)
        val localPort = TsnetNative.nativeOpenUdpBridge(target)
        Log.i(TAG, "Opened tsnet UDP bridge 127.0.0.1:$localPort -> $target")
        return localPort
    }

    fun closeUdpBridge(localPort: Int) {
        if (localPort > 0 && TsnetNative.isAvailable) {
            TsnetNative.nativeCloseUdpBridge(localPort)
        }
    }

    fun setProbingSuppressed(suppressed: Boolean) {
        val prev = probingSuppressed.getAndSet(suppressed)
        if (prev && !suppressed && _status.value.state == BuiltInTailnetState.RUNNING) {
            schedulePeerProbes(_status.value.peers, force = false)
        }
    }

    fun refreshNow(forceProbe: Boolean = false) {
        scope.launch(Dispatchers.IO) {
            if (TsnetNative.isAvailable && _status.value.state != BuiltInTailnetState.OFF) {
                pushAndroidInterfacesToGo()
                pollOnce(forceProbe = forceProbe)
            } else {
                refreshSystemTailscaleOnly()
            }
        }
    }

    private fun cancelAllPeerProbes() {
        for ((_, job) in probeJobs) {
            job.cancel()
        }
        probeJobs.clear()
    }

    /**
     * Probes online Tailnet macOS peers using a lightweight Yosei Noise XX msg1 -> msg2 handshake check.
     * Closes immediately upon validating msg2 without sending msg3 so Mac Yosei never shows a pairing sheet.
     * Only peers that genuinely respond to Yosei protocol on port 7700 are surfaced on the Home screen.
     */
    private fun schedulePeerProbes(peers: List<TailnetPeer>, force: Boolean) {
        val currentState = _status.value.state
        if (currentState != BuiltInTailnetState.RUNNING) return
        if (probingSuppressed.get() && !force) return

        val onlineMacIps = peers
            .filter { it.isMac && it.online && !it.primaryIp.isNullOrBlank() }
            .mapNotNull { it.primaryIp }
            .toSet()

        // Drop probe entries for peers that went offline or disappeared from the tailnet
        val existing = _peerProbes.value
        val pruned = existing.filterKeys { it in onlineMacIps }
        if (pruned.size != existing.size) {
            _peerProbes.value = pruned
        }
        for ((ip, job) in probeJobs.entries) {
            if (ip !in onlineMacIps) {
                job.cancel()
                probeJobs.remove(ip, job)
            }
        }

        val now = System.currentTimeMillis()
        val myGen = lifecycleGen.get()
        for (ip in onlineMacIps) {
            val prev = _peerProbes.value[ip]
            if (!force && prev != null) {
                val ttl = when (prev.state) {
                    TailnetYoseiProbeState.AVAILABLE -> PROBE_TTL_AVAILABLE_MS
                    TailnetYoseiProbeState.UNAVAILABLE -> PROBE_TTL_UNAVAILABLE_MS
                    TailnetYoseiProbeState.PROBING -> PROBE_TTL_UNAVAILABLE_MS
                    TailnetYoseiProbeState.UNKNOWN -> 0L
                }
                if (now - prev.checkedAtMs < ttl) continue
            }
            if (probeJobs[ip]?.isActive == true) {
                if (!force) continue
                probeJobs.remove(ip)?.cancel()
            }

            if (prev == null || prev.state == TailnetYoseiProbeState.UNKNOWN) {
                updatePeerProbe(TailnetPeerProbe(ip = ip, state = TailnetYoseiProbeState.PROBING, checkedAtMs = now))
            }

            val job = scope.launch(Dispatchers.IO) {
                try {
                    val result = probeSinglePeerYoseiService(ip)
                    if (isActive && lifecycleGen.get() == myGen) {
                        updatePeerProbe(result)
                    }
                } finally {
                    probeJobs.remove(ip)
                }
            }
            probeJobs[ip] = job
        }
    }

    private fun updatePeerProbe(probe: TailnetPeerProbe) {
        val updated = LinkedHashMap(_peerProbes.value)
        updated[probe.ip] = probe
        _peerProbes.value = updated
    }

    private fun probeSinglePeerYoseiService(ip: String): TailnetPeerProbe {
        val checkedAt = System.currentTimeMillis()
        var bridgePort = -1
        var sock: Socket? = null
        return try {
            val bridge = openTcpBridgeDetailed(ip, YoseiWire.DEFAULT_PORT)
            if (bridge.localPort <= 0) {
                Log.d(TAG, "Yosei probe $ip:7700 unavailable (${bridge.error})")
                return TailnetPeerProbe(ip = ip, state = TailnetYoseiProbeState.UNAVAILABLE, checkedAtMs = checkedAt)
            }
            bridgePort = bridge.localPort
            val s = Socket().apply {
                tcpNoDelay = true
                soTimeout = 3000
                connect(InetSocketAddress("127.0.0.1", bridgePort), 3000)
            }
            sock = s
            val input = DataInputStream(BufferedInputStream(s.getInputStream(), 4096))
            val output = DataOutputStream(BufferedOutputStream(s.getOutputStream(), 1024))

            // Use an ephemeral Curve25519 keypair and stop right after msg2 (never send msg3)
            val noise = NoiseXXInitiator(Curve25519.generatePrivateKey())
            val msg1 = noise.writeMessage1()
            YoseiWire.writeFrame(output, YoseiWire.encodeHandshakeFrame(msg1))

            val resp2 = YoseiWire.readFrame(input)
            if (resp2.size < 2 || resp2[0] != YoseiWire.TAG_HANDSHAKE || resp2[1] != YoseiWire.WIRE_VERSION) {
                Log.d(TAG, "Yosei probe $ip:7700 non-Yosei response (${resp2.size}B)")
                return TailnetPeerProbe(ip = ip, state = TailnetYoseiProbeState.UNAVAILABLE, checkedAtMs = checkedAt)
            }
            val (hostStaticKey, hostPayloadBytes) = noise.readMessage2(resp2.copyOfRange(2, resp2.size))
            val hostKeyB64 = Base64.encodeToString(hostStaticKey, Base64.NO_WRAP)
            val macName = try {
                JSONObject(String(hostPayloadBytes, Charsets.UTF_8)).optString("name", "")
            } catch (_: Exception) {
                ""
            }
            Log.i(TAG, "Yosei probe $ip:7700 AVAILABLE (mac='$macName')")
            TailnetPeerProbe(
                ip = ip,
                state = TailnetYoseiProbeState.AVAILABLE,
                hostKeyBase64 = hostKeyB64,
                hostName = macName,
                checkedAtMs = System.currentTimeMillis()
            )
        } catch (e: Exception) {
            Log.d(TAG, "Yosei probe $ip:7700 failed: ${e.javaClass.simpleName}: ${e.message}")
            TailnetPeerProbe(
                ip = ip,
                state = TailnetYoseiProbeState.UNAVAILABLE,
                checkedAtMs = System.currentTimeMillis()
            )
        } finally {
            try { sock?.close() } catch (_: Exception) {}
            // An attached bridge drains on EOF and unregisters itself. Its
            // listening port can already have been reused for a new session.
            if (sock == null && bridgePort > 0) closeTcpBridge(bridgePort)
        }
    }

    /**
     * Reads Android active network interfaces from ConnectivityManager and pushes them to
     * Go netmon.RegisterInterfaceGetter so tsnet works cleanly on Android API 30+ where
     * SELinux denies raw netlink RTM_GETLINK to unprivileged apps.
     */
    private fun pushAndroidInterfacesToGo() {
        if (!TsnetNative.isAvailable) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val arr = JSONArray()
            var defaultIf = ""
            var defaultGw = ""
            var nextIdx = 1

            val activeNet = cm?.activeNetwork
            val allNets = cm?.allNetworks?.toList().orEmpty()
            val orderedNets = buildList {
                if (activeNet != null) add(activeNet)
                allNets.forEach { if (it != activeNet) add(it) }
            }
            // Prefer a physical (non-VPN) internet-capable network for defaultIf/defaultGw so tsnet
            // still gets the LAN/Wi-Fi gateway when an unrelated Android VPN (e.g. tun0) is active.
            val preferredDefaultNet = orderedNets.firstOrNull { net ->
                val caps = cm?.getNetworkCapabilities(net)
                caps != null &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } ?: activeNet
            val seenNames = HashSet<String>()

            for (net in orderedNets) {
                val lp = cm?.getLinkProperties(net) ?: continue
                val ifName = lp.interfaceName ?: continue
                if (!seenNames.add(ifName)) continue

                val addrsArr = JSONArray()
                for (la in lp.linkAddresses) {
                    val hostAddr = la.address?.hostAddress ?: continue
                    val cleanIp = hostAddr.substringBefore("%")
                    addrsArr.put("$cleanIp/${la.prefixLength}")
                }
                if (net == preferredDefaultNet) {
                    defaultIf = ifName
                    for (route in lp.routes) {
                        if (route.isDefaultRoute && route.gateway != null) {
                            val gw = route.gateway?.hostAddress?.substringBefore("%") ?: ""
                            if (gw.isNotBlank() && !gw.contains(":")) {
                                defaultGw = gw
                                break
                            }
                        }
                    }
                }
                arr.put(
                    JSONObject().apply {
                        put("name", ifName)
                        put("index", nextIdx++)
                        put("mtu", if (lp.mtu > 0) lp.mtu else 1500)
                        put("loopback", false)
                        put("up", true)
                        put("addrs", addrsArr)
                    }
                )
            }

            // Always include loopback interface
            arr.put(
                JSONObject().apply {
                    put("name", "lo")
                    put("index", nextIdx)
                    put("mtu", 65536)
                    put("loopback", true)
                    put("up", true)
                    put("addrs", JSONArray().apply {
                        put("127.0.0.1/8")
                        put("::1/128")
                    })
                }
            )

            TsnetNative.nativeSetInterfaces(arr.toString(), defaultIf, defaultGw)
            Log.i(TAG, "Pushed ${arr.length()} Android interfaces to tsnet (defaultIf=$defaultIf, gw=$defaultGw)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to push Android interfaces: ${e.message}")
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    scope.launch(Dispatchers.IO) { pushAndroidInterfacesToGo() }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    scope.launch(Dispatchers.IO) { pushAndroidInterfacesToGo() }
                }

                override fun onLost(network: Network) {
                    scope.launch(Dispatchers.IO) { pushAndroidInterfacesToGo() }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun refreshSystemTailscaleOnly() {
        _status.value = _status.value.copy(systemTailscaleIp = detectSystemTailscaleIp())
    }

    private fun startPolling(gen: Long) {
        pollJob?.cancel()
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive && lifecycleGen.get() == gen) {
                pollOnce()
                val intervalMs = when (_status.value.state) {
                    BuiltInTailnetState.STARTING, BuiltInTailnetState.NEEDS_SIGN_IN, BuiltInTailnetState.NEEDS_APPROVAL -> 1200L
                    BuiltInTailnetState.RUNNING -> 5000L
                    else -> 3000L
                }
                delay(intervalMs)
            }
        }
    }

    private fun pollOnce(forceProbe: Boolean = false) {
        if (!TsnetNative.isAvailable) return
        try {
            val raw = TsnetNative.nativeGetStatusJson()
            val parsed = parseStatusJson(raw, detectSystemTailscaleIp())
            _status.value = parsed
            if (parsed.state == BuiltInTailnetState.RUNNING) {
                schedulePeerProbes(parsed.peers, force = forceProbe)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Poll status failed: ${e.message}")
        }
    }

    companion object {
        private val engineLock = Any()
        private var engineOwner: Any? = null
        private const val TAG = "BuiltInTailnet"
        private const val KEY_ENABLED = "builtin_tailnet_enabled"
        private const val PROBE_TTL_AVAILABLE_MS = 90_000L
        private const val PROBE_TTL_UNAVAILABLE_MS = 45_000L

        fun isTailscaleAddress(host: String): Boolean {
            val h = host.trim().lowercase()
            if (h.endsWith(".ts.net")) return true
            val parts = h.split(".")
            if (parts.size == 4) {
                val a = parts[0].toIntOrNull() ?: return false
                val b = parts[1].toIntOrNull() ?: return false
                // CGNAT 100.64.0.0/10 used exclusively by Tailscale
                if (a == 100 && b in 64..127) return true
            }
            return false
        }

        fun formatHostPort(host: String, port: Int): String =
            if (host.contains(":") && !host.startsWith("[")) "[$host]:$port" else "$host:$port"

        fun detectSystemTailscaleIp(): String {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address) {
                            val ip = addr.hostAddress ?: continue
                            if (isTailscaleAddress(ip)) return ip
                        }
                    }
                }
                ""
            } catch (_: Exception) {
                ""
            }
        }

        fun parseStatusJson(raw: String, systemIp: String = ""): BuiltInTailnetStatus {
            val o = JSONObject(raw)
            val state = when (o.optString("state", "off")) {
                "starting" -> BuiltInTailnetState.STARTING
                "needsSignIn" -> BuiltInTailnetState.NEEDS_SIGN_IN
                "needsApproval" -> BuiltInTailnetState.NEEDS_APPROVAL
                "running" -> BuiltInTailnetState.RUNNING
                "failed" -> BuiltInTailnetState.FAILED
                else -> BuiltInTailnetState.OFF
            }
            val peersArr = o.optJSONArray("peers")
            val peers = buildList {
                if (peersArr != null) {
                    for (i in 0 until peersArr.length()) {
                        val p = peersArr.optJSONObject(i) ?: continue
                        val ipsArr = p.optJSONArray("tailscaleIPs")
                        val ips = buildList {
                            if (ipsArr != null) {
                                for (j in 0 until ipsArr.length()) {
                                    val ip = ipsArr.optString(j, "")
                                    if (ip.isNotBlank()) add(ip)
                                }
                            }
                        }
                        add(
                            TailnetPeer(
                                id = p.optString("id", "$i"),
                                hostName = p.optString("hostName", "Device"),
                                dnsName = p.optString("dnsName", ""),
                                tailscaleIps = ips,
                                os = p.optString("os", ""),
                                online = p.optBoolean("online", false),
                                active = p.optBoolean("active", false),
                                relay = p.optString("relay", ""),
                                curAddr = p.optString("curAddr", "")
                            )
                        )
                    }
                }
            }
            return BuiltInTailnetStatus(
                state = state,
                authUrl = o.optString("authURL", ""),
                selfIp = o.optString("selfIP", ""),
                selfDns = o.optString("selfDNS", ""),
                tailnetName = o.optString("tailnetName", ""),
                error = o.optString("error", ""),
                lastBridgeError = o.optString("lastBridgeError", ""),
                peers = peers,
                nativeAvailable = TsnetNative.isAvailable,
                systemTailscaleIp = systemIp
            )
        }

        fun formatBridgeFailureMessage(host: String, port: Int, rawError: String): String {
            val lower = rawError.lowercase()
            return when {
                lower.contains("connection refused") ->
                    "Tailscale 已连通 $host，但端口 $port 被拒绝：目标节点未运行 Yosei 或未开放 $port 端口（请在 Mac 端 Yosei 登录内置 Tailscale 或安装系统 Tailscale）"
                lower.contains("deadline exceeded") || lower.contains("i/o timeout") || lower.contains("timed out") ->
                    "通过内置 Tailscale 连接 $host:$port 超时：请确认目标 Mac 在 Tailscale 中在线且允许入站连接"
                lower.contains("no route") || lower.contains("unreachable") ->
                    "内置 Tailscale 无法路由至 $host:$port（$rawError）"
                rawError.isNotBlank() ->
                    "内置 Tailscale 连接 $host:$port 失败：$rawError"
                else ->
                    "内置 Tailscale 无法连接到 $host:$port"
            }
        }
    }
}
