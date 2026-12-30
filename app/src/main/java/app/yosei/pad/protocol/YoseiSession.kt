package app.yosei.pad.protocol

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Base64
import android.util.Log
import app.yosei.pad.crypto.CPace255Viewer
import app.yosei.pad.crypto.Curve25519
import app.yosei.pad.crypto.MacUnlockStore
import app.yosei.pad.crypto.NoiseSplitResult
import app.yosei.pad.crypto.NoiseXXInitiator
import app.yosei.pad.crypto.PairingStore
import app.yosei.pad.input.GamepadSnapshot
import app.yosei.pad.media.VideoStats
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
    val screenStartAtMs: Long? = null,
    val localPeer: Boolean = false,
    val systemVpnOnly: Boolean = false,
    val pairedKey: String? = null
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
    data class Error(val message: String, val checks: ConnectionChecks? = null) : SessionState()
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
    val front: Boolean = false,
    val targeted: Boolean = false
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
) {
    internal fun hello(deviceName: String, modelName: String): JSONObject = YoseiWire.buildHelloControl(
        widthPoints, heightPoints, scale, hz, deviceName, modelName, beside,
        audioEnabled, udpEnabled, qualityMode, sessionMode
    )

    internal fun canvas(): JSONObject = YoseiWire.buildCanvasControl(widthPoints, heightPoints, scale, hz)
}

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
    fun onStillPicture(picture: StillPicture) {}
    fun visibleVideoStats(): VideoStats? = null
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
    wallpaperRoot: () -> java.io.File,
    wallpaperImportRoot: () -> java.io.File? = { null },
    previewsEnabled: Boolean,
    private val unlockStore: MacUnlockStore? = null,
    private val pictureSupport: () -> ViewerPictureSupport = { ViewerPictureSupport() },
    private val systemVpn: () -> android.net.Network? = { null }
) {
    private val _state = MutableStateFlow<SessionState>(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val _cursor = MutableStateFlow(RemoteCursorState())
    val cursor: StateFlow<RemoteCursorState> = _cursor.asStateFlow()

    private val _macApps = MutableStateFlow<List<MacAppItem>>(emptyList())
    val macApps: StateFlow<List<MacAppItem>> = _macApps.asStateFlow()

    private val _macWindows = MutableStateFlow<List<MacWindowItem>>(emptyList())
    val macWindows: StateFlow<List<MacWindowItem>> = _macWindows.asStateFlow()
    private val _readingWindows = MutableStateFlow(false)
    val readingWindows = _readingWindows.asStateFlow()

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

    private var activeUdpBridgePort: Int = -1
    @Volatile private var activeIsTailscale: Boolean = false
    private var boundVpn: android.net.Network? = null
    private val videoDispatchLock = Any()
    private val videoGate = VideoFrameGate()
    @Volatile private var lastAcceptedVideoMs = Long.MIN_VALUE
    internal val videoPath = videoGate.path

    @Volatile private var peerTakesClipboardChunks: Boolean = true
    private val clipboardTransfer = ClipboardTransferEngine(
        sendFrame = { frame -> enqueuePlaintext(frame) },
        onItemReceived = { item -> dispatchClipboardItem(item) }
    )

    private val udpTransport = YoseiUdpTransport(
        scope = scope,
        onVideoFrame = { frame -> dispatchVideoFrame(VideoPath.UDP, frame) },
        onAudioPacket = { pkt -> callbacks.onAudioPacket(pkt) }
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
    @Volatile private var writer: SessionWriter? = null
    val desktopFeatures = MacDesktopFeatures(
        stateLock, scope, wallpaperRoot, previewsEnabled,
        trace = { Log.d(TAG, "Test30 $it") },
        importRoot = wallpaperImportRoot
    ) { gen, json ->
        val target = writer
        if (sessionGen.get() != gen || !isAuthenticated || target == null) false
        else if (json.optString("t") == "wantWallpaper") target.enqueueOptional(YoseiWire.encodeControl(json))
        else target.enqueue(YoseiWire.encodeControl(json))
    }
    @Volatile private var nativeViewerGen = -1L
    internal val nativeTouch = NativeTouchChannel(
        lock = stateLock,
        current = { gen -> sessionGen.get() == gen && isAuthenticated && !intentionalDisconnect &&
            currentDisplayConfig?.sessionMode == SessionMode.DESKTOP && writer != null },
        send = ::sendNativeInput,
        trace = { Log.i(TAG, "Test30 $it") },
        orderLock = inputOrderLock,
        retireMotion = {
            udpTransport.retireFingerMotion()
            writer?.retireFingerMotion()
        }
    )
    private var bitrateTrial: SessionBitrateTrial? = null
    @Volatile private var receiver = ViewerPictureSupport()
    private var handoff: InitialDesktopHandoff? = null
    @Volatile private var lastInteractionMs = Long.MIN_VALUE
    @Volatile private var contactDown = false
    @Volatile private var overlayOpen = false
    @Volatile private var windowFocused = true
    @Volatile private var lastInputUs = Long.MIN_VALUE
    @Volatile private var closingWriter: Job? = null

    internal val awayCheck = AwayCheck(
        scope = scope,
        idle = { _state.value is SessionState.Idle || _state.value is SessionState.Error },
        paired = { key -> pairingStore.listPairedMacs().singleOrNull { it.keyBase64 == key } },
        tailnet = tailnetManager,
        systemVpn = systemVpn
    )
    private var pingJob: Job? = null
    internal val checks = SessionChecks(
        lock = stateLock,
        current = {
            desktopFeatures.state.value.takeIf {
                it.generation == sessionGen.get() && isAuthenticated && !intentionalDisconnect &&
                    (_state.value as? SessionState.Connected)?.sessionMode == SessionMode.DESKTOP && writer != null
            }
        },
        resizing = { desktopFeatures.wallpaper.view.value.localResize || displayPlan?.awaitingRestore == true },
        enqueue = { writer?.enqueueOptional(YoseiWire.encodeControl(it)) == true }
    )
    private var pairingFallbackJob: Job? = null

    @Volatile private var lastTcpParamSets: List<ByteArray> = emptyList()
    @Volatile private var splitResult: NoiseSplitResult? = null
    @Volatile private var activeCPace: CPace255Viewer? = null
    @Volatile private var pairingAttempt: Int = 1
    @Volatile private var currentHost: String = ""
    @Volatile private var currentPort: Int = YoseiWire.DEFAULT_PORT
    @Volatile private var currentMacName: String = "Mac"
    @Volatile private var currentDisplayConfig: DisplayConfig? = null
    @Volatile internal var displayPlan: SessionDisplayPlan? = null
        private set
    private var pairedDisplays: Map<String, PictureDisplay> = emptyMap()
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
        fallbackTailscaleHost: String = "",
        savedDisplays: Map<String, PictureDisplay> = emptyMap(),
        discovered: Boolean = false,
        privateVpnKey: String? = null
    ) {
        disconnect()
        val myGen = sessionGen.incrementAndGet()
        intentionalDisconnect = false
        currentHost = host
        currentPort = port
        currentMacName = displayName
        currentDisplayConfig = displayConfig
        pairedDisplays = savedDisplays.toMap()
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
        _edgeState.value = SystemEdgeState()
        _macTextFieldFocused.value = false
        _screensBeside.value = displayConfig.beside
        _agentState.value = AgentSessionState()

        val tStart = System.currentTimeMillis()
        val netLabel = when {
            privateVpnKey != null -> "专用 VPN"
            host == "10.0.2.2" || host == "127.0.0.1" -> "USB / 本地"
            BuiltInTailnetManager.isTailscaleAddress(host) -> "Tailscale"
            else -> "在此网络上"
        }
        var progress = ConnectionProgress(
            hostName = displayName,
            hostAddress = host,
            networkLabel = netLabel,
            systemVpnOnly = privateVpnKey != null,
            pairedKey = privateVpnKey,
            sessionMode = displayConfig.sessionMode,
            startedAtMs = tStart
        )
        _state.value = SessionState.Connecting(displayName, progress)

        val job = scope.launch(Dispatchers.IO) {
            var localSock: Socket? = null
            var localWriter: SessionWriter? = null
            try {
                // Do not let a new hello overtake the previous connection's final bye.
                closingWriter?.join()
                if (!isActive || sessionGen.get() != myGen) return@launch
                // Explicit system VPN and automatic LAN/Tailscale are separate choices.
                val opened = if (privateVpnKey != null) {
                    openSystemVpn(host, port, myGen)
                } else openTcpWithFailover(
                    primaryHost = host,
                    fallbackTailscaleHost = fallbackTailscaleHost,
                    port = port
                )
                localSock = opened.socket
                val resolvedHost = opened.resolvedHost
                val usedBuiltInTsnet = opened.tcpBridgePort > 0
                val capabilities = pictureSupport()
                synchronized(stateLock) {
                    if (!isActive || sessionGen.get() != myGen) return@launch
                    socket = localSock
                    boundVpn = opened.vpn
                    receiver = capabilities
                    currentHost = resolvedHost
                    activeIsTailscale = BuiltInTailnetManager.isTailscaleAddress(resolvedHost) || usedBuiltInTsnet
                    _usingBuiltInTailnet.value = usedBuiltInTsnet
                }

                val finalNetLabel = when {
                    opened.vpn != null -> "专用 VPN"
                    usedBuiltInTsnet -> "内置 Tailscale"
                    activeIsTailscale -> "Tailscale"
                    resolvedHost == "10.0.2.2" || resolvedHost == "127.0.0.1" -> "USB / 本地"
                    else -> "在此网络上"
                }
                val tTcpDone = System.currentTimeMillis()
                progress = progress.copy(
                    hostAddress = resolvedHost,
                    networkLabel = finalNetLabel,
                    localPeer = !usedBuiltInTsnet && opened.socket.inetAddress.let {
                        it.isSiteLocalAddress || it.isLinkLocalAddress
                    },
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
                synchronized(stateLock) {
                    if (sessionGen.get() != myGen) return@launch
                    currentMacName = hostPayload.optString("name", displayName).ifBlank { displayName }
                    peerTakesClipboardChunks = hostPayload.optBoolean("clipboardChunks", true)
                }
                if (!isActive || sessionGen.get() != myGen) return@launch
                val knowsHost = pairingStore.isHostPaired(hostStaticKey)
                if (privateVpnKey != null && !acceptsPrivateRoute(
                        privateVpnKey, Base64.encodeToString(hostStaticKey, Base64.NO_WRAP), knowsHost
                    )
                ) throw IOException("VPN 地址对应的 Mac 与所选配对不符，请检查这台 Mac 的地址。")
                Log.i(TAG, "Noise msg2 OK from '$currentMacName' (knowsHost=$knowsHost, privateVPN=${activeIsTailscale || opened.vpn != null}, tsnet=$usedBuiltInTsnet, clipChunks=$peerTakesClipboardChunks)")

                val viewerPayload = YoseiWire.buildHandshakePayload(
                    deviceName = deviceName,
                    knowsHost = knowsHost,
                    privateVPN = activeIsTailscale || opened.vpn != null
                )
                val (msg3, split) = noise.writeMessage3(viewerPayload)
                YoseiWire.writeFrame(output, YoseiWire.encodeHandshakeFrame(msg3))

                if (!isActive || sessionGen.get() != myGen) return@launch

                val tEncDone = System.currentTimeMillis()
                progress = progress.copy(
                    hostName = currentMacName,
                    pairedKey = if (knowsHost) Base64.encodeToString(hostStaticKey, Base64.NO_WRAP) else null,
                    encryptedDoneMs = (tEncDone - tTcpDone).coerceAtLeast(0L),
                    screenStartAtMs = tEncDone
                )
                synchronized(stateLock) {
                    if (!isActive || sessionGen.get() != myGen) return@launch
                    lastProgress = progress
                    _state.value = SessionState.Connecting(currentMacName, progress)
                    splitResult = split
                    // Socket ownership passes to this writer until it closes, even
                    // after a newer session has replaced all the shared fields.
                    val outbound = SessionWriter(localSock, output, split.sendCipher)
                    localWriter = outbound
                    writer = outbound
                    if (displayConfig.sessionMode == SessionMode.DESKTOP) {
                        handoff = createHandoff(myGen, outbound)
                        if (displayConfig.beside) handoff?.stop("beside")
                    }
                    // Early hostInfo is harmless. Bind tuning to this writer and only send after auth.
                    if (displayConfig.sessionMode == SessionMode.DESKTOP) {
                        bitrateTrial = SessionBitrateTrial(
                            setRecoveryHz = udpTransport::setRecoveryHz,
                            udpEnabled = displayConfig.udpEnabled,
                            beginTransition = { nowUs, hz, reason ->
                                udpTransport.beginVideoTransition(nowUs)
                                Log.i(TAG, "Test30 video transition: reason=$reason canvasHz=$hz")
                            }
                        ) { control ->
                            val queued = sessionGen.get() == myGen && isAuthenticated &&
                                outbound.enqueue(YoseiWire.encodeControl(control))
                            if (control.optString("t") == "tune") {
                                Log.i(TAG, "Test30 tune: queued=$queued kbps=${control.optInt("kbps", 0)} " +
                                    "maxFps=${control.optInt("fps", 0)} kind=${control.optString("kind", "auto")} " +
                                    "color=${control.optString("msg", "auto")}")
                            }
                            queued
                        }
                    }
                    socket = null
                }

                while (true) {
                    val encFrame = YoseiWire.readFrame(input)
                    // On local shutdown drain the peer's final bytes until EOF or
                    // the writer's deadline. Never dispatch them into a new session.
                    if (sessionGen.get() != myGen) continue
                    if (!isActive) break
                    val plain = split.recvCipher.decrypt(encFrame)
                    if (plain.isEmpty()) continue
                    if (!handleDecryptedMessage(plain, myGen)) break
                }
            } catch (e: Exception) {
                if (sessionGen.get() != myGen || intentionalDisconnect) {
                    Log.i(TAG, "Local disconnect: reader ended (${e.javaClass.simpleName})")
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
                        synchronized(stateLock) {
                            if (sessionGen.get() == myGen) {
                                val checks = ConnectionChecks(
                                    port, discovered, progress.connectedDoneMs != null, progress.encryptedDoneMs != null,
                                    isAuthenticated, desktopFeatures.state.value.framePresented, displayConfig.sessionMode
                                )
                                _state.value = SessionState.Error(msg, checks)
                            }
                        }
                    }
                }
            } finally {
                // Never cancel an attached tsnet bridge by port here. Closing this
                // specific socket makes Go finish io.Copy and release its own bridge.
                localWriter?.readerFinished()
                if (localWriter == null) {
                    try { localSock?.close() } catch (e: IOException) {
                        Log.w(TAG, "Handshake socket close failed", e)
                    }
                }
                cleanupSocket(expectedGen = myGen)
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

    internal fun submitCanvas(plan: SessionDisplayPlan, config: DisplayConfig, settled: Boolean = false): Boolean =
        synchronized(stateLock) {
            val prev = currentDisplayConfig ?: return@synchronized false
            val out = writer ?: return@synchronized false
            if (!isAuthenticated || displayPlan !== plan || prev.sessionMode != SessionMode.DESKTOP ||
                config.sessionMode != prev.sessionMode
            ) return@synchronized false
            plan.submit(config, settled) { next ->
                val resized = prev.widthPoints != next.widthPoints || prev.heightPoints != next.heightPoints ||
                    prev.scale != next.scale
                if (resized || prev.beside != next.beside) nativeTouch.cancel()
                val canvas = next.canvas()
                if (!out.enqueue(YoseiWire.encodeControl(canvas))) return@submit false
                if (!InitialDesktopHandoff.accepts(next)) handoff?.stop("mode")
                else if (resized) handoff?.stop("size-changed")
                if (prev.hz != next.hz || prev.udpEnabled != next.udpEnabled) {
                    lastInputUs = Long.MIN_VALUE
                    udpTransport.resetRecoveryEvidence()
                }
                // A size-only edit cannot reset the active per-route data mode.
                currentDisplayConfig = next.copy(qualityMode = prev.qualityMode)
                traceDisplayRequest(next, "canvas")
                bitrateTrial?.onCanvas(next.hz, next.udpEnabled)
                if (resized) desktopFeatures.wallpaper.canvas(
                    next.widthPoints, next.heightPoints, callbacks.visibleVideoStats(), canvas.getInt("scale")
                ) else if (prev.hz != next.hz) desktopFeatures.wallpaper.refreshRateChanged()
                true
            }
        }

    internal fun rebaseDisplay(plan: SessionDisplayPlan) = synchronized(stateLock) {
        if (displayPlan !== plan) return@synchronized
        val actual = desktopFeatures.state.value.display ?: return@synchronized
        if (actual.scale != plan.initial.scale.toInt()) return@synchronized
        plan.rebase(actual)
        currentDisplayConfig = currentDisplayConfig?.copy(widthPoints = actual.width, heightPoints = actual.height)
    }

    internal fun desktopVideoReady() {
        synchronized(stateLock) {
            val cfg = currentDisplayConfig ?: return
            if (isAuthenticated && cfg.sessionMode == SessionMode.DESKTOP && videoPath.value != null) {
                bitrateTrial?.onVideoReady(cfg.hz)
                handoff?.ready()
            }
        }
    }

    private fun resetInputOrder() {
        synchronized(inputOrderLock) {
            nextInputSeq = 0L
            lastReliableInputSeq = 0L
        }
    }

    // Mac 3500 InputOrder: UDP requires received >= r and applied < q.
    // TCP without r always applies. TCP *with* r discards superseded snapshots
    // (0x33edd0) while still advancing received. A hold/move must never create
    // a new dependency for later UDP motion. Only real edges advance the fence.
    private fun sendNativeInput(json: JSONObject, route: NativeRoute): Long = synchronized(inputOrderLock) {
        val target = writer ?: return@synchronized -1L
        if (!isAuthenticated) return@synchronized -1L
        val q = ++nextInputSeq
        json.put("q", q)
        if (route == NativeRoute.EDGE) {
            udpTransport.retireFingerMotion()
            val terminal = json.getString("msg").isEmpty()
            if (!target.enqueue(YoseiWire.encodeControl(json), touchEnd = terminal, touchSeq = q)) {
                return@synchronized -1L
            }
            lastReliableInputSeq = q
            return@synchronized q
        }
        json.put("r", lastReliableInputSeq)
        if (route != NativeRoute.REFRESH && udpTransport.sendInputDatagram(json)) {
            if (route == NativeRoute.PROTECTED_MOTION) {
                // Mac 3500 (+3cea8c/+33eda8): both transports compare q
                // against applied for a packet WITH r. The first copy wins.
                // Preserve q, r, ts and msg exactly. Never create a new fence.
                target.enqueueFingerCopy(YoseiWire.encodeControl(json))
            }
            return@synchronized q
        }
        // Also the fallback when the datagram queue is saturated.
        if (target.enqueueFingerMotion(YoseiWire.encodeControl(json))) q else -1L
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
            if (writer?.enqueue(YoseiWire.wrapControlBytes(stamped)) == true && !allowUdp) {
                lastInputUs = System.nanoTime() / 1000L
            }
        }
    }

    fun sendControl(json: JSONObject) {
        if (!isAuthenticated) return
        val t = json.optString("t", "")
        when {
            t == "spaces" -> {
                // The gesture still travels on the ordered stream. Only local
                // UDP retry deadlines change, never the host's tune or cadence.
                val target = writer ?: return
                if (target.enqueue(YoseiWire.encodeControl(json))) {
                    val nowUs = System.nanoTime() / 1000L
                    if (writer === target && udpActive.value && videoPath.value == VideoPath.UDP &&
                        callbacks.visibleVideoStats() != null
                    ) {
                        val phase = json.optString("kind", "")
                        if (phase != "cancel") lastInputUs = nowUs
                        udpTransport.noteSwipe(phase, nowUs)
                    }
                }
            }
            t == "hello" || t == "keys" -> {
                synchronized(inputOrderLock) {
                    nextInputSeq = 0L
                    lastReliableInputSeq = 0L
                    enqueuePlaintext(YoseiWire.encodeControl(json))
                }
            }
            YoseiWire.isOrderedInputControlType(t) -> {
                // Serialize only real button downs with automatic raise. Never
                // take stateLock under inputOrderLock or on a pointer move.
                if (t == "pointer" && json.opt("kind") == "down") {
                    synchronized(stateLock) { handoff?.pointerDown() }
                }
                synchronized(inputOrderLock) {
                    val q = ++nextInputSeq
                    lastReliableInputSeq = q
                    json.put("q", q)
                    val touchEnd = t == "fingers" && json.opt("msg") == ""
                    if (writer?.enqueue(YoseiWire.encodeControl(json), touchEnd) == true &&
                        (t == "scroll" || t == "magnify" || t == "pointer")
                    ) lastInputUs = System.nanoTime() / 1000L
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

    internal fun releaseGamepad() {
        if (isAuthenticated && padEnabledOnHost) sendGamepadState(GamepadSnapshot())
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
     * after the encoded item or its final chunk acknowledgement.
     */
    fun sendOrderedPasteCommand() {
        if (!isAuthenticated) return
        sendControl(YoseiWire.buildKeyControl(app.yosei.pad.input.MacKeyMap.KVK_V, down = true, mods = app.yosei.pad.input.MacKeyMap.MOD_COMMAND))
        sendControl(YoseiWire.buildKeyControl(app.yosei.pad.input.MacKeyMap.KVK_V, down = false, mods = app.yosei.pad.input.MacKeyMap.MOD_COMMAND))
    }

    /** Payload preparation runs on IO. Bind both the data and its eventual paste to this connection. */
    internal fun sendPreparedClip(gen: Long, item: ByteArray, onComplete: (() -> Unit)?): Boolean =
        synchronized(stateLock) {
            if (!isAuthenticated || writer == null || sessionGen.get() != gen ||
                item.size !in 5..YoseiWire.CLIPBOARD_MAX_TOTAL_BYTES ||
                item[0] != YoseiWire.TAG_CLIPBOARD_ITEM ||
                (item[1] != YoseiWire.CLIPBOARD_TEXT && item[1] != YoseiWire.CLIPBOARD_IMAGE) ||
                (!peerTakesClipboardChunks && item.size > 32 * 1024 * 1024 - 16)
            ) return@synchronized false
            clipboardTransfer.enqueueOutgoing(item, peerTakesClipboardChunks) {
                if (isAuthenticated && sessionGen.get() == gen) onComplete?.invoke()
            }
            true
        }

    private fun createHandoff(gen: Long, outbound: SessionWriter): InitialDesktopHandoff {
        fun active() = sessionGen.get() == gen && writer === outbound && isAuthenticated &&
            _state.value is SessionState.Connected && currentDisplayConfig?.let(InitialDesktopHandoff::accepts) == true
        return InitialDesktopHandoff(
            now = { System.nanoTime() / 1_000_000L },
            lastInput = { maxOf(lastInteractionMs, lastInputUs / 1_000L) },
            inputBusy = { contactDown || overlayOpen || !windowFocused },
            schedule = { ms, action ->
                scope.launch(Dispatchers.Default) {
                    delay(ms)
                    synchronized(stateLock) {
                        if (isActive && active()) action()
                    }
                }
            },
            send = { control ->
                active() && !_unlockState.value.locked && videoPath.value != null &&
                    callbacks.visibleVideoStats() != null &&
                    outbound.enqueueOptional(YoseiWire.encodeControl(control))
            },
            publish = { _macWindows.value = it },
            busy = { _readingWindows.value = it },
            trace = { Log.i(TAG, "Test30 handoff: $it") },
            lastVideoAt = { lastAcceptedVideoMs }
        )
    }

    private fun hasPicker() = handoff?.supported == true &&
        currentDisplayConfig?.let(InitialDesktopHandoff::accepts) == true

    internal fun noteInteraction() {
        lastInteractionMs = System.nanoTime() / 1_000_000L
    }

    // Written by Main. Publish idle time before releasing a hold. Never take
    // stateLock on MOVE or gate explicit window picker actions on these flags.
    internal fun handoffContact(down: Boolean) {
        if (!down) noteInteraction()
        contactDown = down
    }

    internal fun handoffOverlay(open: Boolean) {
        if (!open && overlayOpen) noteInteraction()
        overlayOpen = open
    }

    internal fun handoffFocus(focused: Boolean) {
        if (focused) noteInteraction()
        windowFocused = focused
        if (!focused) contactDown = false
    }

    internal fun suspendHandoff(reason: String) = synchronized(stateLock) { handoff?.stop(reason) }

    private fun refreshSessionApps(gen: Long) = synchronized(stateLock) {
        if (sessionGen.get() != gen || !isAuthenticated) return@synchronized
        if (hasPicker() && handoff?.deferAppWarmup() == true) return@synchronized
        requestAppsAndWindows()
    }

    private fun requestAppsAndWindows() {
        sendControl(YoseiWire.buildAppsListControl())
        if (synchronized(stateLock) { !hasPicker() }) sendControl(YoseiWire.buildWindowsListControl())
    }

    // Only 3497's private screen needs a picker in place of windows/bring (busy).
    // Keep the same bulk action for Beside and the old host path.
    internal fun openMacWindows(fromPanel: Boolean): Boolean = synchronized(stateLock) {
        val current = handoff
        if (current != null && hasPicker()) {
            noteInteraction()
            _macWindows.value = emptyList()
            current.openPicker()
            true
        } else if (fromPanel) {
            bringWindowHere(null)
            false
        } else {
            requestAppsAndWindows()
            true
        }
    }

    internal fun dismissMacWindows() = synchronized(stateLock) { handoff?.closePicker() }

    internal fun chooseMacWindow(item: MacWindowItem): Unit = synchronized(stateLock) {
        if (item.targeted) handoff?.choose(item)
        else if (!hasPicker() && _macWindows.value.any { it === item }) bringWindowHere(item.id)
    }

    fun activateMacApp(bundleId: String) {
        noteInteraction()
        synchronized(stateLock) { handoff?.manualWindow() }
        sendControl(YoseiWire.buildActivateAppControl(bundleId))
        val gen = sessionGen.get()
        scope.launch {
            delay(350L)
            if (sessionGen.get() == gen) sendControl(YoseiWire.buildAppsListControl())
        }
    }

    fun bringWindowHere(windowId: Int? = null) {
        noteInteraction()
        synchronized(stateLock) { handoff?.manualWindow() }
        sendControl(YoseiWire.buildBringWindowControl(windowId))
        val gen = sessionGen.get()
        scope.launch {
            delay(350L)
            if (sessionGen.get() == gen) sendControl(YoseiWire.buildWindowsListControl())
        }
    }

    fun setScreenMode(beside: Boolean) {
        synchronized(stateLock) {
            handoff?.stop("screen-mode")
            _screensBeside.value = beside
            currentDisplayConfig = currentDisplayConfig?.copy(beside = beside)
        }
        sendControl(YoseiWire.buildScreensControl(beside))
    }

    internal fun setPicture(gen: Long, mac: String, profile: PictureProfile) = synchronized(stateLock) {
        val cfg = currentDisplayConfig ?: return@synchronized
        if (gen != sessionGen.get() || !isAuthenticated || intentionalDisconnect ||
            cfg.sessionMode != SessionMode.DESKTOP || mac.isBlank() ||
            desktopFeatures.state.value.pictureKey != mac
        ) return@synchronized
        _lowDataActive.value = profile.mode == PictureMode.LOW
        currentDisplayConfig = cfg.copy(qualityMode = profile.dataMode)
        bitrateTrial?.setPicture(profile)
    }

    fun setQualityMode(mode: QualityMode) = synchronized(stateLock) {
        _lowDataActive.value = (mode == QualityMode.LOW_DATA)
        currentDisplayConfig = currentDisplayConfig?.copy(qualityMode = mode)
        bitrateTrial?.setQuality(mode) ?: sendControl(YoseiWire.buildVideoQualityControl(mode))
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
        noteInteraction()
        if (edge == "dock") synchronized(stateLock) { handoff?.manualEdge() }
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

    fun refreshDownlink() {
        if (isAuthenticated) udpTransport.refreshDownlink()
    }

    fun requestKeyframe() {
        enqueueKeyframeRequest()
    }

    private fun enqueueKeyframeRequest(
        udpLoss: Boolean = false, expected: SessionWriter? = writer,
        written: ((Long) -> Unit)? = null
    ): Boolean {
        val outbound = expected ?: return false
        if (!isAuthenticated) return false
        val queued = synchronized(videoDispatchLock) {
            if (writer !== outbound || !isAuthenticated || intentionalDisconnect) return@synchronized false
            videoGate.queueKeyframeRequest(System.nanoTime()) {
                val frame = YoseiWire.encodeControl(YoseiWire.buildKeyframeRequest(udpLoss))
                if (written != null) outbound.enqueueKeyframe(frame, written) else outbound.enqueue(frame)
            }
        }
        if (queued) udpTransport.clearLastRepair()
        return queued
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

    internal fun pendingDisconnect(): Job? = closingWriter

    fun disconnect() {
        awayCheck.stop()
        val nextGen = synchronized(stateLock) {
            nativeTouch.reset()
            intentionalDisconnect = true
            sessionGen.incrementAndGet()
        }
        cleanupSocket(expectedGen = nextGen, requestBye = true)
        resetInputOrder()
        _state.value = SessionState.Idle
    }

    private fun enqueuePlaintext(plain: ByteArray) {
        writer?.enqueue(plain)
    }

    private fun handleDecryptedMessage(plain: ByteArray, gen: Long): Boolean {
        if (sessionGen.get() != gen) return false
        // One complete, authenticated TCP message. The JPEG includes the original
        // type byte and a UInt16 length for its JSON only, not for the full frame.
        if (desktopFeatures.wallpaper.dispatchBinary(gen, plain)) return true
        when (plain[0]) {
            YoseiWire.TAG_AUTH -> return handleAuthMessage(plain, 1, plain.size - 1, gen)
            YoseiWire.TAG_VIDEO_PARAM_SETS -> {
                val sets = YoseiWire.decodeVideoParamSets(plain)
                if (sets.isNotEmpty()) {
                    lastTcpParamSets = sets
                    // With two encoders the following frame identifies which decoder
                    // owns these sets. Bind it to that keyframe instead of priming motion.
                    if (!udpTransport.hasDeliveredVideoFrame() &&
                        !(receiver.separate && currentDisplayConfig?.udpEnabled == true && gen == nativeViewerGen)) {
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
                    // +3fac64 and +3fae38: TCP flag 02 is set only for negotiated
                    // stillsApart. A separate still must not switch UDP back to TCP.
                    if (bound.still && receiver.separate && currentDisplayConfig?.udpEnabled == true) {
                        deliverStill(gen, StillPicture(bound, bands = false, final = true))
                    } else dispatchVideoFrame(VideoPath.TCP, bound)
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
                // Serialize outgoing ACK completion and ordered paste against reset and new submissions.
                if (plain.getOrNull(1) == YoseiWire.CLIPBOARD_CHUNK_ACK) synchronized(stateLock) {
                    if (sessionGen.get() == gen && isAuthenticated) clipboardTransfer.onChunkPacket(plain)
                } else clipboardTransfer.onChunkPacket(plain)
            }
            YoseiWire.TAG_CONTROL -> return handleControlMessage(plain, 1, plain.size - 1, gen)
            else -> desktopFeatures.wallpaper.unknownBinary(gen, plain[0], plain.size)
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
                synchronized(stateLock) {
                    if (sessionGen.get() != gen) return false
                    // A separate VPN endpoint must never overwrite the saved LAN address.
                    if (split != null && boundVpn == null) {
                        pairingStore.savePairedMac(
                            remoteStaticKey = split.remoteStaticKey,
                            name = currentMacName,
                            host = currentHost,
                            port = currentPort
                        )
                    }
                    isAuthenticated = true
                    if (split != null) {
                        desktopFeatures.start(gen, Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP))
                    }
                    activeCPace = null
                    val key = desktopFeatures.state.value.pictureKey
                    val plan = currentDisplayConfig?.let { SessionDisplayPlan(it.forPairing(key, pairedDisplays)) }
                    pairedDisplays = emptyMap()
                    displayPlan = plan
                    val cfg = plan?.initial
                    currentDisplayConfig = cfg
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
                }
                // Query Mac lock-screen & native unlock/1 state immediately upon auth
                if (split != null) {
                    val macKeyB64 = Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP)
                    val localReady = unlockStore?.hasUnlockCredential(macKeyB64) == true
                    if (sessionGen.get() != gen) return false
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
                    if (sessionGen.get() == gen && isAuthenticated) {
                        refreshSessionApps(gen)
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
                _state.value = SessionState.Error(reason, ConnectionChecks(
                    currentPort, false, true, true, false, false, currentDisplayConfig?.sessionMode ?: SessionMode.DESKTOP
                ))
                return false
            }
        }
        return true
    }

    private fun handleControlMessage(buf: ByteArray, offset: Int, length: Int, gen: Long): Boolean {
        val json = try {
            JSONObject(String(buf, offset, length, Charsets.UTF_8))
        } catch (_: Exception) {
            return true
        }
        when (val t = json.optString("t", "")) {
            "lid", "lockDelays", "wallpaper", "timing" -> desktopFeatures.receive(gen, json)
            "wallpaperMeta" -> synchronized(stateLock) {
                if (sessionGen.get() != gen || !isAuthenticated) return true
                // Use the authenticated announcement itself, never a cached picture,
                // USB import, thumbnail selection or a delayed binary image.
                val event = desktopFeatures.receive(gen, json)
                currentDisplayConfig?.let { handoff?.wallpaper(event, it) }
            }
            "display" -> synchronized(stateLock) {
                if (sessionGen.get() != gen || !isAuthenticated) return true
                desktopFeatures.receive(gen, json)
                currentDisplayConfig?.let { handoff?.display(json, it) }
            }
            "touchScreen" -> nativeTouch.acknowledge(gen, json.opt("down"))
            "hostInfo" -> {
                Log.i(TAG, "Host version=${json.optString("appVersion")}, UDP port=${json.optInt("udp", 0)}")
                synchronized(stateLock) {
                    if (sessionGen.get() != gen) return false
                    if (json.has("appVersion")) {
                        val supported = supportsNativeViewer(json.optString("appVersion"), json.optString("appBuild"))
                        nativeViewerGen = if (supported) gen else -1L
                        nativeTouch.host(gen, supported)
                        desktopFeatures.pictureVersion(gen, supported,
                            supportsSessionRefresh(json.optString("appVersion"), json.optString("appBuild")))
                        bitrateTrial?.onHostInfo(json.optString("appVersion"), json.optString("appBuild"))
                        handoff?.host(json.optString("appVersion"), json.optString("appBuild"))
                        desktopFeatures.wallpaper.hostInfo(gen, json.optString("appVersion"), json.optString("appBuild"))
                    }
                }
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
                    startUdpPath(gen = gen, udpPort = udpPort, token = token, datagramSecret = split.datagramSecret)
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
                        gen = gen,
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
                    synchronized(stateLock) {
                        if (sessionGen.get() != gen) return false
                        if (!isAuthenticated) return true
                        if (checks.consume(gen, t0, nowMicros)) return true
                        val cur = _state.value
                        if (cur is SessionState.Connected) {
                            udpTransport.updateRoundTripTime(rttMs)
                            _state.value = cur.copy(rttMs = rttMs)
                            sampleVideoRecovery(rttMs)
                            handoff?.onHostReply()
                        }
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
            "apps" -> parseAppsList(json, gen)
            "appWindows" -> {
                if (synchronized(stateLock) { hasPicker() }) {
                    val reply = AppWindowReply.parse(json)
                    synchronized(stateLock) {
                        if (sessionGen.get() != gen || !isAuthenticated) return true
                        when {
                            reply != null -> handoff?.windows(reply)
                            json.opt("kind") == "raiseFailed" -> handoff?.raiseFailed(json)
                            json.opt("kind") == "list" -> Log.d(TAG, "Test30 handoff: window invalid-list")
                        }
                    }
                } else {
                    parseWindowsList(json, gen)
                }
            }
            "windows" -> parseWindowsList(json, gen)
            "screenEdgeState" -> synchronized(stateLock) {
                if (sessionGen.get() != gen || !isAuthenticated) return true
                handoff?.edges(json.optJSONObject("edgeState"))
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
            "screens", "screensBeside" -> synchronized(stateLock) {
                if (sessionGen.get() != gen || !isAuthenticated) return true
                val beside = when {
                    json.has("beside") -> json.optBoolean("beside", _screensBeside.value)
                    json.optString("kind", "") == "beside" -> true
                    json.optString("kind", "") == "only" -> false
                    else -> _screensBeside.value
                }
                if (beside) handoff?.stop("host-beside")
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
                synchronized(stateLock) {
                    if (sessionGen.get() != gen) return false
                    _lowDataActive.value = low
                    bitrateTrial?.onLowData(low)
                }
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
            "unlock" -> handleUnlockControl(json, gen)
            "bye" -> {
                synchronized(stateLock) {
                    if (sessionGen.get() == gen) {
                        _state.value = SessionState.Error(json.optString("msg", "Mac 端已结束会话"))
                    }
                }
                return false
            }
            else -> Log.v(TAG, "Control received: t=$t")
        }
        return true
    }

    private fun handleUnlockControl(json: JSONObject, gen: Long) {
        val kind = json.optString("kind", "")
        val msg = json.optString("msg", "")
        val split = splitResult ?: return
        val macKeyB64 = Base64.encodeToString(split.remoteStaticKey, Base64.NO_WRAP)
        Log.i(TAG, "Unlock control received: kind=$kind")

        when (kind) {
            "state" -> {
                val parsed = YoseiWire.parseUnlockState(msg) ?: return
                synchronized(stateLock) {
                    if (sessionGen.get() != gen || !isAuthenticated) return
                    handoff?.lock(parsed.reportedLock)
                }
                desktopFeatures.wallpaper.setLocked(gen, parsed.locked)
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
                        refreshSessionApps(gen)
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

    private fun parseAppsList(json: JSONObject, gen: Long) {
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
                            bundleId = o.opt("bundle") as? String ?: "",
                            name = o.optString("name", "App"),
                            icon = bmp,
                            isFront = o.opt("front") == true
                        )
                    )
                }
            }
            synchronized(stateLock) {
                if (sessionGen.get() != gen || !isAuthenticated) return
                _macApps.value = list
                if (json.opt("kind") == "list") handoff?.apps(list)
            }
        } catch (_: Exception) {
        }
    }

    private fun parseWindowsList(json: JSONObject, gen: Long) {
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
            synchronized(stateLock) {
                if (sessionGen.get() == gen && isAuthenticated && !hasPicker()) _macWindows.value = list
            }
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
        val hello = cfg.hello(deviceName, "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        desktopFeatures.wallpaper.configureHello(hello, cfg.sessionMode == SessionMode.DESKTOP)
        InitialDesktopHandoff.advertise(hello)
        receiver.advertise(hello)
        val gen = sessionGen.get()
        nativeTouch.hello(gen, hello, cfg.sessionMode == SessionMode.DESKTOP)
        nativeTouch.host(gen, nativeViewerGen == gen)
        traceDisplayRequest(cfg, "hello")
        sendControl(hello)
    }

    private fun traceDisplayRequest(config: DisplayConfig, kind: String) {
        if (config.sessionMode != SessionMode.DESKTOP) return
        val scale = config.scale.toInt()
        val pixels = MacDisplayMode.pixels(config.widthPoints, config.heightPoints, scale)
        Log.i("YoseiDisplay", "Test32 $kind ${config.widthPoints}x${config.heightPoints} @${scale}x " +
            "requestedHz=${config.hz} pixels=$pixels")
    }

    private data class OpenedTcpSocket(
        val socket: Socket,
        val resolvedHost: String,
        val tcpBridgePort: Int,
        val vpn: android.net.Network? = null
    )

    // Called under stateLock from the authenticated reader, never on the
    // decoder or UDP thread. No extra timers, probes or frame copies.
    private fun sampleVideoRecovery(rttMs: Int) {
        val trial = bitrateTrial ?: return
        val canvas = currentDisplayConfig ?: return
        if (canvas.sessionMode == SessionMode.DESKTOP && isAuthenticated) trial.retryPicture()
        val outbound = writer ?: return
        val repairUs = udpTransport.lastRepairMicros
        val stats = if (udpActive.value && videoPath.value == VideoPath.UDP &&
            !_lowDataActive.value && (canvas.hz == 60 || canvas.hz == 120)
        ) callbacks.visibleVideoStats() else null
        val nowUs = System.nanoTime() / 1000L
        val input = lastInputUs.takeUnless { it == Long.MIN_VALUE }
        val restartingBlocked = udpTransport.swiping(nowUs)
        trial.sample(repairUs, rttMs, canvas, stats, input, restartingBlocked) { tune ->
            val current = callbacks.visibleVideoStats()
            val queued = current != null && current.isReducedFor(canvas) &&
                udpActive.value && videoPath.value == VideoPath.UDP && repairUs == udpTransport.lastRepairMicros &&
                !udpTransport.swiping(System.nanoTime() / 1000L) &&
                outbound.enqueueIfIdle(YoseiWire.encodeControl(tune))
            if (queued && current != null) {
                Log.i(TAG, "Test30 UDP recovery: queued canvasHz=${canvas.hz} targetKbps=${tune.getInt("kbps")} " +
                    "${current.width}x${current.height} fps=${current.fps} " +
                    "kbps=${(current.bitrateMbps * 1000).toInt()} rttMs=$rttMs")
            }
            queued
        }
    }

    private fun startPingLoop(gen: Long) {
        pingJob?.cancel()
        pingJob = scope.launch(Dispatchers.IO) {
            while (isActive && isAuthenticated && sessionGen.get() == gen) {
                synchronized(stateLock) {
                    if (sessionGen.get() == gen && isAuthenticated && !intentionalDisconnect) {
                        val t0 = SessionChecks.periodicTimestamp(System.nanoTime() / 1000L)
                        sendControl(YoseiWire.buildPingControl(t0))
                    }
                }
                delay(2000L)
            }
        }
    }

    /** Explicit system VPN only. Do not probe or fall back to built-in Tailscale or a LAN socket.
     * All DNS and connects run in the cancellable connection worker. UDP uses this exact peer IP. */
    private fun openSystemVpn(host: String, port: Int, gen: Long): OpenedTcpSocket {
        fun checkCurrent() {
            if (sessionGen.get() != gen || intentionalDisconnect) throw IOException("VPN 连接已取消。")
        }
        checkCurrent()
        val vpn = systemVpn() ?: throw IOException("请先连接独立 Tailscale 或系统 VPN，并允许 Yosei-Mi 使用它。")
        checkCurrent()
        val candidates = vpn.getAllByName(host).filterNot {
            it.isAnyLocalAddress || it.isLoopbackAddress || it.isMulticastAddress
        }
        checkCurrent()
        var last: IOException? = null
        for (address in candidates.take(2)) {
            checkCurrent()
            if (systemVpn() != vpn) throw IOException("系统 VPN 已切换，请检查连接。")
            val sock = vpn.socketFactory.createSocket()
            try {
                sock.tcpNoDelay = true
                sock.keepAlive = true
                sock.connect(InetSocketAddress(address, port), 8_000)
                checkCurrent()
                if (systemVpn() != vpn) throw IOException("系统 VPN 已切换，请重新连接。")
                return OpenedTcpSocket(sock, address.hostAddress ?: throw IOException("无效的 VPN 地址。"), -1, vpn)
            } catch (e: Exception) {
                runCatching { sock.close() }
                if (e !is IOException) throw e
                last = e
            }
        }
        throw last ?: IOException("请检查专用 VPN 地址。")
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
        gen: Long,
        udpPort: Int,
        token: Int,
        datagramSecret: ByteArray,
        downlinkProof: Boolean = false
    ) {
        val tm = tailnetManager
        val host: String
        val viaBridge: Boolean
        synchronized(stateLock) {
            if (sessionGen.get() != gen || !isAuthenticated) return
            host = currentHost
            viaBridge = _usingBuiltInTailnet.value && tm?.status?.value?.state == BuiltInTailnetState.RUNNING
        }
        // A tsnet dial may finish after a disconnect or reconnect. Never hold the
        // session lock while dialing, or publish its result to a different session.
        val port = if (viaBridge) tm?.openUdpBridge(host, udpPort) ?: -1 else -1
        val obsoletePort = synchronized(stateLock) {
            if (sessionGen.get() != gen || !isAuthenticated) {
                port
            } else {
                val previous = activeUdpBridgePort
                activeUdpBridgePort = port
                val outbound = writer
                fun feedbackActive(): Boolean {
                    val cfg = currentDisplayConfig
                    return nativeViewerGen == gen && sessionGen.get() == gen && isAuthenticated &&
                        !intentionalDisconnect && writer === outbound && cfg?.sessionMode == SessionMode.DESKTOP &&
                        cfg.udpEnabled && udpActive.value && videoPath.value == VideoPath.UDP
                }
                val network = boundVpn
                udpTransport.start(
                    bindNetwork = network?.let { vpn -> { sock -> vpn.bindSocket(sock) } },
                    host = if (port > 0) "127.0.0.1" else host,
                    udpPort = if (port > 0) port else udpPort,
                    datagramSecret = datagramSecret,
                    sessionToken = token,
                    downlinkProof = downlinkProof,
                    feedbackActive = ::feedbackActive,
                    tailnet = activeIsTailscale,
                    onKeyframeNeeded = { loss, written ->
                        val verified = feedbackActive()
                        sessionGen.get() == gen && !intentionalDisconnect && writer === outbound &&
                            enqueueKeyframeRequest(loss && verified, outbound,
                                if (verified && activeIsTailscale) written else null)
                    },
                    onStill = if (!receiver.separate) null else { picture ->
                        deliverStill(gen, picture)
                    },
                    sendFeedback = { report ->
                        feedbackActive() && outbound?.enqueueFeedback(YoseiWire.encodeControl(report)) == true
                    }
                )
                previous
            }
        }
        if (obsoletePort > 0) tm?.closeUdpBridge(obsoletePort)
    }

    private fun cleanupSocket(expectedGen: Long, requestBye: Boolean = false) {
        val sockToClose: Socket?
        val udpBridgeToClose: Int
        synchronized(stateLock) {
            if (sessionGen.get() != expectedGen) return
            nativeTouch.reset()
            nativeViewerGen = -1L
            handoff?.stop()
            handoff = null
            writer?.let { closingWriter = it.finish(graceful = requestBye && isAuthenticated) }
            writer = null
            bitrateTrial = null
            lastInputUs = Long.MIN_VALUE
            udpTransport.setRecoveryHz(null)
            isAuthenticated = false
            displayPlan = null
            boundVpn = null
            pairedDisplays = emptyMap()
            desktopFeatures.reset()
            pairingFallbackJob?.cancel()
            pairingFallbackJob = null
            autoUnlockDelayJob?.cancel()
            autoUnlockDelayJob = null
            pingJob?.cancel()
            pingJob = null
            checks.reset()
            readerJob?.cancel()
            readerJob = null
            sockToClose = socket
            socket = null
            splitResult = null
            activeCPace = null
            padEnabledOnHost = false
            udpBridgeToClose = activeUdpBridgePort
            activeUdpBridgePort = -1
            udpTransport.stop()
            synchronized(videoDispatchLock) {
                videoGate.reset()
                lastAcceptedVideoMs = Long.MIN_VALUE
            }
            _usingBuiltInTailnet.value = false
            autoUnlockAttemptedForLockCycle = false
            pendingEnableAwayAfterSetup = false
            _unlockState.value = MacUnlockSessionState()
            clipboardTransfer.reset()
        }
        // Only dispose of detached resources outside the lock. The old reader
        // must not reset shared session state after a new connection starts.
        if (sockToClose != null || udpBridgeToClose > 0) {
            CoroutineScope(Dispatchers.IO).launch {
                try { sockToClose?.close() } catch (e: IOException) {
                    Log.w(TAG, "Handshake socket close failed", e)
                }
                if (udpBridgeToClose > 0) tailnetManager?.closeUdpBridge(udpBridgeToClose)
            }
        }
    }

    private fun deliverStill(gen: Long, picture: StillPicture) {
        synchronized(videoDispatchLock) {
            if (sessionGen.get() != gen || gen != nativeViewerGen || !isAuthenticated ||
                intentionalDisconnect || currentDisplayConfig?.sessionMode != SessionMode.DESKTOP ||
                videoPath.value == null || desktopFeatures.wallpaper.view.value.localResize
            ) return
            callbacks.onStillPicture(picture)
        }
    }

    private fun dispatchVideoFrame(source: VideoPath, frame: YoseiWire.DecodedVideoFrame) {
        var askKeyframe = false
        synchronized(videoDispatchLock) {
            val prev = videoPath.value
            val imageFrames = desktopFeatures.wallpaper.view.value.imageFrames
            if (videoGate.accept(source, frame)) {
                lastAcceptedVideoMs = System.nanoTime() / 1_000_000L
                if (prev != source) {
                    lastInputUs = Long.MIN_VALUE
                    Log.i(TAG, "Video transport: $source on keyframe")
                    if (prev == VideoPath.UDP && source == VideoPath.TCP) {
                        udpTransport.resetVideoReassembler()
                    }
                }
                // This just enqueues decoder input. Keep its order consistent
                // with the gate even when both receive threads deliver at once.
                imageFrames?.record(frame.ptsMicros)
                callbacks.onVideoFrame(frame)
            } else if (!frame.keyframe && (prev == null || (prev == VideoPath.TCP && source == VideoPath.UDP))) {
                askKeyframe = videoGate.allowKeyframeRequest(System.nanoTime(), probing = true)
            }
        }
        if (askKeyframe) {
            udpTransport.clearLastRepair()
            sendControl(YoseiWire.buildKeyframeRequest())
        }
    }

    companion object {
        private const val TAG = "YoseiSession"
    }
}
