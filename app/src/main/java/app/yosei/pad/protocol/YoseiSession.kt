package app.yosei.pad.protocol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.util.Log
import app.yosei.pad.crypto.CPace255Viewer
import app.yosei.pad.crypto.Curve25519
import app.yosei.pad.crypto.MacUnlockStore
import app.yosei.pad.crypto.NoiseCipher
import app.yosei.pad.crypto.NoiseSplitResult
import app.yosei.pad.crypto.NoiseXXInitiator
import app.yosei.pad.crypto.PairingStore
import app.yosei.pad.input.GamepadSnapshot
import app.yosei.pad.tailnet.BuiltInTailnetManager
import app.yosei.pad.tailnet.BuiltInTailnetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ConnectionProgress(
    val hostName: String,
    val hostAddress: String,
    val networkLabel: String = "本地网络",
    val sessionMode: SessionMode = SessionMode.DESKTOP,
    val startedAtMs: Long = System.currentTimeMillis(),
    val connectedDoneMs: Long? = null,
    val encryptedDoneMs: Long? = null,
    val screenStartAtMs: Long? = null
)

sealed class SessionState {
    data object Idle : SessionState()
    data class Connecting(
        val hostName: String,
        val progress: ConnectionProgress = ConnectionProgress(hostName = hostName, hostAddress = "")
    ) : SessionState()
    data class PairingRequired(
        val macName: String,
        val errorMessage: String? = null,
        val submitting: Boolean = false,
        val errorSeq: Int = 0
    ) : SessionState()
    data class Connected(
        val macName: String,
        val host: String,
        val port: Int,
        val sessionMode: SessionMode = SessionMode.DESKTOP,
        val macOSVersion: String = "",
        val appVersion: String = "",
        val rttMs: Int = 0,
        val firstFrameReceived: Boolean = false,
        val progress: ConnectionProgress? = null
    ) : SessionState()
    data class Error(val message: String) : SessionState()
}

data class RemoteCursorState(
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val visible: Boolean = false,
    val bitmap: Bitmap? = null,
    val hotSpotX: Float = 0f,
    val hotSpotY: Float = 0f
)

data class MacAppItem(
    val bundleId: String,
    val name: String,
    val icon: Bitmap? = null,
    val isFront: Boolean = false
)

data class MacWindowItem(
    val id: Int,
    val title: String,
    val bundleId: String = "",
    val minimized: Boolean = false,
    val elsewhere: Boolean = false,
    val front: Boolean = false
)

data class SystemEdgeState(
    val menuBarVisible: Boolean = true,
    val dockVisible: Boolean = true,
    val menuBarCanHide: Boolean = true,
    val dockCanHide: Boolean = true
)

data class AgentPresenceItem(
    val id: String,
    val title: String,
    val task: String,
    val tint: String = "ochre",
    val paused: Boolean = false
)

data class AgentAskRequest(
    val id: String,
    val agentName: String,
    val summary: String,
    val details: String = ""
)

data class AgentLogItem(
    val timestampMs: Long,
    val agent: String,
    val message: String
)

data class AgentSessionState(
    val activeAgents: List<AgentPresenceItem> = emptyList(),
    val pendingAsk: AgentAskRequest? = null,
    val logs: List<AgentLogItem> = emptyList()
)

data class DisplayConfig(
    val widthPoints: Int,
    val heightPoints: Int,
    val scale: Double,
    val hz: Int,
    val beside: Boolean = false,
    val audioEnabled: Boolean = true,
    val udpEnabled: Boolean = true,
    val qualityMode: QualityMode = QualityMode.AUTOMATIC,
    val sessionMode: SessionMode = SessionMode.DESKTOP
)

data class MacTailnetInfo(
    val state: String = "off", // off | starting | needsSignIn | needsApproval | on | running
    val address: String = "",
    val dns: String = "",
    val relayed: Boolean = false
)

enum class MacUnlockPhase {
    IDLE,
    SETTING_UP,
    UNLOCKING,
    UNLOCKED,
    FAILED
}

data class MacUnlockSessionState(
    val macKeyBase64: String = "",
    val stateKnown: Boolean = false,
    val locked: Boolean = false,
    val macSetUp: Boolean = false,
    val localCredentialReady: Boolean = false,
    val awayAllowed: Boolean = false,
    val account: String = "",
    val hostWhy: String? = null,
    val phase: MacUnlockPhase = MacUnlockPhase.IDLE,
    val lastError: String? = null,
    val lastErrorSeq: Int = 0
) {
    val isConfigured: Boolean get() = macSetUp && localCredentialReady
}

interface SessionMediaCallbacks {
    fun onVideoParamSets(paramSets: List<ByteArray>)
    fun onVideoFrame(frame: YoseiWire.DecodedVideoFrame)
    fun onAudioPacket(packet: YoseiWire.DecodedAudioPacket)
    fun onClipboardText(text: String)
    fun onClipboardImage(pngBytes: ByteArray)
}

/**
 * Complete iOS/iPadOS Yosei client session controller:
 * - Noise_XX_25519_AESGCM_SHA256 + CPace255 6-digit pairing
 * - Dual-path TCP + UDP 7703 (DatagramCipher) with automatic failover
 * - Full iOS Yosei features: Screens (Only/Beside), Apps & Windows, System Edges,
 *   Audio Destination routing, Two-way Opus Microphone, AI Agents monitoring/approval,
 *   Keyboard & Trackpad Only mode, Game Controller forwarding, and Rich Clipboard sync.
 */
class YoseiSession(
    private val pairingStore: PairingStore,
    private val scope: CoroutineScope,
    private val callbacks: SessionMediaCallbacks,
    private val tailnetManager: BuiltInTailnetManager? = null,
    private val unlockStore: MacUnlockStore? = null
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _cursor = MutableStateFlow(RemoteCursorState())
    val cursor: StateFlow<RemoteCursorState> = _cursor.asStateFlow()

    private val _macApps = MutableStateFlow<List<MacAppItem>>(emptyList())
    val macApps: StateFlow<List<MacAppItem>> = _macApps.asStateFlow()

    private val _macWindows = MutableStateFlow<List<MacWindowItem>>(emptyList())
    val macWindows: StateFlow<List<MacWindowItem>> = _macWindows.asStateFlow()

    private val _edgeState = MutableStateFlow(SystemEdgeState())
    val edgeState: StateFlow<SystemEdgeState> = _edgeState.asStateFlow()

    private val _agentState = MutableStateFlow(AgentSessionState())
    val agentState: StateFlow<AgentSessionState> = _agentState.asStateFlow()

    private val _audioDestination = MutableStateFlow(AudioDestination.DEVICE)
    val audioDestination: StateFlow<AudioDestination> = _audioDestination.asStateFlow()

    private val _screensBeside = MutableStateFlow(false)
    val screensBeside: StateFlow<Boolean> = _screensBeside.asStateFlow()

    private val _lowDataActive = MutableStateFlow(false)
    val lowDataActive: StateFlow<Boolean> = _lowDataActive.asStateFlow()

    private val _macVolume = MutableStateFlow(0.65f)
    val macVolume: StateFlow<Float> = _macVolume.asStateFlow()

    private val _macMuted = MutableStateFlow(false)
    val macMuted: StateFlow<Boolean> = _macMuted.asStateFlow()

    private val _macTextFieldFocused = MutableStateFlow(false)
    val macTextFieldFocused: StateFlow<Boolean> = _macTextFieldFocused.asStateFlow()

    private val _macTailnetInfo = MutableStateFlow(MacTailnetInfo())
    val macTailnetInfo: StateFlow<MacTailnetInfo> = _macTailnetInfo.asStateFlow()

    private val _usingBuiltInTailnet = MutableStateFlow(false)
    val usingBuiltInTailnet: StateFlow<Boolean> = _usingBuiltInTailnet.asStateFlow()

    private val _unlockState = MutableStateFlow(MacUnlockSessionState())
    val unlockState: StateFlow<MacUnlockSessionState> = _unlockState.asStateFlow()

    @Volatile private var autoUnlockEnabled: Boolean = true
    @Volatile private var autoUnlockAttemptedForLockCycle: Boolean = false
    @Volatile private var pendingEnableAwayAfterSetup: Boolean = false
    private val unlockErrorSeq = AtomicInteger(0)
    private var autoUnlockDelayJob: Job? = null

    @Volatile private var activeTcpBridgePort: Int = -1
    @Volatile private var activeUdpBridgePort: Int = -1
    @Volatile private var activeIsTailscale: Boolean = false
    private val videoDispatchLock = Any()
    private val videoGate = VideoFrameGate()
    internal val videoPath = videoGate.path
    private var lastKeyframeAskMs = 0L

    @Volatile private var peerTakesClipboardChunks: Boolean = true
    private val clipboardTransfer = ClipboardTransferEngine(
        sendFrame = { frame -> enqueuePlaintext(frame) },
        onItemReceived = { item -> dispatchClipboardItem(item) }
    )

    private val udpTransport = YoseiUdpTransport(
        scope = scope,
        onVideoFrame = { frame -> dispatchVideoFrame(VideoPath.UDP, frame) },
        onAudioPacket = { pkt -> callbacks.onAudioPacket(pkt) },
        onKeyframeNeeded = { requestKeyframe() }
    )
    val udpActive: StateFlow<Boolean> = udpTransport.udpActive

    private val stateLock = Any()
    private val inputOrderLock = Any()
    private var nextInputSeq: Long = 0L
    private var lastReliableInputSeq: Long = 0L
    private val sessionGen = AtomicLong(0L)
    private val pairingErrorSeq = AtomicInteger(0)

    private var socket: Socket? = null
    private var readerJob: Job? = null
    private var writerJob: Job? = null
    private var pingJob: Job? = null
    private var pairingFallbackJob: Job? = null

    @Volatile private var activeOutboundQueue: LinkedBlockingQueue<ByteArray>? = null
    @Volatile private var lastTcpParamSets: List<ByteArray> = emptyList()
    @Volatile private var sendCipher: NoiseCipher? = null
    @Volatile private var splitResult: NoiseSplitResult? = null
    @Volatile private var activeCPace: CPace255Viewer? = null
    @Volatile private var pairingAttempt: Int = 1
    @Volatile private var currentHost: String = ""
    @Volatile private var currentPort: Int = YoseiWire.DEFAULT_PORT
    @Volatile private var currentMacName: String = "Mac"
    @Volatile private var currentDisplayConfig: DisplayConfig? = null
    @Volatile private var isAuthenticated: Boolean = false
    @Volatile private var intentionalDisconnect: Boolean = false
    @Volatile private var lastProgress: ConnectionProgress? = null
    @Volatile private var padEnabledOnHost: Boolean = false

    private val deviceName: String
        get() = Build.MODEL?.takeIf { it.isNotBlank() && !it.startsWith("sdk_gphone") }
            ?: "Android Pad"

    fun connect(
        host: String,
        port: Int,
        displayName: String,
        displayConfig: DisplayConfig,
        fallbackTailscaleHost: String = ""
    ) {
        disconnect()
        val myGen = sessionGen.incrementAndGet()
        intentionalDisconnect = false
        currentHost = host
        currentPort = port
        currentMacName = displayName
        currentDisplayConfig = displayConfig
        isAuthenticated = false
        activeCPace = null
        splitResult = null
        pairingAttempt = 1
        padEnabledOnHost = false
        activeIsTailscale = BuiltInTailnetManager.isTailscaleAddress(host)
        _usingBuiltInTailnet.value = false
        lastTcpParamSets = emptyList()
        resetInputOrder()
        peerTakesClipboardChunks = true
        clipboardTransfer.reset()
        _macApps.value = emptyList()
        _macWindows.value = emptyList()
        _agentState.value = AgentSessionState()

        val tStart = System.currentTimeMillis()
        val netLabel = when {
            host == "10.0.2.2" || host == "127.0.0.1" -> "USB / 本地"
            BuiltInTailnetManager.isTailscaleAddress(host) -> "Tailscale"
            else -> "在此网络上"
        }
        var progress = ConnectionProgress(
            hostName = displayName,
            hostAddress = host,
            networkLabel = netLabel,
            sessionMode = displayConfig.sessionMode,
            startedAtMs = tStart
        )
        _state.value = SessionState.Connecting(displayName, progress)

        val job = scope.launch(Dispatchers.IO) {
            var localSock: Socket? = null
            var localTcpBridgePort = -1
            try {
                // Establish TCP socket: direct LAN first, with automatic Tailscale (built-in tsnet or system VPN) failover!
                val opened = openTcpWithFailover(
                    primaryHost = host,
                    fallbackTailscaleHost = fallbackTailscaleHost,
                    port = port
                )
                localSock = opened.socket
                localTcpBridgePort = opened.tcpBridgePort
                val resolvedHost = opened.resolvedHost
                val usedBuiltInTsnet = localTcpBridgePort > 0

                if (!isActive || sessionGen.get() != myGen) {
                    try { localSock.close() } catch (_: Exception) {}
                    if (localTcpBridgePort > 0) tailnetManager?.closeTcpBridge(localTcpBridgePort)
                    return@launch
                }

                synchronized(stateLock) {
                    if (sessionGen.get() != myGen) {
                        try { localSock.close() } catch (_: Exception) {}
                        if (localTcpBridgePort > 0) tailnetManager?.closeTcpBridge(localTcpBridgePort)
                        return@launch
                    }
                    socket = localSock
                    activeTcpBridgePort = localTcpBridgePort
                }
                currentHost = resolvedHost
                activeIsTailscale = BuiltInTailnetManager.isTailscaleAddress(resolvedHost) || usedBuiltInTsnet
                _usingBuiltInTailnet.value = usedBuiltInTsnet

                val finalNetLabel = when {
                    usedBuiltInTsnet -> "内置 Tailscale"
                    activeIsTailscale -> "Tailscale"
                    resolvedHost == "10.0.2.2" || resolvedHost == "127.0.0.1" -> "USB / 本地"
                    else -> "在此网络上"
                }
                val tTcpDone = System.currentTimeMillis()
                progress = progress.copy(
                    hostAddress = resolvedHost,
                    networkLabel = finalNetLabel,
                    connectedDoneMs = (tTcpDone - tStart).coerceAtLeast(10L)
                )
                if (sessionGen.get() == myGen) {
                    _state.value = SessionState.Connecting(displayName, progress)
                }

                val input = DataInputStream(BufferedInputStream(localSock.getInputStream(), 256 * 1024))
                val output = DataOutputStream(BufferedOutputStream(localSock.getOutputStream(), 64 * 1024))

                val staticPriv = pairingStore.getOrCreatePrivateKey()
                val noise = NoiseXXInitiator(staticPriv)

                val msg1 = noise.writeMessage1()
                YoseiWire.writeFrame(output, YoseiWire.encodeHandshakeFrame(msg1))

                val resp2 = YoseiWire.readFrame(input)
                if (resp2.size < 2 || resp2[0] != YoseiWire.TAG_HANDSHAKE || resp2[1] != YoseiWire.WIRE_VERSION) {
                    throw IllegalStateException("Unexpected handshake response from Mac")
                }
                val (hostStaticKey, hostPayloadBytes) = noise.readMessage2(resp2.copyOfRange(2, resp2.size))
                val hostPayload = try {
                    JSONObject(String(hostPayloadBytes, Charsets.UTF_8))
                } catch (_: Exception) {
                    JSONObject()
                }
                currentMacName = hostPayload.optString("name", displayName).ifBlank { displayName }
                peerTakesClipboardChunks = hostPayload.optBoolean("clipboardChunks", true)
                val knowsHost = pairingStore.isHostPaired(hostStaticKey)
                Log.i(TAG, "Noise msg2 OK from '$currentMacName' (knowsHost=$knowsHost, privateVPN=$activeIsTailscale, tsnet=$usedBuiltInTsnet, clipChunks=$peerTakesClipboardChunks)")

                val viewerPayload = YoseiWire.buildHandshakePayload(
                    deviceName = deviceName,
                    knowsHost = knowsHost,
                    privateVPN = activeIsTailscale
                )
                val (msg3, split) = noise.writeMessage3(viewerPayload)
                YoseiWire.writeFrame(output, YoseiWire.encodeHandshakeFrame(msg3))

                if (!isActive || sessionGen.get() != myGen) return@launch

                val tEncDone = System.currentTimeMillis()
                progress = progress.copy(
                    hostName = currentMacName,
                    encryptedDoneMs = (tEncDone - tTcpDone).coerceAtLeast(0L),
                    screenStartAtMs = tEncDone
                )
                lastProgress = progress
                _state.value = SessionState.Connecting(currentMacName, progress)

                splitResult = split
                sendCipher = split.sendCipher

                val localQueue = LinkedBlockingQueue<ByteArray>(512)
                synchronized(stateLock) {
                    if (sessionGen.get() != myGen) return@launch
                    activeOutboundQueue = localQueue
                }
                val wJob = scope.launch(Dispatchers.IO) {
                    try {
                        while (isActive && sessionGen.get() == myGen) {
                            val plaintext = localQueue.take()
                            if (plaintext.isEmpty() || !isActive || sessionGen.get() != myGen) break
                            val encrypted = split.sendCipher.encrypt(plaintext)
                            YoseiWire.writeFrame(output, encrypted)
                        }
                    } catch (_: InterruptedException) {
                    } catch (e: Exception) {
                        Log.d(TAG, "Writer ended: ${e.message}")
                    }
                }
                synchronized(stateLock) {
                    if (sessionGen.get() == myGen) {
                        writerJob = wJob
                    } else {
                        if (activeOutboundQueue === localQueue) activeOutboundQueue = null
                        localQueue.clear()
                        localQueue.offer(POISON_PILL)
                        wJob.cancel()
                        return@launch
                    }
                }

                while (isActive && sessionGen.get() == myGen) {
                    val encFrame = YoseiWire.readFrame(input)
                    val plain = split.recvCipher.decrypt(encFrame)
                    if (plain.isEmpty()) continue
                    if (!handleDecryptedMessage(plain, myGen)) break
                }
            } catch (e: Exception) {
                if (sessionGen.get() != myGen || intentionalDisconnect) {
                    Log.i(TAG, "Session disconnected cleanly")
                } else {
                    Log.w(TAG, "Session ended: ${e.message}", e)
                    val cur = _state.value
                    if (cur !is SessionState.Idle && cur !is SessionState.Error) {
                        val msg = when {
                            !e.message.isNullOrBlank() -> e.message!!
                            e is EOFException && !isAuthenticated ->
                                "远程主机 $currentHost:$port 在握手前关闭了连接（端口 $port 可能未运行 Yosei 服务）"
                            else -> "Connection lost"
                        }
                        _state.value = SessionState.Error(msg)
                    }
                }
            } finally {
                if (sessionGen.get() == myGen) {
                    cleanupSocket(expectedGen = myGen)
                } else {
                    try { localSock?.close() } catch (_: Exception) {}
                    if (localTcpBridgePort > 0 && activeTcpBridgePort != localTcpBridgePort) {
                        tailnetManager?.closeTcpBridge(localTcpBridgePort)
                    }
                }
            }
        }
        synchronized(stateLock) {
            if (sessionGen.get() == myGen) {
                readerJob = job
            } else {
                job.cancel()
            }
        }
    }

    fun notifyPairingDigitsTyped(count: Int) {
        if (isAuthenticated) return
        enqueuePlaintext(
            YoseiWire.encodeAuthMessage(
                JSONObject().apply {
                    put("t", "typing")
                    put("n", count)
                }
            )
        )
    }

    fun submitPairingCode(code: String) {
        val clean = code.filter { it.isDigit() }
        if (clean.length != 6) return
        val split = splitResult ?: return

        _state.value = SessionState.PairingRequired(
            macName = currentMacName,
            errorMessage = null,
            submitting = true,
            errorSeq = pairingErrorSeq.get()
        )
        scope.launch(Dispatchers.Default) {
            try {
                val cpace = CPace255Viewer(
                    code = clean,
                    handshakeHash = split.handshakeHash,
                    attempt = pairingAttempt
                )
                activeCPace = cpace
                enqueuePlaintext(
                    YoseiWire.encodeAuthMessage(
                        JSONObject().apply {
                            put("t", "pair1")
                            put("y", Base64.encodeToString(cpace.viewerShareY, Base64.NO_WRAP))
                        }
                    )
                )
            } catch (e: Exception) {
                _state.value = SessionState.PairingRequired(
                    macName = currentMacName,
                    errorMessage = "Pairing crypto error: ${e.message}",
                    submitting = false,
                    errorSeq = pairingErrorSeq.incrementAndGet()
                )
            }
        }
    }

    fun updateDisplayConfig(config: DisplayConfig) {
        val prev = currentDisplayConfig
        currentDisplayConfig = config
        if (isAuthenticated) {
            if (prev == null || prev.sessionMode != config.sessionMode) {
                sendHello(config)
            } else {
                sendControl(
                    YoseiWire.buildCanvasControl(
                        widthPoints = config.widthPoints,
                        heightPoints = config.heightPoints,
                        scale = config.scale,
                        hz = config.hz
                    )
                )
            }
        }
    }

    private fun resetInputOrder() {
        synchronized(inputOrderLock) {
            nextInputSeq = 0L
            lastReliableInputSeq = 0L
        }
    }

    /**
     * Sends high-frequency input over UDP `0x56 0x09` when eligible and UDP is active, else TCP.
     * Stamps Mac Yosei's `q` (monotonic input sequence) and `r` (last reliable TCP `q`) fields so
     * Mac's `onInput` accepts UDP pointer moves and keeps them strictly ordered with TCP clicks/keys.
     */
    fun sendInputControl(json: JSONObject) {
        if (!isAuthenticated) return
        val allowUdp = YoseiWire.isUdpInputEligible(json)
        if (!allowUdp) {
            sendControl(json)
            return
        }
        synchronized(inputOrderLock) {
            val q = ++nextInputSeq
            if (udpTransport.udpActive.value) {
                json.put("q", q)
                json.put("r", lastReliableInputSeq)
                if (udpTransport.sendInputDatagram(json)) return
                json.remove("r")
            } else {
                json.put("q", q)
            }
            lastReliableInputSeq = q
            enqueuePlaintext(YoseiWire.encodeControl(json))
        }
    }

    /**
     * Zero-JSONObject fast path for high-frequency pointer/scroll/magnify/key UTF-8 JSON bytes.
     * Only [allowUdp] messages (unbuttoned non-pen `pointer move` / `fingers`) are sent over UDP
     * `0x56 0x09` with both `q` and `r`; all other input streams (`pointer drag`, `scroll`,
     * `magnify`, stylus) travel over reliable TCP with `q` and advance [lastReliableInputSeq].
     */
    fun sendRawInputControl(jsonBytes: ByteArray, allowUdp: Boolean = false) {
        if (!isAuthenticated) return
        synchronized(inputOrderLock) {
            val q = ++nextInputSeq
            if (allowUdp && udpTransport.udpActive.value) {
                val stamped = YoseiWire.appendInputSeqToJsonBytes(
                    jsonBytes,
                    seq = q,
                    reliableSeq = lastReliableInputSeq
                )
                if (udpTransport.sendInputDatagramBytes(stamped)) return
            }
            lastReliableInputSeq = q
            val stamped = YoseiWire.appendInputSeqToJsonBytes(jsonBytes, seq = q)
            enqueuePlaintext(YoseiWire.wrapControlBytes(stamped))
        }
    }

    fun sendControl(json: JSONObject) {
        if (!isAuthenticated) return
        val t = json.optString("t", "")
        when {
            t == "hello" || t == "keys" -> {
                synchronized(inputOrderLock) {
                    nextInputSeq = 0L
                    lastReliableInputSeq = 0L
                    enqueuePlaintext(YoseiWire.encodeControl(json))
                }
            }
            YoseiWire.isOrderedInputControlType(t) -> {
                synchronized(inputOrderLock) {
                    val q = ++nextInputSeq
                    lastReliableInputSeq = q
                    json.put("q", q)
                    enqueuePlaintext(YoseiWire.encodeControl(json))
                }
            }
            else -> enqueuePlaintext(YoseiWire.encodeControl(json))
        }
    }

    fun sendMicPacket(ptsMicros: Long, opusBytes: ByteArray) {
        if (!isAuthenticated) return
        if (udpTransport.sendMicDatagram(ptsMicros, opusBytes)) return
        enqueuePlaintext(YoseiWire.encodeMicPacket(ptsMicros, opusBytes))
    }

    fun setGamepadEnabledOnHost(enabled: Boolean, model: String = "dualSense") {
        if (!isAuthenticated) return
        if (padEnabledOnHost == enabled) return
        padEnabledOnHost = enabled
        sendControl(YoseiWire.buildPadEnableControl(enabled, model))
    }

    fun sendGamepadState(snap: GamepadSnapshot) {
        if (!isAuthenticated) return
        if (!padEnabledOnHost) {
            setGamepadEnabledOnHost(true, "dualSense")
        }
        udpTransport.sendGamepadDatagram(
            buttons = snap.buttons,
            leftX = snap.leftX,
            leftY = snap.leftY,
            rightX = snap.rightX,
            rightY = snap.rightY,
            leftTrigger = snap.leftTrigger,
            rightTrigger = snap.rightTrigger
        )
    }

    /**
     * Sends Cmd+V over the ordered TCP control stream so it is strictly serialized
     * AFTER a preceding sendClipboardText / sendClipboardImage TCP frame.
     */
    fun sendOrderedPasteCommand() {
        if (!isAuthenticated) return
        sendControl(YoseiWire.buildKeyControl(app.yosei.pad.input.MacKeyMap.KVK_V, down = true, mods = app.yosei.pad.input.MacKeyMap.MOD_COMMAND))
        sendControl(YoseiWire.buildKeyControl(app.yosei.pad.input.MacKeyMap.KVK_V, down = false, mods = app.yosei.pad.input.MacKeyMap.MOD_COMMAND))
    }

    fun sendClipboardText(text: String, onComplete: (() -> Unit)? = null) {
        if (!isAuthenticated || text.isEmpty()) return
        clipboardTransfer.enqueueOutgoing(
            encodedItem = YoseiWire.encodeClipboardText(text),
            peerSupportsChunks = peerTakesClipboardChunks,
            onComplete = onComplete
        )
    }

    fun sendClipboardImage(
        pngBytes: ByteArray,
        name: String = "image.png",
        onComplete: (() -> Unit)? = null
    ) {
        if (!isAuthenticated || pngBytes.isEmpty()) return
        clipboardTransfer.enqueueOutgoing(
            encodedItem = YoseiWire.encodeClipboardImage(pngBytes, name),
            peerSupportsChunks = peerTakesClipboardChunks,
            onComplete = onComplete
        )
    }

    fun requestAppsAndWindows() {
        sendControl(YoseiWire.buildAppsListControl())
        sendControl(YoseiWire.buildWindowsListControl())
    }

    fun activateMacApp(bundleId: String) {
        sendControl(YoseiWire.buildActivateAppControl(bundleId))
        scope.launch {
            delay(350L)
            sendControl(YoseiWire.buildAppsListControl())
        }
    }

    fun bringWindowHere(windowId: Int? = null) {
        sendControl(YoseiWire.buildBringWindowControl(windowId))
        scope.launch {
            delay(350L)
            sendControl(YoseiWire.buildWindowsListControl())
        }
    }

    fun setScreenMode(beside: Boolean) {
        _screensBeside.value = beside
        currentDisplayConfig = currentDisplayConfig?.copy(beside = beside)
        sendControl(YoseiWire.buildScreensControl(beside))
    }

    fun setQualityMode(mode: QualityMode) {
        _lowDataActive.value = (mode == QualityMode.LOW_DATA)
        currentDisplayConfig = currentDisplayConfig?.copy(qualityMode = mode)
        sendControl(YoseiWire.buildVideoQualityControl(mode))
    }

    fun setAudioDestination(dest: AudioDestination) {
        _audioDestination.value = dest
        sendControl(YoseiWire.buildAudioDestinationControl(dest))
    }

    fun setMacVolume(volume: Double) {
        sendControl(YoseiWire.buildSetVolumeControl(volume))
    }

    fun setMicEnabled(enabled: Boolean) {
        sendControl(YoseiWire.buildMicControl(enabled))
    }

    fun triggerDictate() {
        sendControl(YoseiWire.buildDictateControl())
    }

    fun toggleSystemEdge(edge: String, action: String = "toggle") {
        sendControl(YoseiWire.buildScreenEdgeControl(edge, action))
    }

    fun sendAgentAction(action: String, agentId: String? = null) {
        sendControl(YoseiWire.buildAgentControl(action, agentId))
        if (action == "pause" || action == "stop" || action == "stopAll" || action == "takeover") {
            appendAgentLog("You", "Action: $action")
        }
    }

    fun answerAgentAsk(allow: Boolean, alwaysAllow: Boolean = false) {
        val pending = _agentState.value.pendingAsk ?: return
        sendControl(YoseiWire.buildAgentAskReply(pending.id, allow, alwaysAllow))
        _agentState.value = _agentState.value.copy(pendingAsk = null)
        appendAgentLog(pending.agentName, if (allow) "Allowed: ${pending.summary}" else "Denied: ${pending.summary}")
    }

    fun setFillWindows(enabled: Boolean) {
        sendControl(YoseiWire.buildFillWindowsControl(enabled))
    }

    fun markScreenStarted() {
        val cur = _state.value
        if (cur is SessionState.Connected && !cur.firstFrameReceived) {
            _state.value = cur.copy(firstFrameReceived = true)
        }
    }

    fun requestKeyframe() {
        sendControl(YoseiWire.buildKeyframeRequest())
    }

    fun requestMacBuiltInSignIn() {
        sendControl(YoseiWire.buildBuiltInSignInControl())
    }

    // -------------------------------------------------------------------------
    // Native Mac Yosei `unlock/1` Auto-Unlock Controller
    // -------------------------------------------------------------------------

    fun setAutoUnlockEnabled(enabled: Boolean) {
        autoUnlockEnabled = enabled
        if (enabled && isAuthenticated) {
            maybeScheduleAutoUnlock(sessionGen.get(), _unlockState.value)
        }
    }

    fun requestUnlockState() {
        if (!isAuthenticated) return
        sendControl(YoseiWire.buildUnlockHelloControl())
    }

    /**
     * Performs one-time `unlock/1` setup with the currently connected Mac.
     * Generates an isolated hardware-backed Android Keystore P-256 signing keypair on Dispatchers.IO,
     * sends the password over the encrypted Noise XX tunnel so Mac seals it in macOS Keychain,
     * and stores only the returned rotating split-key token wrapped by Android Keystore AES-GCM.
     */
    fun setupMacUnlock(password: String, enableAway: Boolean = false) {
        val store = unlockStore ?: return
        val split = splitResult ?: return
        if (!isAuthenticated || password.isEmpty()) return
        val macKeyB64 = Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP)
        val gen = sessionGen.get()
        pendingEnableAwayAfterSetup = enableAway
        _unlockState.value = _unlockState.value.copy(
            macKeyBase64 = macKeyB64,
            phase = MacUnlockPhase.SETTING_UP,
            lastError = null
        )
        scope.launch(Dispatchers.IO) {
            try {
                val pubX963 = store.getOrCreateSigningPublicKeyX963(macKeyB64, regenerate = true)
                if (sessionGen.get() != gen || !isAuthenticated) return@launch
                val pubB64 = Base64.encodeToString(pubX963, Base64.NO_WRAP)
                sendControl(YoseiWire.buildUnlockSetUpControl(password = password, signingKeyX963Base64 = pubB64))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to initialize AndroidKeyStore unlock keypair", e)
                pendingEnableAwayAfterSetup = false
                if (sessionGen.get() == gen) {
                    _unlockState.value = _unlockState.value.copy(
                        phase = MacUnlockPhase.FAILED,
                        lastError = "keystoreError",
                        lastErrorSeq = unlockErrorSeq.incrementAndGet()
                    )
                }
            }
        }
    }

    /** Manually triggers an unlock challenge on a locked Mac (even if auto-trigger is off or previously failed). */
    fun triggerManualUnlock() {
        val cur = _unlockState.value
        if (!isAuthenticated || !cur.locked || !cur.isConfigured || cur.phase == MacUnlockPhase.UNLOCKING) return
        autoUnlockDelayJob?.cancel()
        autoUnlockAttemptedForLockCycle = true
        _unlockState.value = cur.copy(phase = MacUnlockPhase.UNLOCKING, lastError = null)
        sendControl(YoseiWire.buildUnlockBeginControl())
    }

    /** Toggles whether Mac allows remote unlock over Tailscale (`away`). */
    fun setMacUnlockAway(enabled: Boolean) {
        if (!isAuthenticated) return
        sendControl(YoseiWire.buildUnlockAwayControl(enabled))
    }

    /** Removes the unlock credential on both Mac Keychain and local Android Keystore. */
    fun forgetMacUnlock() {
        val cur = _unlockState.value
        val macKeyB64 = cur.macKeyBase64.ifBlank {
            splitResult?.remoteStaticKey?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
        }
        autoUnlockDelayJob?.cancel()
        autoUnlockAttemptedForLockCycle = false
        pendingEnableAwayAfterSetup = false
        if (isAuthenticated) {
            sendControl(YoseiWire.buildUnlockForgetControl())
        }
        if (macKeyB64.isNotBlank() && unlockStore != null) {
            scope.launch(Dispatchers.IO) {
                unlockStore.clearUnlockCredential(macKeyB64)
            }
        }
        _unlockState.value = cur.copy(
            macSetUp = false,
            localCredentialReady = false,
            awayAllowed = false,
            phase = MacUnlockPhase.IDLE,
            lastError = null
        )
    }

    fun disconnect() {
        val nextGen = sessionGen.incrementAndGet()
        intentionalDisconnect = true
        val wasAuthed = isAuthenticated
        val activeSock: Socket?
        val activeCipher: NoiseCipher?
        synchronized(stateLock) {
            activeSock = socket
            activeCipher = sendCipher
            socket = null
            sendCipher = null
        }
        _state.value = SessionState.Idle
        isAuthenticated = false
        padEnabledOnHost = false
        resetInputOrder()
        if (wasAuthed && activeSock != null && !activeSock.isClosed && activeCipher != null) {
            // Flush graceful "bye" frame asynchronously before closing so Main Thread never blocks
            scope.launch(Dispatchers.IO) {
                try {
                    val bye = YoseiWire.encodeControl(YoseiWire.buildByeControl())
                    val enc = activeCipher.encrypt(bye)
                    val out = DataOutputStream(BufferedOutputStream(activeSock.getOutputStream(), 1024))
                    YoseiWire.writeFrame(out, enc)
                } catch (_: Exception) {
                } finally {
                    try { activeSock.close() } catch (_: Exception) {}
                }
            }
        } else {
            try { activeSock?.close() } catch (_: Exception) {}
        }
        cleanupSocket(expectedGen = nextGen)
    }

    private fun enqueuePlaintext(plain: ByteArray) {
        if (plain.isEmpty()) return
        val q = activeOutboundQueue ?: return
        if (q.remainingCapacity() == 0) {
            q.poll()
        }
        q.offer(plain)
    }

    private fun handleDecryptedMessage(plain: ByteArray, gen: Long): Boolean {
        if (sessionGen.get() != gen) return false
        when (plain[0]) {
            YoseiWire.TAG_AUTH -> return handleAuthMessage(plain, 1, plain.size - 1, gen)
            YoseiWire.TAG_VIDEO_PARAM_SETS -> {
                val sets = YoseiWire.decodeVideoParamSets(plain)
                if (sets.isNotEmpty()) {
                    lastTcpParamSets = sets
                    if (!udpTransport.hasDeliveredVideoFrame()) {
                        Log.i(TAG, "Received ${sets.size} HEVC parameter sets (${plain.size}B)")
                        callbacks.onVideoParamSets(sets)
                    }
                }
            }
            YoseiWire.TAG_VIDEO_FRAME -> {
                YoseiWire.decodeVideoFrame(plain)?.let { frame ->
                    val bound = if (frame.keyframe && frame.paramSets.isEmpty() && lastTcpParamSets.isNotEmpty()) {
                        frame.copy(paramSets = lastTcpParamSets)
                    } else {
                        frame
                    }
                    dispatchVideoFrame(VideoPath.TCP, bound)
                }
            }
            YoseiWire.TAG_AUDIO_PACKET -> {
                YoseiWire.decodeAudioPacket(plain)?.let { callbacks.onAudioPacket(it) }
            }
            YoseiWire.TAG_CLIPBOARD_ITEM -> {
                val item = YoseiWire.decodeClipboardItem(plain) ?: return true
                dispatchClipboardItem(item)
            }
            YoseiWire.TAG_CLIPBOARD_CHUNK -> {
                clipboardTransfer.onChunkPacket(plain)
            }
            YoseiWire.TAG_CONTROL -> return handleControlMessage(plain, 1, plain.size - 1)
        }
        return true
    }

    private fun handleAuthMessage(buf: ByteArray, offset: Int, length: Int, gen: Long): Boolean {
        val raw = String(buf, offset, length, Charsets.UTF_8)
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid auth JSON", e)
            return true
        }
        val t = json.optString("t", "")
        Log.i(TAG, "AuthMessage received: t=$t raw=$raw")
        when (t) {
            "pair" -> {
                pairingFallbackJob?.cancel()
                pairingFallbackJob = null
                val n = json.optInt("n", 0)
                if (n > 0) pairingAttempt = n
                val errMsg = json.optString("msg", "").takeIf { it.isNotBlank() }
                val seq = if (errMsg != null) pairingErrorSeq.incrementAndGet() else pairingErrorSeq.get()
                _state.value = SessionState.PairingRequired(
                    macName = currentMacName,
                    errorMessage = errMsg,
                    submitting = false,
                    errorSeq = seq
                )
            }
            "pair2" -> {
                val cpace = activeCPace ?: return true
                val hostYB64 = json.optString("y", "")
                val hostTagB64 = json.optString("tag", "")
                if (hostYB64.isBlank() || hostTagB64.isBlank()) return true
                try {
                    val hostY = Base64.decode(hostYB64, Base64.DEFAULT)
                    val hostTag = Base64.decode(hostTagB64, Base64.DEFAULT)
                    val isk = cpace.finish(hostY)
                    val expected = CPace255Viewer.expectedHostTag(isk)
                    val tagOk = CPace255Viewer.constantTimeEquals(hostTag, expected)
                    Log.i(TAG, "CPace255 pair2 verify: attempt=$pairingAttempt hostTagMatch=$tagOk")
                    if (!tagOk) {
                        activeCPace = null
                        enqueuePlaintext(
                            YoseiWire.encodeAuthMessage(
                                JSONObject().apply {
                                    put("t", "pair3")
                                    put("tag", Base64.encodeToString(ByteArray(32), Base64.NO_WRAP))
                                }
                            )
                        )
                        // Wait briefly for host's "pairFail" (which syncs pairingAttempt) before re-enabling input
                        val errMsg = "配对码错误，请查看 Mac 上的新代码 / Wrong code. Check the new code on Mac."
                        _state.value = SessionState.PairingRequired(
                            macName = currentMacName,
                            errorMessage = errMsg,
                            submitting = true,
                            errorSeq = pairingErrorSeq.incrementAndGet()
                        )
                        pairingFallbackJob?.cancel()
                        pairingFallbackJob = scope.launch {
                            delay(1500L)
                            if (sessionGen.get() == gen && !isAuthenticated) {
                                val cur = _state.value
                                if (cur is SessionState.PairingRequired && cur.submitting) {
                                    pairingAttempt++
                                    _state.value = cur.copy(
                                        submitting = false,
                                        errorSeq = pairingErrorSeq.incrementAndGet()
                                    )
                                }
                            }
                        }
                        return true
                    }
                    val vTag = CPace255Viewer.viewerTag(isk)
                    enqueuePlaintext(
                        YoseiWire.encodeAuthMessage(
                            JSONObject().apply {
                                put("t", "pair3")
                                put("tag", Base64.encodeToString(vTag, Base64.NO_WRAP))
                            }
                        )
                    )
                } catch (e: Exception) {
                    _state.value = SessionState.PairingRequired(
                        macName = currentMacName,
                        errorMessage = "Pairing verification failed: ${e.message}",
                        submitting = false,
                        errorSeq = pairingErrorSeq.incrementAndGet()
                    )
                }
            }
            "pairFail" -> {
                pairingFallbackJob?.cancel()
                pairingFallbackJob = null
                activeCPace = null
                pairingAttempt++
                _state.value = SessionState.PairingRequired(
                    macName = currentMacName,
                    errorMessage = json.optString("msg", "配对码错误，请重试。"),
                    submitting = false,
                    errorSeq = pairingErrorSeq.incrementAndGet()
                )
            }
            "confirm" -> {
                enqueuePlaintext(
                    YoseiWire.encodeAuthMessage(JSONObject().apply { put("t", "confirmed") })
                )
            }
            "ok" -> {
                pairingFallbackJob?.cancel()
                pairingFallbackJob = null
                val split = splitResult
                if (split != null) {
                    pairingStore.savePairedMac(
                        remoteStaticKey = split.remoteStaticKey,
                        name = currentMacName,
                        host = currentHost,
                        port = currentPort
                    )
                }
                isAuthenticated = true
                activeCPace = null
                val cfg = currentDisplayConfig
                val mode = cfg?.sessionMode ?: SessionMode.DESKTOP
                val immediateReady = mode != SessionMode.DESKTOP
                _state.value = SessionState.Connected(
                    macName = currentMacName,
                    host = currentHost,
                    port = currentPort,
                    sessionMode = mode,
                    firstFrameReceived = immediateReady,
                    progress = lastProgress?.copy(screenStartAtMs = System.currentTimeMillis())
                )
                if (cfg != null) sendHello(cfg)
                startPingLoop(gen)
                // Query Mac lock-screen & native unlock/1 state immediately upon auth
                if (split != null) {
                    val macKeyB64 = Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP)
                    val localReady = unlockStore?.hasUnlockCredential(macKeyB64) == true
                    autoUnlockAttemptedForLockCycle = false
                    _unlockState.value = MacUnlockSessionState(
                        macKeyBase64 = macKeyB64,
                        localCredentialReady = localReady
                    )
                    sendControl(YoseiWire.buildUnlockHelloControl())
                }
                // Request initial Mac app list and window state
                scope.launch {
                    delay(800L)
                    if (isAuthenticated) {
                        requestAppsAndWindows()
                        sendControl(YoseiWire.buildAgentLogRequest())
                    }
                }
            }
            "denied" -> {
                pairingFallbackJob?.cancel()
                pairingFallbackJob = null
                val reason = json.optString("msg", "").ifBlank {
                    json.optString("reason", "").ifBlank { "Mac 拒绝了连接请求（请检查 Mac 上 Yosei 是否正在被其它设备占用，或在 Mac 菜单栏 Yosei 中允许新设备配对）" }
                }
                _state.value = SessionState.Error(reason)
                return false
            }
        }
        return true
    }

    private fun handleControlMessage(buf: ByteArray, offset: Int, length: Int): Boolean {
        val json = try {
            JSONObject(String(buf, offset, length, Charsets.UTF_8))
        } catch (_: Exception) {
            return true
        }
        when (val t = json.optString("t", "")) {
            "hostInfo" -> {
                Log.i(TAG, "Host version=${json.optString("appVersion")}, UDP port=${json.optInt("udp", 0)}")
                val cur = _state.value
                if (cur is SessionState.Connected) {
                    _state.value = cur.copy(
                        macOSVersion = json.optString("macOS", cur.macOSVersion),
                        appVersion = json.optString("appVersion", cur.appVersion)
                    )
                }
                // Check if host advertised UDP port/token for datagram acceleration
                val udpPort = json.optInt("udp", 0)
                val token = json.optInt("code", 0)
                val split = splitResult
                val cfg = currentDisplayConfig
                if (udpPort > 0 && split != null && cfg?.udpEnabled == true) {
                    startUdpPath(udpPort = udpPort, token = token, datagramSecret = split.datagramSecret)
                }
            }
            "udp" -> {
                // Mac Yosei sends: {"t":"udp","kind":"downlink/1","t0":<uint32 sessionToken>,"code":<udpPort 7703>}
                val udpPort = json.optInt("code", 0).takeIf { it > 0 }
                    ?: json.optInt("udp", YoseiUdpTransport.DEFAULT_UDP_PORT)
                val token = if (json.has("t0")) {
                    (json.optLong("t0", 0L) and 0xffffffffL).toInt()
                } else {
                    json.optInt("code", 0)
                }
                val downlinkProof = json.optString("kind", "").startsWith("downlink/")
                Log.i(TAG, "UDP offer: port=$udpPort downlinkProof=$downlinkProof")
                val split = splitResult
                val cfg = currentDisplayConfig
                if (udpPort > 0 && split != null && cfg?.udpEnabled == true) {
                    startUdpPath(
                        udpPort = udpPort,
                        token = token,
                        datagramSecret = split.datagramSecret,
                        downlinkProof = downlinkProof
                    )
                }
            }
            "builtInTailnet", "tailscale" -> {
                Log.i(TAG, "Control $t: $json")
                val kind = json.optString("kind", _macTailnetInfo.value.state)
                val dns = json.optString("dns", _macTailnetInfo.value.dns)
                val rawMsg = json.optString("msg", "")
                val detectedIp = when {
                    BuiltInTailnetManager.isTailscaleAddress(rawMsg) -> rawMsg
                    json.has("nets") -> {
                        val nets = json.optString("nets", "")
                        nets.split(",", " ", ";").firstOrNull { BuiltInTailnetManager.isTailscaleAddress(it) } ?: ""
                    }
                    else -> _macTailnetInfo.value.address
                }
                _macTailnetInfo.value = _macTailnetInfo.value.copy(
                    state = kind.ifBlank { _macTailnetInfo.value.state },
                    address = detectedIp.ifBlank { _macTailnetInfo.value.address },
                    dns = dns,
                    relayed = kind == "relayed" || json.optString("msg", "").contains("relay", ignoreCase = true)
                )
                val split = splitResult
                if (split != null && (detectedIp.isNotBlank() || dns.isNotBlank())) {
                    pairingStore.updateTailscaleAddress(
                        remoteStaticKey = split.remoteStaticKey,
                        tailscaleHost = detectedIp,
                        tailscaleDns = dns
                    )
                }
            }
            "ping", "pong" -> {
                val t0 = json.optLong("t0", 0L)
                if (t0 > 0L) {
                    val nowMicros = System.nanoTime() / 1000L
                    val rttMs = ((nowMicros - t0).coerceAtLeast(0L) / 1000L).toInt()
                    val cur = _state.value
                    if (cur is SessionState.Connected) {
                        udpTransport.updateRoundTripTime(rttMs)
                        _state.value = cur.copy(rttMs = rttMs)
                    }
                }
            }
            "cursor", "cursorImage" -> {
                val prev = _cursor.value
                val x = if (json.has("x")) json.optDouble("x", prev.x.toDouble()).toFloat() else prev.x
                val y = if (json.has("y")) json.optDouble("y", prev.y.toDouble()).toFloat() else prev.y
                val visible = if (json.has("visible")) json.optBoolean("visible", prev.visible) else prev.visible
                val hx = if (json.has("hx")) json.optDouble("hx", prev.hotSpotX.toDouble()).toFloat() else prev.hotSpotX
                val hy = if (json.has("hy")) json.optDouble("hy", prev.hotSpotY.toDouble()).toFloat() else prev.hotSpotY
                val imgB64 = json.optString("img", "")
                val bmp = if (imgB64.isNotBlank()) {
                    try {
                        val bytes = Base64.decode(imgB64, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    } catch (_: Exception) {
                        prev.bitmap
                    }
                } else prev.bitmap
                _cursor.value = RemoteCursorState(
                    x = x.coerceIn(0f, 1f),
                    y = y.coerceIn(0f, 1f),
                    visible = visible,
                    bitmap = bmp,
                    hotSpotX = hx,
                    hotSpotY = hy
                )
            }
            "apps" -> parseAppsList(json)
            "windows" -> parseWindowsList(json)
            "screenEdgeState" -> {
                val es = json.optJSONObject("edgeState") ?: json
                _edgeState.value = SystemEdgeState(
                    menuBarVisible = es.optBoolean("menuBarVisible", true),
                    dockVisible = es.optBoolean("dockVisible", true),
                    menuBarCanHide = es.optBoolean("menuBarCanHide", true),
                    dockCanHide = es.optBoolean("dockCanHide", true)
                )
            }
            "agent", "agents" -> parseAgentUpdate(json)
            "agentAsk" -> {
                val reqId = json.optString("msg", System.currentTimeMillis().toString())
                val agentName = json.optString("agent", "AI Agent")
                val details = json.optString("kind", "Permission request")
                _agentState.value = _agentState.value.copy(
                    pendingAsk = AgentAskRequest(
                        id = reqId,
                        agentName = agentName,
                        summary = details,
                        details = json.optString("ask", "")
                    )
                )
                appendAgentLog(agentName, "Requested: $details")
            }
            "agentLog" -> {
                val msg = json.optString("msg", "")
                val agent = json.optString("agent", "Agent")
                if (msg.isNotBlank()) appendAgentLog(agent, msg)
            }
            "audio", "audioOutput" -> {
                val destStr = json.optString("kind", "")
                if (destStr.isNotBlank()) {
                    _audioDestination.value = AudioDestination.fromWire(destStr)
                }
            }
            "screens", "screensBeside" -> {
                val beside = when {
                    json.has("beside") -> json.optBoolean("beside", _screensBeside.value)
                    json.optString("kind", "") == "beside" -> true
                    json.optString("kind", "") == "only" -> false
                    else -> _screensBeside.value
                }
                _screensBeside.value = beside
                currentDisplayConfig = currentDisplayConfig?.copy(beside = beside)
            }
            "data", "lowData" -> {
                val low = when {
                    json.has("kind") -> {
                        val k = json.optString("kind", "")
                        k == "low" || k == "saver"
                    }
                    json.has("down") -> json.optBoolean("down", false)
                    json.has("v") -> json.optInt("v", 0) != 0
                    else -> false
                }
                _lowDataActive.value = low
            }
            "media" -> {
                val vol = when {
                    json.has("x") -> json.optDouble("x", -1.0)
                    json.has("v") -> json.optDouble("v", -1.0)
                    else -> -1.0
                }
                if (vol.isFinite() && vol >= 0.0) {
                    _macVolume.value = (if (vol > 1.0) vol / 100.0 else vol).toFloat().coerceIn(0f, 1f)
                }
                if (json.has("muted")) {
                    _macMuted.value = json.optBoolean("muted", false)
                }
            }
            "focus", "caret", "textInput", "editing" -> {
                val focused = when {
                    json.has("visible") -> json.optBoolean("visible", false)
                    json.has("down") -> json.optBoolean("down", false)
                    json.has("v") -> json.optInt("v", 0) != 0
                    else -> json.optString("kind", "") in setOf("focused", "text", "editing", "show")
                }
                _macTextFieldFocused.value = focused
            }
            "appWindows" -> parseWindowsList(json)
            "unlock" -> handleUnlockControl(json)
            "bye" -> {
                _state.value = SessionState.Error(json.optString("msg", "Mac 端已结束会话"))
                return false
            }
            else -> Log.v(TAG, "Control received: t=$t")
        }
        return true
    }

    private fun handleUnlockControl(json: JSONObject) {
        val kind = json.optString("kind", "")
        val msg = json.optString("msg", "")
        val split = splitResult ?: return
        val macKeyB64 = Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP)
        val gen = sessionGen.get()
        Log.i(TAG, "Unlock control received: kind=$kind")

        when (kind) {
            "state" -> {
                val parsed = YoseiWire.parseUnlockState(msg) ?: return
                val prev = _unlockState.value
                var localReady = unlockStore?.hasUnlockCredential(macKeyB64) == true
                if (!parsed.setUp && localReady && prev.phase != MacUnlockPhase.SETTING_UP) {
                    // Mac deleted its Keychain unlock record (e.g. password changed or 2-week expiry);
                    // drop our stale local credential so UI accurately prompts re-setup.
                    localReady = false
                    scope.launch(Dispatchers.IO) {
                        unlockStore?.clearUnlockCredential(macKeyB64)
                    }
                }
                if (!parsed.locked) {
                    autoUnlockDelayJob?.cancel()
                    autoUnlockDelayJob = null
                    autoUnlockAttemptedForLockCycle = false
                }
                val nextPhase = when {
                    !parsed.locked && prev.phase != MacUnlockPhase.SETTING_UP -> MacUnlockPhase.IDLE
                    else -> prev.phase
                }
                val next = prev.copy(
                    macKeyBase64 = macKeyB64,
                    stateKnown = true,
                    locked = parsed.locked,
                    macSetUp = parsed.setUp,
                    localCredentialReady = localReady,
                    awayAllowed = parsed.away,
                    account = parsed.account.orEmpty(),
                    hostWhy = parsed.why,
                    phase = nextPhase,
                    lastError = if (!parsed.locked) null else prev.lastError
                )
                _unlockState.value = next
                if (!parsed.locked && prev.locked) {
                    // Mac just transitioned from locked -> unlocked: refresh apps/windows list
                    scope.launch {
                        delay(700L)
                        if (sessionGen.get() == gen && isAuthenticated) {
                            requestAppsAndWindows()
                        }
                    }
                } else {
                    maybeScheduleAutoUnlock(gen, next)
                }
            }

            "setUpResult" -> {
                val res = YoseiWire.parseUnlockResult(msg) ?: return
                val wantAway = pendingEnableAwayAfterSetup
                pendingEnableAwayAfterSetup = false
                if (res.ok && !res.keyBase64.isNullOrBlank() && res.version > 0) {
                    val keyBytes = try {
                        Base64.decode(res.keyBase64, Base64.DEFAULT)
                    } catch (_: Exception) {
                        ByteArray(0)
                    }
                    if (keyBytes.isNotEmpty() && unlockStore != null) {
                        scope.launch(Dispatchers.IO) {
                            unlockStore.saveUnlockToken(macKeyB64, keyBytes, res.version)
                            if (sessionGen.get() != gen || !isAuthenticated) return@launch
                            _unlockState.value = _unlockState.value.copy(
                                macKeyBase64 = macKeyB64,
                                macSetUp = true,
                                localCredentialReady = true,
                                phase = MacUnlockPhase.IDLE,
                                lastError = null
                            )
                            if (wantAway) {
                                sendControl(YoseiWire.buildUnlockAwayControl(true))
                            }
                            sendControl(YoseiWire.buildUnlockHelloControl())
                        }
                    } else {
                        _unlockState.value = _unlockState.value.copy(
                            phase = MacUnlockPhase.FAILED,
                            lastError = "invalid",
                            lastErrorSeq = unlockErrorSeq.incrementAndGet()
                        )
                    }
                } else {
                    Log.w(TAG, "Unlock setUp refused: why=${res.why}")
                    _unlockState.value = _unlockState.value.copy(
                        phase = MacUnlockPhase.FAILED,
                        lastError = res.why ?: "unknown",
                        lastErrorSeq = unlockErrorSeq.incrementAndGet()
                    )
                }
            }

            "challenge" -> {
                val nonceB64 = YoseiWire.parseUnlockChallengeNonce(msg) ?: return
                val store = unlockStore ?: return
                val nonceBytes = try {
                    Base64.decode(nonceB64, Base64.DEFAULT)
                } catch (_: Exception) {
                    return
                }
                _unlockState.value = _unlockState.value.copy(phase = MacUnlockPhase.UNLOCKING, lastError = null)
                scope.launch(Dispatchers.IO) {
                    val token = store.loadUnlockToken(macKeyB64)
                    if (token == null) {
                        Log.w(TAG, "Missing local unlock token while handling challenge")
                        if (sessionGen.get() == gen) {
                            _unlockState.value = _unlockState.value.copy(
                                localCredentialReady = false,
                                phase = MacUnlockPhase.FAILED,
                                lastError = "notSetUp",
                                lastErrorSeq = unlockErrorSeq.incrementAndGet()
                            )
                        }
                        return@launch
                    }
                    val viewerKey = Curve25519.publicKey(pairingStore.getOrCreatePrivateKey())
                    val sigDer = store.signUnlockChallenge(
                        macKeyBase64 = macKeyB64,
                        macKey = split.remoteStaticKey,
                        viewerKey = viewerKey,
                        handshakeHash = split.handshakeHash,
                        nonce = nonceBytes,
                        version = token.version
                    )
                    if (sigDer == null) {
                        Log.w(TAG, "AndroidKeyStore signing failed for unlock challenge")
                        if (sessionGen.get() == gen) {
                            _unlockState.value = _unlockState.value.copy(
                                phase = MacUnlockPhase.FAILED,
                                lastError = "badSignature",
                                lastErrorSeq = unlockErrorSeq.incrementAndGet()
                            )
                        }
                        return@launch
                    }
                    if (sessionGen.get() != gen || !isAuthenticated) return@launch
                    val sigB64 = Base64.encodeToString(sigDer, Base64.NO_WRAP)
                    val keyB64 = Base64.encodeToString(token.keyBytes, Base64.NO_WRAP)
                    sendControl(
                        YoseiWire.buildUnlockApproveControl(
                            nonceBase64 = nonceB64,
                            signatureDerBase64 = sigB64,
                            keyBase64 = keyB64,
                            version = token.version
                        )
                    )
                }
            }

            "result" -> {
                val res = YoseiWire.parseUnlockResult(msg) ?: return
                if (res.ok) {
                    Log.i(TAG, "Mac unlock succeeded (nextVersion=${res.version})")
                    val newKeyB64 = res.keyBase64
                    if (!newKeyB64.isNullOrBlank() && res.version > 0 && unlockStore != null) {
                        val keyBytes = try {
                            Base64.decode(newKeyB64, Base64.DEFAULT)
                        } catch (_: Exception) {
                            ByteArray(0)
                        }
                        if (keyBytes.isNotEmpty()) {
                            scope.launch(Dispatchers.IO) {
                                unlockStore.saveUnlockToken(macKeyB64, keyBytes, res.version)
                            }
                        }
                    }
                    _unlockState.value = _unlockState.value.copy(
                        phase = MacUnlockPhase.UNLOCKED,
                        lastError = null
                    )
                } else {
                    Log.w(TAG, "Mac unlock refused/failed: why=${res.why}")
                    val invalidateLocal = res.why in setOf("wrongKey", "badSignature", "passwordChanged", "notSetUp")
                    if (invalidateLocal && unlockStore != null) {
                        scope.launch(Dispatchers.IO) {
                            unlockStore.clearUnlockCredential(macKeyB64)
                        }
                    }
                    _unlockState.value = _unlockState.value.copy(
                        macSetUp = if (res.why in setOf("passwordChanged", "notSetUp")) false else _unlockState.value.macSetUp,
                        localCredentialReady = if (invalidateLocal) false else _unlockState.value.localCredentialReady,
                        phase = MacUnlockPhase.FAILED,
                        lastError = res.why ?: "unknown",
                        lastErrorSeq = unlockErrorSeq.incrementAndGet()
                    )
                }
            }

            "awayResult" -> {
                val res = YoseiWire.parseUnlockResult(msg) ?: return
                if (res.ok) {
                    sendControl(YoseiWire.buildUnlockHelloControl())
                } else {
                    Log.w(TAG, "Mac unlock away toggle refused: why=${res.why}")
                    _unlockState.value = _unlockState.value.copy(
                        lastError = res.why ?: "unknown",
                        lastErrorSeq = unlockErrorSeq.incrementAndGet()
                    )
                }
            }
        }
    }

    private fun maybeScheduleAutoUnlock(gen: Long, state: MacUnlockSessionState) {
        if (!autoUnlockEnabled) return
        if (!state.locked || !state.isConfigured) return
        if (state.hostWhy != null) return
        if (autoUnlockAttemptedForLockCycle) return
        if (state.phase == MacUnlockPhase.UNLOCKING || state.phase == MacUnlockPhase.SETTING_UP) return

        autoUnlockAttemptedForLockCycle = true
        autoUnlockDelayJob?.cancel()
        autoUnlockDelayJob = scope.launch(Dispatchers.IO) {
            // Brief settle delay so Mac's lock screen password field finishes waking/focusing
            delay(350L)
            if (sessionGen.get() != gen || !isAuthenticated) return@launch
            val latest = _unlockState.value
            if (!latest.locked || !latest.isConfigured || latest.hostWhy != null) return@launch
            Log.i(TAG, "Mac lock screen detected; triggering automatic unlock/1 challenge")
            _unlockState.value = latest.copy(phase = MacUnlockPhase.UNLOCKING, lastError = null)
            sendControl(YoseiWire.buildUnlockBeginControl())
        }
    }

    private fun dispatchClipboardItem(item: YoseiWire.DecodedClipboardItem) {
        when (item.type) {
            YoseiWire.CLIPBOARD_TEXT -> {
                val text = String(item.data, Charsets.UTF_8)
                Log.i(TAG, "Clipboard received from Mac: text (${text.length} chars)")
                callbacks.onClipboardText(text)
            }
            YoseiWire.CLIPBOARD_IMAGE -> {
                Log.i(TAG, "Clipboard received from Mac: image '${item.name}' (${item.data.size} bytes)")
                callbacks.onClipboardImage(item.data)
            }
        }
    }

    private fun parseAppsList(json: JSONObject) {
        val raw = json.optString("msg", "")
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val iconB64 = o.optString("icon", "")
                    val bmp = if (iconB64.isNotBlank()) {
                        try {
                            val b = Base64.decode(iconB64, Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(b, 0, b.size)
                        } catch (_: Exception) {
                            null
                        }
                    } else null
                    add(
                        MacAppItem(
                            bundleId = o.optString("bundle", ""),
                            name = o.optString("name", "App"),
                            icon = bmp,
                            isFront = o.optBoolean("front", false)
                        )
                    )
                }
            }
            _macApps.value = list
        } catch (_: Exception) {
        }
    }

    private fun parseWindowsList(json: JSONObject) {
        val raw = json.optString("msg", "")
        if (raw.isBlank()) return
        try {
            val arr = JSONArray(raw)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        MacWindowItem(
                            id = o.optInt("id", i),
                            title = o.optString("title", "Window").ifBlank { o.optString("bundle", "Window") },
                            bundleId = o.optString("bundle", ""),
                            minimized = o.optBoolean("minimized", false),
                            elsewhere = o.optBoolean("elsewhere", false),
                            front = o.optBoolean("front", false)
                        )
                    )
                }
            }
            _macWindows.value = list
        } catch (_: Exception) {
        }
    }

    private fun parseAgentUpdate(json: JSONObject) {
        val msg = json.optString("msg", "")
        val agentName = json.optString("agent", "")
        val tint = json.optString("tint", "ochre")
        val kind = json.optString("kind", "")

        // Try parsing JSON array of AgentPresence items if provided in msg
        if (msg.startsWith("[")) {
            try {
                val arr = JSONArray(msg)
                val items = buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(
                            AgentPresenceItem(
                                id = o.optString("id", "$i"),
                                title = o.optString("title", "Agent"),
                                task = o.optString("task", ""),
                                tint = o.optString("tint", "ochre")
                            )
                        )
                    }
                }
                _agentState.value = _agentState.value.copy(activeAgents = items)
                return
            } catch (_: Exception) {
            }
        }

        if (agentName.isNotBlank() || msg.isNotBlank()) {
            val id = agentName.ifBlank { "default" }
            val current = _agentState.value.activeAgents.filterNot { it.id == id }.toMutableList()
            if (kind != "stop" && kind != "idle" && msg.isNotBlank()) {
                current.add(
                    0,
                    AgentPresenceItem(
                        id = id,
                        title = agentName.ifBlank { "AI Agent" },
                        task = msg,
                        tint = tint,
                        paused = kind == "pause"
                    )
                )
            }
            _agentState.value = _agentState.value.copy(activeAgents = current)
            if (msg.isNotBlank()) appendAgentLog(agentName.ifBlank { "Agent" }, msg)
        }
    }

    private fun appendAgentLog(agent: String, message: String) {
        val next = (listOf(AgentLogItem(System.currentTimeMillis(), agent, message)) + _agentState.value.logs)
            .take(40)
        _agentState.value = _agentState.value.copy(logs = next)
    }

    private fun sendHello(cfg: DisplayConfig) {
        val hello = YoseiWire.buildHelloControl(
            widthPoints = cfg.widthPoints,
            heightPoints = cfg.heightPoints,
            scale = cfg.scale,
            hz = cfg.hz,
            deviceName = deviceName,
            modelName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            beside = cfg.beside,
            audioEnabled = cfg.audioEnabled,
            udpEnabled = cfg.udpEnabled,
            qualityMode = cfg.qualityMode,
            sessionMode = cfg.sessionMode
        )
        sendControl(hello)
    }

    private data class OpenedTcpSocket(
        val socket: Socket,
        val resolvedHost: String,
        val tcpBridgePort: Int
    )

    private fun startPingLoop(gen: Long) {
        pingJob?.cancel()
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && isAuthenticated && sessionGen.get() == gen) {
                val t0 = System.nanoTime() / 1000L
                sendControl(YoseiWire.buildPingControl(t0))
                delay(2000L)
            }
        }
    }

    private fun openTcpWithFailover(
        primaryHost: String,
        fallbackTailscaleHost: String,
        port: Int
    ): OpenedTcpSocket {
        val primaryIsTs = BuiltInTailnetManager.isTailscaleAddress(primaryHost)
        if (primaryIsTs) {
            return openTailscaleTcpSocket(primaryHost, port)
        }

        // Try direct LAN socket first (shorter timeout when a Tailscale fallback exists)
        val lanTimeoutMs = if (fallbackTailscaleHost.isNotBlank()) 2400 else 6000
        try {
            val sock = Socket().apply {
                tcpNoDelay = true
                keepAlive = true
                connect(InetSocketAddress(primaryHost, port), lanTimeoutMs)
            }
            return OpenedTcpSocket(sock, primaryHost, -1)
        } catch (lanErr: Exception) {
            if (fallbackTailscaleHost.isBlank() || fallbackTailscaleHost == primaryHost) {
                throw lanErr
            }
            Log.i(TAG, "LAN $primaryHost:$port unreachable (${lanErr.message}); failing over to Tailscale $fallbackTailscaleHost:$port")
            return openTailscaleTcpSocket(fallbackTailscaleHost, port)
        }
    }

    private fun openTailscaleTcpSocket(tsHost: String, port: Int): OpenedTcpSocket {
        val tm = tailnetManager
        if (tm != null && tm.status.value.state == BuiltInTailnetState.STARTING && tm.status.value.systemTailscaleIp.isBlank()) {
            val deadline = System.currentTimeMillis() + 6000L
            while (tm.status.value.state == BuiltInTailnetState.STARTING &&
                System.currentTimeMillis() < deadline &&
                !Thread.currentThread().isInterrupted
            ) {
                try {
                    Thread.sleep(150L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        if (tm != null && tm.status.value.state == BuiltInTailnetState.RUNNING) {
            val bridge = tm.openTcpBridgeDetailed(tsHost, port)
            if (bridge.localPort > 0) {
                try {
                    val sock = Socket().apply {
                        tcpNoDelay = true
                        keepAlive = true
                        connect(InetSocketAddress("127.0.0.1", bridge.localPort), 8000)
                    }
                    return OpenedTcpSocket(sock, tsHost, bridge.localPort)
                } catch (e: Exception) {
                    tm.closeTcpBridge(bridge.localPort)
                    throw e
                }
            }
            // Only fall back to system socket when an actual system Tailscale VPN interface is active.
            // Otherwise, report the exact tsnet dial failure immediately (e.g., connection refused).
            if (tm.status.value.systemTailscaleIp.isBlank()) {
                throw IOException(BuiltInTailnetManager.formatBridgeFailureMessage(tsHost, port, bridge.error))
            }
            Log.i(TAG, "Built-in tsnet bridge failed (${bridge.error}); trying system Tailscale VPN socket to $tsHost:$port")
        }
        // Fallback to system Tailscale VPN socket if built-in tsnet is not running
        val sock = Socket().apply {
            tcpNoDelay = true
            keepAlive = true
            connect(InetSocketAddress(tsHost, port), 8000)
        }
        return OpenedTcpSocket(sock, tsHost, -1)
    }

    private fun startUdpPath(
        udpPort: Int,
        token: Int,
        datagramSecret: ByteArray,
        downlinkProof: Boolean = false
    ) {
        val tm = tailnetManager
        if (_usingBuiltInTailnet.value && tm != null && tm.status.value.state == BuiltInTailnetState.RUNNING) {
            if (activeUdpBridgePort > 0) {
                tm.closeUdpBridge(activeUdpBridgePort)
                activeUdpBridgePort = -1
            }
            val localUdpPort = tm.openUdpBridge(currentHost, udpPort)
            if (localUdpPort > 0) {
                activeUdpBridgePort = localUdpPort
                udpTransport.start(
                    host = "127.0.0.1",
                    udpPort = localUdpPort,
                    datagramSecret = datagramSecret,
                    sessionToken = token,
                    downlinkProof = downlinkProof
                )
                return
            }
        }
        udpTransport.start(
            host = currentHost,
            udpPort = udpPort,
            datagramSecret = datagramSecret,
            sessionToken = token,
            downlinkProof = downlinkProof
        )
    }

    private fun cleanupSocket(expectedGen: Long? = null) {
        val sockToClose: Socket?
        val queueToWake: LinkedBlockingQueue<ByteArray>?
        val udpBridgeToClose: Int
        val tcpBridgeToClose: Int
        synchronized(stateLock) {
            if (expectedGen != null && sessionGen.get() != expectedGen) {
                return
            }
            pairingFallbackJob?.cancel()
            pairingFallbackJob = null
            autoUnlockDelayJob?.cancel()
            autoUnlockDelayJob = null
            pingJob?.cancel()
            pingJob = null
            queueToWake = activeOutboundQueue
            activeOutboundQueue = null
            writerJob?.cancel()
            writerJob = null
            readerJob?.cancel()
            readerJob = null
            sockToClose = socket
            socket = null
            sendCipher = null
            splitResult = null
            activeCPace = null
            padEnabledOnHost = false
            udpBridgeToClose = activeUdpBridgePort
            activeUdpBridgePort = -1
            tcpBridgeToClose = activeTcpBridgePort
            activeTcpBridgePort = -1
        }
        if (queueToWake != null) {
            queueToWake.clear()
            queueToWake.offer(POISON_PILL)
        }
        udpTransport.stop()
        synchronized(videoDispatchLock) {
            videoGate.reset()
            lastKeyframeAskMs = 0L
        }
        val tm = tailnetManager
        if (udpBridgeToClose > 0) {
            tm?.closeUdpBridge(udpBridgeToClose)
        }
        if (tcpBridgeToClose > 0) {
            tm?.closeTcpBridge(tcpBridgeToClose)
        }
        _usingBuiltInTailnet.value = false
        autoUnlockAttemptedForLockCycle = false
        pendingEnableAwayAfterSetup = false
        _unlockState.value = MacUnlockSessionState()
        clipboardTransfer.reset()
        try {
            sockToClose?.close()
        } catch (_: Exception) {
        }
    }

    private fun dispatchVideoFrame(source: VideoPath, frame: YoseiWire.DecodedVideoFrame) {
        var askKeyframe = false
        synchronized(videoDispatchLock) {
            val prev = videoPath.value
            if (videoGate.accept(source, frame)) {
                if (prev != source) {
                    Log.i(TAG, "Video transport: $source on keyframe")
                    if (prev == VideoPath.UDP && source == VideoPath.TCP) {
                        udpTransport.resetVideoReassembler()
                    }
                }
                // This just enqueues decoder input. Keep its order consistent
                // with the gate even when both receive threads deliver at once.
                callbacks.onVideoFrame(frame)
            } else if (!frame.keyframe && (prev == null || (prev == VideoPath.TCP && source == VideoPath.UDP))) {
                val now = System.currentTimeMillis()
                if (now - lastKeyframeAskMs > 800L) {
                    lastKeyframeAskMs = now
                    askKeyframe = true
                }
            }
        }
        if (askKeyframe) {
            requestKeyframe()
        }
    }

    companion object {
        private const val TAG = "YoseiSession"
        private val POISON_PILL = ByteArray(0)
    }
}
