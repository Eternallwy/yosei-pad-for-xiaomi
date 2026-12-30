package app.yosei.pad

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.DragEvent
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalView
import kotlinx.coroutines.isActive
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import app.yosei.pad.crypto.MacUnlockStore
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.crypto.PairingStore
import app.yosei.pad.input.CustomKeyItem
import app.yosei.pad.input.CustomKeyStore
import app.yosei.pad.input.GamepadController
import app.yosei.pad.input.InputHardware
import app.yosei.pad.input.InputHardwareMonitor
import app.yosei.pad.ui.LocalInputHardware
import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchInputController
import app.yosei.pad.input.TouchMode
import app.yosei.pad.media.HevcVideoDecoder
import app.yosei.pad.media.OpusAudioPlayer
import app.yosei.pad.media.OpusMicStreamer
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.DisplayConfig
import app.yosei.pad.protocol.MacDiscovery
import app.yosei.pad.protocol.MacDisplayMode
import app.yosei.pad.protocol.MacPreviewSnapshot
import app.yosei.pad.protocol.MacPreviewStore
import app.yosei.pad.protocol.SessionDisplayPlan
import app.yosei.pad.protocol.SessionMediaCallbacks
import app.yosei.pad.protocol.SessionMode
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.YoseiSession
import app.yosei.pad.protocol.YoseiWire
import app.yosei.pad.tailnet.BuiltInTailnetManager
import app.yosei.pad.tailnet.BuiltInTailnetState
import app.yosei.pad.ui.AppLanguage
import app.yosei.pad.ui.ControllerSkin
import app.yosei.pad.ui.GameSessionOverlayMode
import app.yosei.pad.ui.HomeScreen
import app.yosei.pad.ui.KeysOnlyScreen
import app.yosei.pad.ui.LiveBackdropSnapshot
import app.yosei.pad.ui.PadPreferences
import app.yosei.pad.ui.PictureProvider
import app.yosei.pad.ui.LocalMacMenu
import app.yosei.pad.ui.MacMenu
import app.yosei.pad.ui.PadUiLogic
import app.yosei.pad.ui.PairingDialog
import app.yosei.pad.ui.RemoteDesktopScreen
import app.yosei.pad.ui.DesktopControls
import app.yosei.pad.ui.DesktopEdit
import app.yosei.pad.ui.DesktopGrid
import app.yosei.pad.ui.DesktopSizes
import app.yosei.pad.ui.DesktopStep
import app.yosei.pad.ui.LocalDesktops
import app.yosei.pad.ui.LocalPrivateVpn
import app.yosei.pad.ui.PrivateVpnActions
import app.yosei.pad.ui.PendingDesktop
import androidx.compose.runtime.CompositionLocalProvider
import app.yosei.pad.ui.ScreenGamepadOverlay
import app.yosei.pad.ui.SettingsPage
import app.yosei.pad.ui.SettingsSheet
import app.yosei.pad.ui.YoseiPadTheme
import app.yosei.pad.ui.YoseiThemeStyle
import app.yosei.pad.ui.yoseiStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var pairingStore: PairingStore
    private lateinit var unlockStore: MacUnlockStore
    private lateinit var previewStore: MacPreviewStore
    private val previewIo = Dispatchers.IO.limitedParallelism(1)
    private var previewRevision = 0L
    private lateinit var customKeyStore: CustomKeyStore
    private lateinit var macDiscovery: MacDiscovery
    private lateinit var tailnetManager: BuiltInTailnetManager
    private lateinit var videoDecoder: HevcVideoDecoder
    private lateinit var audioPlayer: OpusAudioPlayer
    private lateinit var micStreamer: OpusMicStreamer
    private lateinit var session: YoseiSession
    private lateinit var touchController: TouchInputController
    private lateinit var gamepadController: GamepadController
    private lateinit var hardwareMonitor: InputHardwareMonitor
    private var hardware by mutableStateOf(InputHardware())
    private lateinit var clipboardManager: ClipboardManager

    private var preferences by mutableStateOf(PadPreferences())
    private var pairedMacs by mutableStateOf<List<PairedMac>>(emptyList())
    private var customKeys by mutableStateOf<List<CustomKeyItem>>(emptyList())
    private var previews by mutableStateOf<Map<String, MacPreviewSnapshot>>(emptyMap())
    private var stickyMods by mutableLongStateOf(0L)
    private var controlsVisible by mutableStateOf(false)
    private var viewportZoom by mutableFloatStateOf(1f)
    private var pointerLifted by mutableStateOf(false)
    private var settingsSheetPage by mutableStateOf<SettingsPage?>(null)
    private var controllerSandboxOpen by mutableStateOf(false)
    private var inAppTextInputFocused by mutableStateOf(false)
    private var hiddenImeBufferNonEmpty = false
    private var virtualDelConsumedByIme = false
    private var screenMetricsTick by mutableIntStateOf(0)
    private val displayPlan get() = session.displayPlan
    private var pendingDesktop by mutableStateOf<PendingDesktop?>(null)
    private var settingsMacKey by mutableStateOf<String?>(null)

    private var activeTextureView: TextureView? = null
    private lateinit var retention: SessionRetention
    private var pendingMicEnable = false
    @Volatile private var lastClipboardFromMac: String? = null
    @Volatile private var lastClipboardUriFromMac: String? = null
    @Volatile private var lastClipboardImageHashFromMac: String? = null
    @Volatile private var lastSyncedToMacSignature: String? = null
    private val dropSequence = java.util.concurrent.atomic.AtomicLong()
    private var clipboardChangedListener: ClipboardManager.OnPrimaryClipChangedListener? = null

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && pendingMicEnable) {
            pendingMicEnable = false
            startMicStream()
        } else if (!granted) {
            pendingMicEnable = false
            val s = yoseiStrings(preferences.language)
            Toast.makeText(this, s.micPermissionRequired, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        loadSavedPrefs()

        pairingStore = PairingStore(this)
        unlockStore = MacUnlockStore(this)
        previewStore = MacPreviewStore(this)
        customKeyStore = CustomKeyStore(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        pairedMacs = pairingStore.listPairedMacs()
        customKeys = customKeyStore.list()
        reloadPreviews()

        videoDecoder = HevcVideoDecoder(
            onKeyframeNeeded = {
                if (::session.isInitialized) session.requestKeyframe()
            }
        )
        audioPlayer = OpusAudioPlayer().apply {
            muted = preferences.besideMode && preferences.audioDestination == AudioDestination.MAC
        }
        macDiscovery = MacDiscovery(this, lifecycleScope)
        tailnetManager = BuiltInTailnetManager(this, lifecycleScope)

        val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
            if (!preferences.clipboardSync || !preferences.sendTabletClipboardToMac) return@OnPrimaryClipChangedListener
            if (!::session.isInitialized || session.state.value !is SessionState.Connected) return@OnPrimaryClipChangedListener
            sendAndroidClipboardToMacAsync(sendPasteAfter = false, skipIfUnchanged = true)
        }
        clipboardChangedListener = clipListener
        clipboardManager.addPrimaryClipChangedListener(clipListener)

        session = YoseiSession(
            pairingStore = pairingStore,
            scope = lifecycleScope,
            tailnetManager = tailnetManager,
            unlockStore = unlockStore,
            systemVpn = {
                val cm = getSystemService(android.net.ConnectivityManager::class.java)
                cm?.activeNetwork?.takeIf {
                    cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true
                }
            },
            pictureSupport = { videoDecoder.pictureSupport },
            wallpaperRoot = { applicationContext.cacheDir },
            wallpaperImportRoot = { applicationContext.externalCacheDir },
            previewsEnabled = preferences.showMacPreview,
            callbacks = object : SessionMediaCallbacks {
                override fun onVideoParamSets(paramSets: List<ByteArray>) {
                    videoDecoder.onParamSets(paramSets)
                }

                override fun onVideoFrame(frame: YoseiWire.DecodedVideoFrame) {
                    videoDecoder.stills.motion(frame)
                    videoDecoder.onVideoFrame(frame)
                    session.markScreenStarted()
                }

                override fun onStillPicture(picture: app.yosei.pad.protocol.StillPicture) {
                    videoDecoder.stills.receive(picture)
                }

                override fun visibleVideoStats() = if (retention.visible) videoDecoder.stats.value else null

                override fun onAudioPacket(packet: YoseiWire.DecodedAudioPacket) {
                    audioPlayer.onAudioPacket(packet)
                }

                override fun onClipboardText(text: String) {
                    // §8.12: Mac -> Tablet syncs immediately
                    if (!preferences.clipboardSync) return
                    lastClipboardFromMac = text
                    lastSyncedToMacSignature = "text:$text"
                    runOnUiThread {
                        clipboardManager.setPrimaryClip(ClipData.newPlainText("Yosei Mac", text))
                    }
                }

                override fun onClipboardImage(pngBytes: ByteArray) {
                    if (!preferences.clipboardSync || pngBytes.isEmpty()) return
                    lifecycleScope.launch(Dispatchers.IO) {
                        try {
                            val dir = File(cacheDir, "clipboard").apply { mkdirs() }
                            val ext = detectImageExtension(pngBytes)
                            val outFile = File(dir, "mac_clip_${System.currentTimeMillis()}$ext")
                            outFile.writeBytes(pngBytes)
                            // Keep only the latest 3 cached clipboard images to bound disk usage
                            dir.listFiles()
                                ?.sortedByDescending { it.lastModified() }
                                ?.drop(3)
                                ?.forEach { it.delete() }

                            val uri = FileProvider.getUriForFile(
                                this@MainActivity,
                                "${packageName}.fileprovider",
                                outFile
                            )
                            val hash = sha256Hex(pngBytes)
                            lastClipboardUriFromMac = uri.toString()
                            lastClipboardImageHashFromMac = hash
                            lastSyncedToMacSignature = "uri:$uri"
                            runOnUiThread {
                                val clip = ClipData.newUri(contentResolver, "Yosei Mac Image", uri)
                                clipboardManager.setPrimaryClip(clip)
                                val s = yoseiStrings(preferences.language)
                                Toast.makeText(
                                    this@MainActivity,
                                    "${s.clipboardReceivedImage} (${(pngBytes.size + 1023) / 1024} KB)",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        } catch (e: Exception) {
                            Log.w("YoseiClipboard", "Failed to publish Mac clipboard image: ${e.message}")
                        }
                    }
                }
            }
        )
        session.setAutoUnlockEnabled(preferences.autoUnlockOnLockScreen)

        retention = SessionRetention(
            scope = lifecycleScope,
            startService = { SessionKeepAliveService.start(this) },
            stopService = { SessionKeepAliveService.stop(this) },
            awaitGrace = {
                delay(preferences.keepSessionSeconds * 1000L)
                // A busy Mac agent can outlive the grace period.
                session.agentState.first { it.activeAgents.isEmpty() }
            },
            disconnect = {
                if (session.state.value is SessionState.Connected) performDisconnect()
            }
        )
        // Keep observing remote disconnects while stopped, independent of Compose rendering.
        lifecycleScope.launch {
            session.state.collect { retention.update(isConnected = it is SessionState.Connected) }
        }

        micStreamer = OpusMicStreamer { ptsMicros, opusBytes ->
            session.sendMicPacket(ptsMicros, opusBytes)
        }

        touchController = TouchInputController(
            // Reliable ordered TCP (TCP_NODELAY) for discrete state-changing controls (down/up, begin/end,
            // smartMagnify, 3/4-finger gestures) so buttons/keys never stick on Wi-Fi packet loss.
            sendControl = { session.sendControl(it) },
            getStickyMods = { stickyMods },
            isMouseConnected = { isHardwareMouseConnected() },
            onEdgeReveal = { edge -> session.toggleSystemEdge(edge, "reveal") },
            onToggleControls = { runOnUiThread { controlsVisible = !controlsVisible } },
            onToggleViewportZoom = {
                runOnUiThread {
                    viewportZoom = if (viewportZoom > 1.05f) 1f else 1.75f
                }
            },
            onViewportZoomDelta = { factor ->
                runOnUiThread {
                    viewportZoom = (viewportZoom * factor).coerceIn(1f, 3.0f)
                }
            },
            onPointerLiftChanged = { lifted, _, _ ->
                runOnUiThread { pointerLifted = lifted }
            },
            onHapticTick = { runOnUiThread { performAppHaptic() } },
            // Reliable sequenced TCP fast path for continuous drag/scroll/magnify/stylus streams
            // (Mac Yosei's UDP 0x56 0x09 onInput only dispatches unbuttoned non-pen pointer moves & fingers).
            sendRawInput = { session.sendRawInputControl(it, allowUdp = false) },
            // Ultra-low-latency UDP 0x56 0x09 0x10 (with q/r sequencing + TCP fallback) for pointer move.
            sendUdpInput = { session.sendRawInputControl(it, allowUdp = true) },
            getFrontAppBundleId = { session.macApps.value.firstOrNull { it.isFront }?.bundleId },
            nativeTouch = session.nativeTouch
        )
        applyTouchPrefs(preferences)

        // Sync Mac's reported cursor position back into TouchInputController while idle so
        // trackpad swipes always start from where the Mac cursor actually is.
        lifecycleScope.launch {
            session.cursor.collect { c ->
                if (c.visible) {
                    touchController.syncRemoteCursor(c.x.toDouble(), c.y.toDouble())
                }
            }
        }

        gamepadController = GamepadController { snapshot ->
            if (preferences.gamepadEnabled) {
                session.sendGamepadState(snapshot)
            }
        }

        hardwareMonitor = InputHardwareMonitor(this) { next ->
            if (next.controllers != hardware.controllers) {
                gamepadController.reset()
                // Neither a disappearing overlay nor an unplugged USB pad can release held buttons.
                if (preferences.gamepadEnabled) session.releaseGamepad()
            }
            hardware = next
        }
        hardwareMonitor.start()

        macDiscovery.start()
        tailnetManager.autoStartIfEnabled()

        // §8.2 Connect on Launch if enabled and a paired Mac exists
        if (preferences.connectOnLaunch && pairedMacs.isNotEmpty()) {
            val last = pairedMacs.first()
            session.connect(
                host = last.host,
                port = last.port,
                displayName = last.name,
                displayConfig = buildDisplayConfig(SessionMode.DESKTOP, newSession = true),
                savedDisplays = savedDisplays(),
                discovered = macDiscovery.discovered.value.any { it.host == last.host && it.port == last.port && "离线" !in it.model },
                fallbackTailscaleHost = last.preferredTailscaleAddress
            )
        }

        setContent {
            YoseiPadTheme(
                themeStyle = preferences.themeStyle,
                darkMode = preferences.darkMode,
                language = preferences.language
            ) {
                val discovered by macDiscovery.discovered.collectAsState()
                val sessionState by session.state.collectAsState()
                val udpActive by session.udpActive.collectAsState()
                val videoPath by session.videoPath.collectAsState()
                val macApps by session.macApps.collectAsState()
                val macWindows by session.macWindows.collectAsState()
                val readingWindows by session.readingWindows.collectAsState()
                val edgeState by session.edgeState.collectAsState()
                val agentState by session.agentState.collectAsState()
                val audioDestination by session.audioDestination.collectAsState()
                val macTextFieldFocused by session.macTextFieldFocused.collectAsState()
                val macTailnetInfo by session.macTailnetInfo.collectAsState()
                val unlockState by session.unlockState.collectAsState()
                val tailnetStatus by tailnetManager.status.collectAsState()
                val tailnetProbes by tailnetManager.peerProbes.collectAsState()
                val micActive by micStreamer.active.collectAsState()

                // Pause background Tailscale port 7700 probing while a session is connecting/active
                val sessionActive = sessionState is SessionState.Connecting || sessionState is SessionState.Connected
                LaunchedEffect(sessionActive) {
                    if (!sessionActive) session.pendingDisconnect()?.join()
                    tailnetManager.setProbingSuppressed(sessionActive)
                }

                // Feed ONLY Yosei-verified online Tailscale macOS peers into Home discovery,
                // and auto-link matching host keys onto existing paired Macs for seamless failover.
                LaunchedEffect(tailnetStatus.peers, tailnetProbes) {
                    macDiscovery.updateTailnetPeers(tailnetStatus.peers, tailnetProbes)
                    var linkedAny = false
                    for (peer in tailnetStatus.peers) {
                        val ip = peer.primaryIp ?: continue
                        val probe = tailnetProbes[ip] ?: continue
                        if (probe.state != app.yosei.pad.tailnet.TailnetYoseiProbeState.AVAILABLE) continue
                        if (probe.hostKeyBase64.isBlank()) continue
                        val existing = pairedMacs.firstOrNull { it.keyBase64 == probe.hostKeyBase64 }
                        if (existing != null && existing.tailscaleHost != ip) {
                            try {
                                val keyBytes = android.util.Base64.decode(probe.hostKeyBase64, android.util.Base64.NO_WRAP)
                                pairingStore.updateTailscaleAddress(keyBytes, ip, peer.dnsName)
                                linkedAny = true
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (linkedAny) {
                        pairedMacs = pairingStore.listPairedMacs()
                    }
                }

                // Auto-open Tailscale login browser URL once when built-in sign-in produces a fresh authUrl
                var lastOpenedAuthUrl by remember { mutableStateOf("") }
                LaunchedEffect(tailnetStatus.authUrl, tailnetStatus.state) {
                    val url = tailnetStatus.authUrl
                    if (tailnetStatus.state == BuiltInTailnetState.NEEDS_SIGN_IN &&
                        url.startsWith("https://login.tailscale.com/") &&
                        url != lastOpenedAuthUrl
                    ) {
                        lastOpenedAuthUrl = url
                        openExternalUrl(url)
                    }
                }

                val connectToMac: (String, Int, String, SessionMode) -> Unit = { host, port, name, mode ->
                    val knownKey = discovered.firstOrNull { it.host == host && it.port == port }
                        ?.hostKeyBase64.orEmpty()
                    val paired = pairedMacs.singleOrNull {
                        if (knownKey.isNotBlank()) it.keyBase64 == knownKey
                        else it.port == port && (it.host == host || it.preferredTailscaleAddress == host)
                    }
                    val peerFallback = tailnetStatus.peers.singleOrNull { p ->
                        p.isMac && p.hostName.isNotBlank() && p.hostName.equals(name, ignoreCase = true)
                    }?.primaryIp.orEmpty()
                    val fallbackTs = paired?.preferredTailscaleAddress?.ifBlank { peerFallback } ?: peerFallback
                    session.connect(
                        host = host,
                        port = port,
                        displayName = name,
                        displayConfig = buildDisplayConfig(mode, newSession = true),
                        savedDisplays = if (mode == SessionMode.DESKTOP) savedDisplays() else emptyMap(),
                        discovered = discovered.any { it.host == host && it.port == port && "离线" !in it.model },
                        fallbackTailscaleHost = fallbackTs
                    )
                }

                // Re-read display metrics whenever orientation/window size changes (§5.3)
                val (pxW, pxH) = remember(screenMetricsTick) { currentWindowPixelSize() }
                val grid = remember(pxW, pxH, preferences.refreshHz) {
                    DesktopGrid.forWindow(pxW, pxH, preferences.refreshHz)
                }
                val macState by session.desktopFeatures.state.collectAsState()
                val wallpaper by session.desktopFeatures.wallpaper.view.collectAsState()
                val actual = macState.display ?: grid.resolve(preferences.desktopSizes.read(macState.pictureKey)).points
                val logicalW = actual.width
                val logicalH = actual.height

                val connectedState = sessionState as? SessionState.Connected
                val isConnected = connectedState != null
                val connectedMode = connectedState?.sessionMode
                val firstFrameReady = connectedState?.firstFrameReceived == true
                val plan = displayPlan
                var desktopReady by remember(plan) { mutableStateOf(false) }

                LaunchedEffect(plan, connectedMode) {
                    if (plan == null || connectedMode != SessionMode.DESKTOP) return@LaunchedEffect
                    if (plan.awaitingRestore) {
                        // Only a real keyframe sets the video path. The UI fallback below can
                        // mark the screen started even when the Mac has sent no video yet.
                        session.videoPath.first { it != null }
                        delay(1_500L)
                        if (session.videoPath.value == null) return@LaunchedEffect
                    }
                    lifecycle.withStarted {
                        syncDisplay(plan, settled = true)
                    }
                    // A UI timeout is not proof of video. Never tune the temporary 120 Hz canvas.
                    session.videoPath.first { it != null }
                    lifecycle.withStarted {
                        if (displayPlan === plan && !plan.awaitingRestore) {
                            desktopReady = true
                            session.desktopVideoReady()
                        }
                    }
                }

                LaunchedEffect(isConnected, connectedMode, firstFrameReady, preferences.darkMode) {
                    val readyForSession = isConnected &&
                        (firstFrameReady || connectedMode != SessionMode.DESKTOP)
                    setImmersiveMode(readyForSession && connectedMode == SessionMode.DESKTOP)
                }

                // Run session startup/teardown ONCE per connection (not on every 2s RTT ping update!)
                LaunchedEffect(isConnected, connectedMode, plan) {
                    if (isConnected && connectedMode != null && plan != null) {
                        pairedMacs = pairingStore.listPairedMacs()
                        gamepadController.reset()
                        // In "only this screen" (!besideMode) private sessions, Mac Yosei suppresses its
                        // local speakers and always streams audio to the tablet (destination=device).
                        val effectiveAudioDest = if (!preferences.besideMode &&
                            preferences.audioDestination == AudioDestination.MAC
                        ) {
                            AudioDestination.DEVICE
                        } else {
                            preferences.audioDestination
                        }
                        if (effectiveAudioDest == AudioDestination.MAC) {
                            audioPlayer.muted = true
                            audioPlayer.stop()
                        } else {
                            audioPlayer.muted = false
                            audioPlayer.start()
                        }
                        session.setAudioDestination(effectiveAudioDest)
                        session.setFillWindows(preferences.fillWindows)
                        if (connectedMode == SessionMode.CONTROLLER_ONLY ||
                            preferences.gameOverlayMode == GameSessionOverlayMode.CONTROLLER
                        ) {
                            val padModel = if (preferences.controllerSkin == ControllerSkin.XBOX) "xbox" else "dualSense"
                            session.setGamepadEnabledOnHost(true, padModel)
                        }
                        if (!firstFrameReady && connectedMode == SessionMode.DESKTOP) {
                            delay(2200L)
                            if (displayPlan === plan) session.markScreenStarted()
                        }
                    } else {
                        touchController.cancelActiveGestures()
                        videoDecoder.release()
                        audioPlayer.muted = true
                        audioPlayer.stop()
                        stopMicStream()
                        viewportZoom = 1f
                        pointerLifted = false
                        controlsVisible = false
                        inAppTextInputFocused = false
                        hiddenImeBufferNonEmpty = false
                        virtualDelConsumedByIme = false
                    }
                }

                // Keep OpusAudioPlayer strictly synchronized with host/user audioDestination changes
                LaunchedEffect(isConnected, audioDestination) {
                    if (!isConnected) return@LaunchedEffect
                    if (audioDestination == AudioDestination.MAC) {
                        audioPlayer.muted = true
                        audioPlayer.stop()
                    } else {
                        audioPlayer.muted = false
                        audioPlayer.start()
                    }
                }

                val updatePrefs: (PadPreferences) -> Unit = update@{ newP ->
                    val oldP = preferences
                    if (newP.desktopSizes.showAll != oldP.desktopSizes.showAll &&
                        newP == oldP.copy(desktopSizes = oldP.desktopSizes.copy(showAll = newP.desktopSizes.showAll))
                    ) {
                        preferences = newP
                        savePrefs(newP)
                        return@update
                    }
                    if (pendingDesktop != null &&
                        (newP.refreshHz != oldP.refreshHz || newP.besideMode != oldP.besideMode)
                    ) {
                        displayNotice("请等 Mac 确认显示大小后再切换。", "Wait for the Mac to confirm the desktop size.")
                        return@update
                    }
                    // An oversized preset can change size when changing rate.
                    // The inverse can happen during the temporary startup mode.
                    if (oldP.refreshHz != newP.refreshHz &&
                        (session.state.value as? SessionState.Connected)?.sessionMode == SessionMode.DESKTOP &&
                        displayPlan?.wouldChangeSizeAndRate(buildDisplayConfig(SessionMode.DESKTOP, newP)) == true
                    ) {
                        val zh = oldP.language == AppLanguage.ZH
                        val text = when {
                            zh -> "当前档位会同时改变分辨率。请先选较小分辨率，等画面稳定后再切换，或在连接前调整刷新率。"
                            else -> "This also resizes the desktop. Choose a smaller resolution and wait, or change the rate before connecting."
                        }
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                        return@update
                    }
                    preferences = newP
                    if (newP.showMacPreview != oldP.showMacPreview) {
                        session.desktopFeatures.wallpaper.setEnabled(newP.showMacPreview)
                    }
                    applyTouchPrefs(newP)
                    savePrefs(newP)
                    if (oldP.autoUnlockOnLockScreen != newP.autoUnlockOnLockScreen) {
                        session.setAutoUnlockEnabled(newP.autoUnlockOnLockScreen)
                    }
                    if (session.state.value is SessionState.Connected) {
                        // Restore the preferred rate before asking the Mac to make this a
                        // secondary display. A faster secondary display can be promoted to main.
                        if (oldP.refreshHz != newP.refreshHz ||
                            (oldP.besideMode != newP.besideMode && displayPlan?.awaitingRestore == true)
                        ) {
                            syncDisplay(displayPlan)
                        }
                        if (oldP.besideMode != newP.besideMode) {
                            session.setScreenMode(newP.besideMode)
                            if (!newP.besideMode && session.audioDestination.value == AudioDestination.MAC) {
                                session.setAudioDestination(AudioDestination.DEVICE)
                            }
                        }
                        if (oldP.qualityMode != newP.qualityMode) session.setQualityMode(newP.qualityMode)
                        if (oldP.fillWindows != newP.fillWindows) session.setFillWindows(newP.fillWindows)
                        if (oldP.gameOverlayMode != newP.gameOverlayMode) {
                            val padWanted = newP.gameOverlayMode == GameSessionOverlayMode.CONTROLLER
                            val padModel = if (newP.controllerSkin == ControllerSkin.XBOX) "xbox" else "dualSense"
                            session.setGamepadEnabledOnHost(padWanted, padModel)
                        }
                    }
                }

                val onSetAudioDestination: (AudioDestination) -> Unit = { dest ->
                    updatePrefs(preferences.copy(audioDestination = dest))
                    session.setAudioDestination(dest)
                    if (dest == AudioDestination.MAC) {
                        audioPlayer.muted = true
                        audioPlayer.stop()
                    } else {
                        audioPlayer.muted = false
                        audioPlayer.start()
                    }
                }

                val onToggleMic: () -> Unit = {
                    if (micStreamer.active.value) stopMicStream()
                    else requestAndStartMic()
                }

                val onSendKeyTap: (Int, Long) -> Unit = { macVk, mods ->
                    session.sendControl(YoseiWire.buildKeyControl(macVk, down = true, mods = mods))
                    session.sendControl(YoseiWire.buildKeyControl(macVk, down = false, mods = mods))
                    stickyMods = 0L
                }

                val onPasteToMac: () -> Unit = {
                    // §8.12: Lazy tablet->Mac rich clipboard transfer on Dispatchers.IO, followed by ordered TCP ⌘V
                    sendAndroidClipboardToMacAsync(sendPasteAfter = true)
                }

                val onDisconnectGraceful: () -> Unit = {
                    val cur = session.state.value as? SessionState.Connected
                    if (cur != null && preferences.showMacPreview && activeTextureView != null) {
                        capturePreviewAndDisconnect()
                    } else {
                        performDisconnect()
                    }
                }

                val rootView = LocalView.current
                var settingsBackdrop by remember { mutableStateOf<LiveBackdropSnapshot?>(null) }

                fun openSettingsSheet(page: SettingsPage, macKey: String? = null) {
                    settingsMacKey = macKey
                    val tv = activeTextureView
                    if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                        try {
                            val loc = IntArray(2)
                            tv.getLocationInWindow(loc)
                            val bw = (tv.width / 4).coerceIn(240, 640)
                            val bh = (tv.height / 4).coerceIn(150, 400)
                            val bmp = tv.getBitmap(bw, bh)
                            if (bmp != null) {
                                settingsBackdrop = LiveBackdropSnapshot(
                                    bmp.asImageBitmap(),
                                    Rect(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + tv.width).toFloat(), (loc[1] + tv.height).toFloat())
                                )
                            }
                        } catch (_: Exception) {
                        }
                    } else if (rootView.width > 0 && rootView.height > 0) {
                        try {
                            val vw = rootView.width
                            val vh = rootView.height
                            val bw = (vw / 4).coerceIn(240, 640)
                            val bh = (vh / 4).coerceIn(150, 400)
                            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                            val c = AndroidCanvas(bmp)
                            c.scale(bw.toFloat() / vw.toFloat(), bh.toFloat() / vh.toFloat())
                            rootView.draw(c)
                            settingsBackdrop = LiveBackdropSnapshot(
                                bmp.asImageBitmap(),
                                Rect(0f, 0f, vw.toFloat(), vh.toFloat())
                            )
                        } catch (_: Exception) {
                        }
                    }
                    settingsSheetPage = page
                }

                // Refresh live Mac video backdrop smoothly while Settings is open over an active session
                // Double-buffered bitmaps eliminate ~5MB/s GC churn while Settings is visible.
                LaunchedEffect(settingsSheetPage) {
                    if (settingsSheetPage == null) {
                        settingsBackdrop = null
                        return@LaunchedEffect
                    }
                    var bufA: Bitmap? = null
                    var bufB: Bitmap? = null
                    var imgA: androidx.compose.ui.graphics.ImageBitmap? = null
                    var imgB: androidx.compose.ui.graphics.ImageBitmap? = null
                    var allocW = 0
                    var allocH = 0
                    var useA = true
                    var version = 0L
                    val loc = IntArray(2)
                    while (isActive && settingsSheetPage != null) {
                        val tv = activeTextureView
                        if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                            try {
                                tv.getLocationInWindow(loc)
                                val bw = (tv.width / 4).coerceIn(240, 640)
                                val bh = (tv.height / 4).coerceIn(150, 400)
                                if (bw != allocW || bh != allocH || bufA == null || bufB == null) {
                                    bufA = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                                    bufB = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                                    imgA = bufA.asImageBitmap()
                                    imgB = bufB.asImageBitmap()
                                    allocW = bw
                                    allocH = bh
                                }
                                val targetBmp = if (useA) bufA!! else bufB!!
                                val targetImg = if (useA) imgA!! else imgB!!
                                val bmp = tv.getBitmap(targetBmp)
                                if (bmp != null) {
                                    version++
                                    settingsBackdrop = LiveBackdropSnapshot(
                                        targetImg,
                                        Rect(loc[0].toFloat(), loc[1].toFloat(), (loc[0] + tv.width).toFloat(), (loc[1] + tv.height).toFloat()),
                                        version
                                    )
                                    useA = !useA
                                }
                            } catch (_: Exception) {
                            }
                        }
                        delay(180L)
                    }
                }

                val desktopKey = if (connectedMode == SessionMode.DESKTOP) macState.pictureKey else ""
                val controls = DesktopControls(grid, desktopKey, macState.display, pendingDesktop,
                    desktopReady && macState.display != null && !wallpaper.localResize && videoPath != null,
                    session.nativeTouch.cursorMode
                ) { edit -> chooseDesktop(edit, plan, macState.generation) }
                val vpnActions = PrivateVpnActions(
                    testAway = session.awayCheck::test,
                    canConnect = sessionState is SessionState.Idle || sessionState is SessionState.Error,
                    save = { key, address ->
                        val saved = pairingStore.setPrivateVpn(key, address)
                        pairedMacs = pairingStore.listPairedMacs()
                        saved
                    },
                    connect = connect@{ key, address ->
                        val state = session.state.value
                        if (state !is SessionState.Idle && state !is SessionState.Error) return@connect
                        val mac = pairingStore.listPairedMacs().singleOrNull {
                            it.keyBase64 == key && it.privateVpn == address
                        } ?: return@connect
                        settingsSheetPage = null
                        session.connect(
                            host = address.host, port = address.port, displayName = mac.name,
                            displayConfig = buildDisplayConfig(SessionMode.DESKTOP, newSession = true),
                            savedDisplays = savedDisplays(), privateVpnKey = mac.keyBase64
                        )
                    }
                )
                CompositionLocalProvider(
                    LocalMacMenu provides MacMenu(
                        pairedMacs, previews, settings = { openSettingsSheet(SettingsPage.MAIN, it) },
                        away = { openSettingsSheet(SettingsPage.VPN) },
                        report = { shareDiagnosticReport(includeLogs = false) },
                        capture = ::captureMacCover, revert = ::revertMacCover
                    ),
                    LocalDesktops provides controls, LocalPrivateVpn provides vpnActions, LocalInputHardware provides hardware
                ) {
                PictureProvider(preferences, session, connectedState, tailnetStatus, videoDecoder, ::savePictures) {
                Box(modifier = Modifier.fillMaxSize()) {
                if (controllerSandboxOpen) {
                    ScreenGamepadOverlay(
                        skin = preferences.controllerSkin,
                        isDedicatedScreen = true,
                        title = if (preferences.language == AppLanguage.ZH) {
                            "试用控制器 · ${preferences.controllerSkin.label}"
                        } else {
                            "Try Controller · ${preferences.controllerSkin.label}"
                        },
                        onSnapshot = {},
                        onHaptic = { if (preferences.controllerRumble) performAppHaptic() },
                        onClose = { controllerSandboxOpen = false }
                    )
                } else {
                    when (val s = sessionState) {
                        is SessionState.Connected -> {
                            when {
                                s.sessionMode == SessionMode.CONTROLLER_ONLY -> {
                                    ScreenGamepadOverlay(
                                        skin = preferences.controllerSkin,
                                        isDedicatedScreen = true,
                                        title = "${s.macName} · ${preferences.controllerSkin.label}",
                                        onSnapshot = { session.sendGamepadState(it) },
                                        onHaptic = { if (preferences.controllerRumble) performAppHaptic() },
                                        onClose = onDisconnectGraceful
                                    )
                                }

                                s.sessionMode == SessionMode.KEYS_ONLY -> {
                                    KeysOnlyScreen(
                                        connected = s,
                                        desktopFeatures = session.desktopFeatures,
                                        udpActive = udpActive,
                                        preferences = preferences,
                                        macApps = macApps,
                                        edgeState = edgeState,
                                        agentState = agentState,
                                        audioDestination = audioDestination,
                                        micActive = micActive,
                                        micLevelFlow = micStreamer.level,
                                        stickyMods = stickyMods,
                                        touchController = touchController,
                                        onToggleStickyMod = { bit -> stickyMods = stickyMods xor bit },
                                        onSendKeyTap = onSendKeyTap,
                                        onSendText = { txt -> session.sendControl(YoseiWire.buildTextControl(txt)) },
                                        onSendMedia = { kind -> session.sendControl(YoseiWire.buildMediaControl(kind)) },
                                        onOpenSettings = { page -> openSettingsSheet(page) },
                                        onToggleEdge = { edge -> session.toggleSystemEdge(edge, "toggle") },
                                        onSetTouchMode = { m -> updatePrefs(preferences.copy(touchMode = m)) },
                                        onSetQualityMode = { q -> updatePrefs(preferences.copy(qualityMode = q)) },
                                        onSetBesideMode = { b -> updatePrefs(preferences.copy(besideMode = b)) },
                                        onBringWindowsHere = { session.bringWindowHere(null) },
                                        onSetAudioDestination = onSetAudioDestination,
                                        onSetGameOverlayMode = { gm -> updatePrefs(preferences.copy(gameOverlayMode = gm)) },
                                        onToggleMic = onToggleMic,
                                        onAnswerAgentAsk = { a, al -> session.answerAgentAsk(a, al) },
                                        onInAppTextFocusChanged = { focused -> inAppTextInputFocused = focused },
                                        onDisconnect = onDisconnectGraceful
                                    )
                                }

                                s.firstFrameReceived -> {
                                    RemoteDesktopScreen(
                                        localSheetOpen = settingsSheetPage != null || inAppTextInputFocused,
                                        onOverlayChanged = session::handoffOverlay,
                                        connected = s,
                                        desktopFeatures = session.desktopFeatures,
                                        videoStatsFlow = videoDecoder.stats,
                                        logicalWidth = logicalW,
                                        logicalHeight = logicalH,
                                        cursorStateFlow = session.cursor,
                                        pointerLifted = pointerLifted,
                                        controlsVisible = controlsVisible,
                                        onToggleControls = { controlsVisible = !controlsVisible },
                                        viewportZoom = viewportZoom,
                                        preferences = preferences,
                                        macApps = macApps,
                                        macWindows = macWindows,
                                        readingWindows = readingWindows,
                                        customKeys = customKeys,
                                        edgeState = edgeState,
                                        agentState = agentState,
                                        audioDestination = audioDestination,
                                        macTextFieldFocused = macTextFieldFocused,
                                        unlockState = unlockState,
                                        micActive = micActive,
                                        micLevelFlow = micStreamer.level,
                                        stickyMods = stickyMods,
                                        decoder = videoDecoder,
                                        touchController = touchController,
                                        onTextureViewReady = { activeTextureView = it },
                                        onDropExternalClip = { dragEvent, nx, ny ->
                                            handleDroppedContent(dragEvent, nx, ny)
                                        },
                                        onResetViewportZoom = { viewportZoom = 1f },
                                        onHapticApp = { performAppHaptic() },
                                        onHapticKey = { performKeyHaptic() },
                                        onTriggerDictate = { session.triggerDictate() },
                                        onToggleTouchMode = {
                                            val next = if (preferences.touchMode == TouchMode.DIRECT) TouchMode.TRACKPAD else TouchMode.DIRECT
                                            updatePrefs(preferences.copy(touchMode = next))
                                        },
                                        onPasteToMac = onPasteToMac,
                                        onToggleEdge = { edge -> session.toggleSystemEdge(edge, "toggle") },
                                        onSwitchToKeysOnly = {
                                            session.connect(s.host, s.port, s.macName, buildDisplayConfig(SessionMode.KEYS_ONLY))
                                        },
                                        onOpenSettings = { page -> openSettingsSheet(page) },
                                        onTriggerManualUnlock = { session.triggerManualUnlock() },
                                        onSetTouchMode = { m -> updatePrefs(preferences.copy(touchMode = m)) },
                                        onSetQualityMode = { q -> updatePrefs(preferences.copy(qualityMode = q)) },
                                        onSetBesideMode = { b -> updatePrefs(preferences.copy(besideMode = b)) },
                                        onOpenMacWindows = session::openMacWindows,
                                        onChooseMacWindow = { session.chooseMacWindow(it) },
                                        onDismissMacWindows = { session.dismissMacWindows() },
                                        onActivateMacApp = { bundle -> session.activateMacApp(bundle) },
                                        onSetAudioDestination = onSetAudioDestination,
                                        onSetGameOverlayMode = { gm -> updatePrefs(preferences.copy(gameOverlayMode = gm)) },
                                        onGamepadSnapshot = { session.sendGamepadState(it) },
                                        onToggleMic = onToggleMic,
                                        onAgentAction = { act, id -> session.sendAgentAction(act, id) },
                                        onAnswerAgentAsk = { a, al -> session.answerAgentAsk(a, al) },
                                        onToggleStickyMod = { bit -> stickyMods = stickyMods xor bit },
                                        onSendKeyTap = onSendKeyTap,
                                        onSendText = { txt -> session.sendControl(YoseiWire.buildTextControl(txt)) },
                                        onSendMedia = { kind -> session.sendControl(YoseiWire.buildMediaControl(kind)) },
                                        onAddCustomKey = { item -> customKeys = customKeyStore.add(item) },
                                        onRequestKeyframe = { session.requestKeyframe() },
                                        onHiddenImeBufferChanged = { nonEmpty -> hiddenImeBufferNonEmpty = nonEmpty },
                                        onDisconnect = onDisconnectGraceful
                                    )
                                }

                                else -> {
                                    // Still on step 3 ("正在启动 Mac 的屏幕…"): keep Home card visible with live checklist!
                                    HomeScreen(
                                        discoveredMacs = discovered,
                                        pairedMacs = pairedMacs,
                                        previews = previews,
                                        sessionState = s,
                                        preferences = preferences,
                                        onOpenSettings = { openSettingsSheet(SettingsPage.MAIN) },
                                        onOpenVpnConnections = { openSettingsSheet(SettingsPage.VPN_CONNECTIONS) },
                                        onMacSettings = { key -> openSettingsSheet(SettingsPage.MAIN, key) },
                                        onOpenBuiltInTailscale = { openSettingsSheet(SettingsPage.VPN) },
                                        onConnect = { host, port, name, mode ->
                                            connectToMac(host, port, name, mode)
                                        },
                                        onCancelConnect = { performDisconnect() },
                                        onRefreshDiscovery = {
                                            macDiscovery.start()
                                            tailnetManager.refreshNow(forceProbe = true)
                                        },
                                        onRemovePaired = { key ->
                                            removePairingAndPictureLimits(key)
                                            session.desktopFeatures.wallpaper.clear(key)
                                            pairedMacs = pairingStore.listPairedMacs()
                                        }
                                    )
                                }
                            }
                        }

                        else -> {
                            HomeScreen(
                                discoveredMacs = discovered,
                                pairedMacs = pairedMacs,
                                previews = previews,
                                sessionState = s,
                                preferences = preferences,
                                onOpenSettings = { openSettingsSheet(SettingsPage.MAIN) },
                                onOpenVpnConnections = { openSettingsSheet(SettingsPage.VPN_CONNECTIONS) },
                                onMacSettings = { key -> openSettingsSheet(SettingsPage.MAIN, key) },
                                onOpenBuiltInTailscale = { openSettingsSheet(SettingsPage.VPN) },
                                onConnect = { host, port, name, mode ->
                                    connectToMac(host, port, name, mode)
                                },
                                onCancelConnect = { performDisconnect() },
                                onRefreshDiscovery = {
                                    macDiscovery.start()
                                    tailnetManager.refreshNow(forceProbe = true)
                                },
                                onRemovePaired = { key ->
                                    removePairingAndPictureLimits(key)
                                    session.desktopFeatures.wallpaper.clear(key)
                                    pairedMacs = pairingStore.listPairedMacs()
                                }
                            )

                            if (s is SessionState.PairingRequired) {
                                PairingDialog(
                                    macName = s.macName,
                                    errorMessage = s.errorMessage,
                                    submitting = s.submitting,
                                    errorSeq = s.errorSeq,
                                    onDigitsChanged = { count -> session.notifyPairingDigitsTyped(count) },
                                    onSubmitCode = { code -> session.submitPairingCode(code) },
                                    onCancel = { performDisconnect() }
                                )
                            }
                        }
                    }
                }

                // §8 Full Searchable Liquid-Glass Settings Sheet (in-window overlay over Home OR live Mac!)
                settingsSheetPage?.let { page ->
                    SettingsSheet(
                        desktopState = macState,
                        onApplyLockPolicy = session.desktopFeatures::applyPolicy,
                        preferences = preferences,
                        pairedMacs = pairedMacs,
                        customKeys = customKeys,
                        screenPxWidth = pxW,
                        screenPxHeight = pxH,
                        initialPage = page,
                        initialMacKey = settingsMacKey,
                        macApps = macApps,
                        backdrop = settingsBackdrop,
                        tailnetStatus = tailnetStatus,
                        tailnetProbes = tailnetProbes,
                        macTailnetInfo = macTailnetInfo,
                        unlockState = unlockState,
                        connectedMacName = (sessionState as? SessionState.Connected)?.macName.orEmpty(),
                        isSessionConnected = sessionState is SessionState.Connected,
                        onPreferencesChange = updatePrefs,
                        onClearPreviews = {
                            session.desktopFeatures.wallpaper.clear()
                            previewRevision++
                            previews = emptyMap()
                            lifecycleScope.launch(previewIo) { previewStore.clearAll() }
                        },
                        onAddCustomKey = { item -> customKeys = customKeyStore.add(item) },
                        onRemoveCustomKey = { id -> customKeys = customKeyStore.remove(id) },
                        onTryControllerSandbox = {
                            session.suspendHandoff("controller-sandbox")
                            controllerSandboxOpen = true
                        },
                        onSendDiagnosticReport = { shareDiagnosticReport() },
                        onOpenExternalUrl = { url -> openExternalUrl(url) },
                        onTailnetStartSignIn = { tailnetManager.requestSignIn() },
                        onTailnetOpenAuthUrl = { url -> openExternalUrl(url) },
                        onTailnetSignOut = { tailnetManager.signOut() },
                        onTailnetRefresh = { tailnetManager.refreshNow(forceProbe = true) },
                        onTailnetConnectPeer = { ip, name ->
                            settingsSheetPage = null
                            connectToMac(ip, YoseiWire.DEFAULT_PORT, name, SessionMode.DESKTOP)
                        },
                        onMacBuiltInSignIn = { session.requestMacBuiltInSignIn() },
                        onSetupMacUnlock = { pwd, away -> session.setupMacUnlock(pwd, away) },
                        onSetMacUnlockAway = { enabled -> session.setMacUnlockAway(enabled) },
                        onForgetMacUnlock = { session.forgetMacUnlock() },
                        onTriggerManualUnlock = { session.triggerManualUnlock() },
                        onDismiss = { settingsSheetPage = null }
                    )
                }
                }
                }
                }
            }
        }
    }

    private fun savePictures(book: app.yosei.pad.protocol.PictureBook) {
        if (book == preferences.pictureBook) return
        // Keep picture edits out of applyTouchPrefs and display synchronization.
        preferences = preferences.copy(pictureBook = book)
        savePrefs(preferences)
    }

    private fun removePairingAndPictureLimits(key: String) {
        pairingStore.removePairedMac(key)
        previews = previews - key
        lifecycleScope.launch(previewIo) { previewStore.removePreview(key) }
        preferences = preferences.copy(
            desktopSizes = preferences.desktopSizes.choose(key, null),
            pictureBook = preferences.pictureBook.without(key)
        )
        savePrefs(preferences)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::hardwareMonitor.isInitialized) hardwareMonitor.refresh()
        screenMetricsTick++
        dropSequence.incrementAndGet()
        // §5.3: Auto-reflow macOS virtual display on tablet rotation / split-window resize via t="canvas"
        val cur = session.state.value as? SessionState.Connected
        if (cur != null && cur.sessionMode == SessionMode.DESKTOP) {
            val plan = displayPlan
            val tick = screenMetricsTick
            lifecycleScope.launch {
                delay(120L)
                lifecycle.withStarted {
                    if (tick == screenMetricsTick) syncDisplay(plan)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        hardwareMonitor.refresh()
        retention.update(isVisible = true, isConnected = session.state.value is SessionState.Connected)
        if (session.state.value is SessionState.Connected) session.refreshDownlink()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::session.isInitialized) session.handoffFocus(hasFocus)
        if (!hasFocus) {
            dropSequence.incrementAndGet()
            if (::touchController.isInitialized) touchController.cancelActiveGestures()
        }
        if (hasFocus && ::session.isInitialized) {
            val desktop = session.state.value as? SessionState.Connected
            if (desktop?.sessionMode == SessionMode.DESKTOP && desktop.firstFrameReceived) {
                setImmersiveMode(true)
            }
        }
        // Android 10+ restricts background clipboard reads: when returning to the app from
        // Gallery/WeChat/Chrome/etc., automatically sync any newly copied tablet text or image to Mac.
        if (hasFocus &&
            ::session.isInitialized &&
            session.state.value is SessionState.Connected &&
            preferences.clipboardSync &&
            preferences.sendTabletClipboardToMac
        ) {
            window.decorView.post {
                if (hasWindowFocus() && session.state.value is SessionState.Connected) {
                    sendAndroidClipboardToMacAsync(sendPasteAfter = false, skipIfUnchanged = true)
                }
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) dropSequence.incrementAndGet()
        // Includes local controls. POINTER_UP leaves at least one other contact.
        if (::session.isInitialized) when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> session.handoffContact(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> session.handoffContact(false)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::session.isInitialized) session.noteInteraction()
    }

    override fun onStop() {
        session.awayCheck.stop()
        dropSequence.incrementAndGet()
        session.suspendHandoff("background")
        if (hardware.gamepad) {
            gamepadController.reset()
            session.releaseGamepad()
        }
        touchController.cancelActiveGestures()
        super.onStop()
        retention.update(isVisible = false, isConnected = session.state.value is SessionState.Connected)
    }

    // The source is the live TextureView only. Never include local sheets, keyboards or overlays.
    private fun captureMacCover(key: String, generation: Long, done: (Boolean) -> Unit) {
        val desktop = session.desktopFeatures.state.value
        val tv = activeTextureView
        val rev = previewRevision
        fun allowed() = rev == previewRevision && preferences.showMacPreview &&
            pairedMacs.any { it.keyBase64 == key }
        if (!allowed() || key.isBlank() || desktop.pictureKey != key || desktop.generation != generation ||
            !desktop.framePresented || desktopFeaturesBusy() ||
            tv == null || !tv.isAvailable || tv.width <= 0 || tv.height <= 0
        ) return done(false)
        val height = ((tv.height.toFloat() / tv.width) * 640).roundToInt().coerceIn(240, 1_400)
        val bitmap = runCatching { tv.getBitmap(640, height) }.getOrNull() ?: return done(false)
        if (session.desktopFeatures.state.value.generation != generation || tv !== activeTextureView) {
            bitmap.recycle()
            return done(false)
        }
        lifecycleScope.launch(previewIo) {
            val ok = previewStore.saveCover(key, bitmap)
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                val publish = ok && allowed()
                if (publish) {
                    previews = previews + (key to MacPreviewSnapshot(bitmap, System.currentTimeMillis(), pinned = true))
                } else bitmap.recycle()
                done(publish)
            }
        }
    }

    private fun desktopFeaturesBusy() = pendingDesktop != null ||
        session.desktopFeatures.wallpaper.view.value.localResize || session.videoPath.value == null

    private fun revertMacCover(key: String) {
        val rev = previewRevision
        if (previews[key]?.pinned != true || !preferences.showMacPreview) return
        lifecycleScope.launch(previewIo) {
            previewStore.clearCover(key)
            val latest = previewStore.loadPreview(key)
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                if (previewRevision == rev && preferences.showMacPreview && pairedMacs.any { it.keyBase64 == key }) {
                    previews = if (latest == null) previews - key else previews + (key to latest)
                }
            }
        }
    }

    private fun capturePreviewAndDisconnect() {
        val tv = activeTextureView
        val desktop = session.desktopFeatures.state.value
        val key = desktop.pictureKey
        if (key.isNotBlank() && desktop.framePresented && previews[key]?.pinned != true &&
            tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0
        ) {
            try {
                val targetW = 640
                val targetH = ((tv.height.toFloat() / tv.width) * targetW).roundToInt().coerceIn(240, 800)
                val bmp = tv.getBitmap(targetW, targetH)
                if (bmp != null) {
                    // Identity survives VPN address changes. Never assign a capture to a namesake.
                    val rev = previewRevision
                    lifecycleScope.launch(previewIo) {
                        if (!previewStore.savePreview(key, bmp)) return@launch
                        kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                            if (previewRevision == rev && preferences.showMacPreview &&
                                pairedMacs.any { it.keyBase64 == key }
                            ) {
                                previews = previews + (key to MacPreviewSnapshot(bmp, System.currentTimeMillis()))
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        performDisconnect()
    }

    private fun performDisconnect() {
        pendingDesktop = null
        gamepadController.reset()
        stopMicStream()
        touchController.cancelActiveGestures()
        session.disconnect()
        videoDecoder.release()
    }

    private fun reloadPreviews() {
        if (!preferences.showMacPreview) return
        val rev = previewRevision
        val keys = pairedMacs.map { it.keyBase64 }
        lifecycleScope.launch(previewIo) {
            val loaded = keys.mapNotNull { key -> previewStore.loadPreview(key)?.let { key to it } }.toMap()
            kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
                if (previewRevision == rev && preferences.showMacPreview) {
                    previews = loaded.filterKeys { id -> pairedMacs.any { it.keyBase64 == id } } + previews
                }
            }
        }
    }

    private fun applyTouchPrefs(p: PadPreferences) {
        touchController.mode = p.touchMode
        touchController.trackpadSpeed = p.effectiveTrackpadMultiplier
        touchController.scrollSpeed = p.effectiveScrollMultiplier
        touchController.naturalScrolling = p.naturalScrolling
        touchController.holdForSecondaryClick = p.holdForSecondaryClick
        touchController.pinchTarget = p.pinchTarget
        touchController.directTouchWhenMouseConnected = p.directTouchWhenMouseConnected
    }

    private fun performAppHaptic() {
        if (preferences.appHaptics) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun performKeyHaptic() {
        if (preferences.customKeyboardHaptics) {
            window.decorView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    private fun requestAndStartMic() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) startMicStream()
        else {
            pendingMicEnable = true
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startMicStream() {
        if (micStreamer.start()) {
            session.setMicEnabled(true)
        }
    }

    private fun stopMicStream() {
        if (micStreamer.active.value) {
            micStreamer.stop()
            session.setMicEnabled(false)
        }
    }

    private fun currentWindowPixelSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
        }
    }

    private fun displayNotice(zh: String, en: String) {
        Toast.makeText(this, if (preferences.language == AppLanguage.ZH) zh else en, Toast.LENGTH_LONG).show()
    }

    private fun savedDisplays(): Map<String, app.yosei.pad.protocol.PictureDisplay> {
        val (w, h) = currentWindowPixelSize()
        val grid = DesktopGrid.forWindow(w, h, preferences.refreshHz)
        return preferences.desktopSizes.hosts.mapValues { grid.resolve(it.value).points }
    }

    private fun chooseDesktop(edit: DesktopEdit, plan: SessionDisplayPlan?, generation: Long) {
        if (pendingDesktop != null) return
        if (edit.key != null && pairedMacs.none { it.keyBase64 == edit.key }) return
        val state = session.state.value
        val live = session.desktopFeatures.state.value
        if (generation != live.generation || plan !== displayPlan) return
        val sizes = preferences.desktopSizes
        fun save() {
            val latest = preferences
            preferences = latest.copy(desktopSizes = edit.apply(latest.desktopSizes))
            savePrefs(preferences)
        }
        if ((state as? SessionState.Connected)?.sessionMode != SessionMode.DESKTOP ||
            !edit.affects(live.pictureKey, sizes)
        ) {
            if (state !is SessionState.Connecting && state !is SessionState.PairingRequired) save()
            return
        }
        if (plan == null || live.display == null || plan.awaitingRestore ||
            session.videoPath.value == null || session.desktopFeatures.wallpaper.view.value.localResize
        ) return
        val (w, h) = currentWindowPixelSize()
        val selected = edit.apply(sizes).read(live.pictureKey)
        val target = DesktopGrid.forWindow(w, h, preferences.refreshHz).resolve(selected).points
        // A display report can arrive after a previous timeout. Before a new manual choice,
        // compare against the latest actual size, not the earlier unconfirmed request.
        session.rebaseDisplay(plan)
        if (target == live.display) {
            save()
            return
        }
        val change = PendingDesktop(generation, live.pictureKey, edit, target)
        val config = buildDisplayConfig(SessionMode.DESKTOP, preferences.copy(desktopSizes = edit.apply(sizes)))
        if (plan.wouldChangeSizeAndRate(config) || !session.submitCanvas(plan, config)) {
            displayNotice("未发送显示大小更改，请等画面稳定。", "Size change not sent. Wait for the display to settle.")
            return
        }
        dropSequence.incrementAndGet()
        pendingDesktop = change
        lifecycleScope.launch {
            val ok = change.waitForDisplay(session.desktopFeatures.state)
            if (change !== pendingDesktop) return@launch
            pendingDesktop = null
            val now = session.desktopFeatures.state.value
            if (displayPlan !== plan || !change.sameSession(now)) return@launch
            if (ok && change.confirmed(now)) {
                save()
                Log.i("YoseiDisplay", "Test32 confirmed ${target.width}x${target.height} @${target.scale}x")
            } else {
                session.rebaseDisplay(plan)
                Log.i("YoseiDisplay", "Test32 unconfirmed size, keeping previous preference")
                displayNotice("未收到匹配的 Mac 显示报告，已保留原设置。",
                    "No matching display report. Your saved size is unchanged.")
            }
            // Rotation/split screen may have been deferred while waiting. Only reflow a changed window.
            if (currentWindowPixelSize() != (w to h)) lifecycle.withStarted { syncDisplay(plan) }
        }
    }

    private fun syncDisplay(plan: SessionDisplayPlan?, settled: Boolean = false) {
        if (plan == null || plan !== displayPlan || pendingDesktop != null) return
        val active = session.state.value as? SessionState.Connected ?: return
        val next = buildDisplayConfig(active.sessionMode)
        if (plan.awaitingRestore && plan.wouldChangeSizeAndRate(next) && settled) {
            // Rotation during the temporary 120 Hz startup must not send size and rate together.
            val same = next.copy(widthPoints = plan.initial.widthPoints, heightPoints = plan.initial.heightPoints)
            if (!session.submitCanvas(plan, same, true)) return
            lifecycleScope.launch {
                delay(1_500L)
                lifecycle.withStarted { syncDisplay(plan) }
            }
            return
        }
        session.submitCanvas(plan, next, settled)
    }

    private fun buildDisplayConfig(
        mode: SessionMode, prefs: PadPreferences = preferences, newSession: Boolean = false
    ): DisplayConfig {
        val (pxW, pxH) = currentWindowPixelSize()
        val grid = DesktopGrid.forWindow(pxW, pxH, if (mode == SessionMode.DESKTOP) prefs.refreshHz else 60)
        val key = if (newSession || displayPlan == null) "" else session.desktopFeatures.state.value.pictureKey
        val points = grid.resolve(prefs.desktopSizes.read(key)).points
        return DisplayConfig(
            widthPoints = points.width,
            heightPoints = points.height,
            scale = MacDisplayMode.RETINA_SCALE.toDouble(),
            hz = prefs.refreshHz,
            beside = prefs.besideMode,
            audioEnabled = !prefs.besideMode || prefs.audioDestination != AudioDestination.MAC,
            udpEnabled = prefs.udpEnabled,
            qualityMode = prefs.qualityMode,
            sessionMode = mode
        )
    }

    private fun isHardwareMouseConnected(): Boolean {
        return try {
            InputDevice.getDeviceIds().any { id ->
                val dev = InputDevice.getDevice(id) ?: return@any false
                !dev.isVirtual && (
                    (dev.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                        (dev.sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
                    )
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun setImmersiveMode(immersive: Boolean) {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        val lightIcons = !immersive && !preferences.darkMode
        controller.isAppearanceLightStatusBars = lightIcons
        controller.isAppearanceLightNavigationBars = lightIcons
        if (immersive) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) dropSequence.incrementAndGet()
        if (::session.isInitialized) session.noteInteraction()
        val blockForwardingForInAppUi = settingsSheetPage != null || controllerSandboxOpen || inAppTextInputFocused
        if (session.state.value is SessionState.Connected && !blockForwardingForInAppUi) {
            // When the hidden soft-keyboard IME bridge holds committed context, let virtual keyboard
            // Backspace (KEYCODE_DEL) reach BasicTextField so the IME updates its associative context
            // (联想) and the diff bridge forwards KVK_DELETE to Mac. Once empty, forward directly to Mac.
            if (event.keyCode == KeyEvent.KEYCODE_DEL &&
                event.deviceId == KeyCharacterMap.VIRTUAL_KEYBOARD
            ) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        if (hiddenImeBufferNonEmpty) {
                            virtualDelConsumedByIme = true
                            return super.dispatchKeyEvent(event)
                        }
                        virtualDelConsumedByIme = false
                    }
                    KeyEvent.ACTION_UP -> {
                        if (virtualDelConsumedByIme) {
                            virtualDelConsumedByIme = false
                            return super.dispatchKeyEvent(event)
                        }
                    }
                }
            }
            if (preferences.gamepadEnabled && gamepadController.onKeyEvent(event)) {
                return true
            }
            val mods = MacKeyMap.androidMetaToMacMods(event.metaState, stickyMods)
            val ctrlOptCmd = MacKeyMap.MOD_CONTROL or MacKeyMap.MOD_OPTION or MacKeyMap.MOD_COMMAND

            // §6.6 Yosei Global Hardware Keyboard Shortcuts
            if (event.action == KeyEvent.ACTION_DOWN) {
                if ((mods and ctrlOptCmd) == ctrlOptCmd && event.keyCode == KeyEvent.KEYCODE_C) {
                    controlsVisible = !controlsVisible
                    return true
                }
                if ((mods and ctrlOptCmd) == ctrlOptCmd && event.keyCode == KeyEvent.KEYCODE_D) {
                    session.triggerDictate()
                    return true
                }
                // §8.12 Lazy tablet->Mac clipboard send (text or image) off Main Thread + ordered TCP ⌘V
                if ((mods and MacKeyMap.MOD_COMMAND) != 0L && event.keyCode == KeyEvent.KEYCODE_V) {
                    sendAndroidClipboardToMacAsync(sendPasteAfter = true)
                    return true
                }
            }
            if (event.action == KeyEvent.ACTION_UP &&
                (mods and MacKeyMap.MOD_COMMAND) != 0L &&
                event.keyCode == KeyEvent.KEYCODE_V
            ) {
                return true
            }

            val macVk = MacKeyMap.androidKeyCodeToMacVk(event.keyCode)
            if (macVk != null) {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> {
                        session.sendControl(YoseiWire.buildKeyControl(macVk, down = true, mods = mods))
                        return true
                    }
                    KeyEvent.ACTION_UP -> {
                        session.sendControl(YoseiWire.buildKeyControl(macVk, down = false, mods = mods))
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (session.state.value is SessionState.Connected &&
            settingsSheetPage == null &&
            !controllerSandboxOpen &&
            preferences.gamepadEnabled
        ) {
            if (gamepadController.onGenericMotionEvent(ev)) {
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun sendAndroidClipboardToMacAsync(
        sendPasteAfter: Boolean,
        skipIfUnchanged: Boolean = false
    ) {
        val clip = runCatching { clipboardManager.primaryClip }.getOrNull()
        if (clip == null || clip.itemCount <= 0) {
            // An explicit Paste with no tablet clip can still use the Mac clipboard.
            if (sendPasteAfter) session.sendOrderedPasteCommand()
            return
        }
        val gen = session.desktopFeatures.state.value.generation
        val item = clip.getItemAt(0)
        val uri = item.uri?.toString()
        val text = item.text?.toString()
        val signature = if (uri != null) "uri:$uri" else text?.let { "text:$it" }
        if (!sendPasteAfter && ((uri != null && uri == lastClipboardUriFromMac) ||
            (uri == null && text != null && text == lastClipboardFromMac) ||
            (skipIfUnchanged && signature != null && signature == lastSyncedToMacSignature))) return

        lifecycleScope.launch(Dispatchers.IO) {
            val ready = prepareClip(clip)
            if (ready == null) {
                if (sendPasteAfter) unsupportedClip(gen)
                return@launch
            }
            if (!sendPasteAfter) {
                if (!preferences.clipboardSync || !preferences.sendTabletClipboardToMac ||
                    (ready.image != null && sha256Hex(ready.image) == lastClipboardImageHashFromMac) ||
                    (ready.text != null && ready.text == lastClipboardFromMac)
                ) return@launch
            }
            if (session.sendPreparedClip(gen, ready.frame) {
                    if (sendPasteAfter) session.sendOrderedPasteCommand()
                }) lastSyncedToMacSignature = signature
        }
    }

    private fun prepareClip(clip: ClipData): TabletClip.Payload? = try {
        TabletClip.prepare(contentResolver, clip)
    } catch (e: Exception) {
        Log.w("YoseiClipboard", "Could not read tablet content (${e.javaClass.simpleName})")
        null
    }

    private fun unsupportedClip(generation: Long) = runOnUiThread {
        if (session.desktopFeatures.state.value.generation == generation) {
            displayNotice("无法读取这项内容。请选择一段文字或一张图片。", "Choose one readable image or a single text item.")
        }
    }

    private fun handleDroppedContent(dragEvent: DragEvent, normX: Float, normY: Float) {
        val clip = dragEvent.clipData ?: return
        val desktop = session.desktopFeatures.state.value
        if ((session.state.value as? SessionState.Connected)?.sessionMode != SessionMode.DESKTOP ||
            normX !in 0f..1f || normY !in 0f..1f || desktop.generation < 0 ||
            pendingDesktop != null || session.desktopFeatures.wallpaper.view.value.localResize
        ) return
        val sequence = dropSequence.incrementAndGet()
        // Android requires the grant during ACTION_DROP, before querying an external content URI.
        val grant = try {
            requestDragAndDropPermissions(dragEvent)
        } catch (e: Exception) {
            Log.w("YoseiClipboard", "Drop permission unavailable (${e.javaClass.simpleName})")
            null
        }
        fun stillTargeted(): Boolean {
            val current = session.desktopFeatures.state.value
            return dropSequence.get() == sequence && retention.visible &&
                !session.desktopFeatures.wallpaper.view.value.localResize &&
                current.generation == desktop.generation && current.display == desktop.display
        }
        val job = lifecycleScope.launch(Dispatchers.IO) {
            val ready = prepareClip(clip)
            if (!stillTargeted()) return@launch
            if (ready == null) {
                unsupportedClip(desktop.generation)
                return@launch
            }
            // All controls run on the ordered TCP channel, after the direct item or final chunk ACK.
            // A touch, rotation, background transition or reconnect invalidates a delayed drop.
            val sent = session.sendPreparedClip(desktop.generation, ready.frame) {
                if (stillTargeted()) {
                    val x = normX.toDouble()
                    val y = normY.toDouble()
                    session.sendControl(YoseiWire.buildPointerControl("move", x, y))
                    session.sendControl(YoseiWire.buildPointerControl("down", x, y, button = 0))
                    session.sendControl(YoseiWire.buildPointerControl("up", x, y, button = 0))
                    session.sendOrderedPasteCommand()
                    runOnUiThread {
                        if (stillTargeted()) {
                            performAppHaptic()
                            Toast.makeText(this@MainActivity, yoseiStrings(preferences.language).clipboardSentToast,
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            if (!sent && stillTargeted()) unsupportedClip(desktop.generation)
        }
        job.invokeOnCompletion { runCatching { grant?.release() } }
    }

    private fun detectImageExtension(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) return ".jpg"
        if (bytes.size >= 4 &&
            bytes[0] == 0x47.toByte() &&
            bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() &&
            bytes[3] == 0x38.toByte()
        ) return ".gif"
        if (bytes.size >= 12 &&
            bytes[0] == 0x52.toByte() &&
            bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() &&
            bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() &&
            bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() &&
            bytes[11] == 0x50.toByte()
        ) return ".webp"
        return ".png"
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    /**
     * §8.13 Diagnostic Report export: ONLY non-sensitive local connection & decoder telemetry.
     * NEVER includes screen pixels, clipboard content, or private keys.
     */
    private fun shareDiagnosticReport(includeLogs: Boolean = true) {
        val isZh = preferences.language == AppLanguage.ZH
        val st = session.state.value
        val stats = videoDecoder.stats.value
        val dm = resources.displayMetrics
        val recentLogs = if (!includeLogs) "" else try {
            val proc = Runtime.getRuntime().exec(
                arrayOf(
                    "logcat", "-d", "-t", "120",
                    "YoseiSession:I", "YoseiUdpTransport:I", "HevcVideoDecoder:I",
                    "OpusAudioPlayer:I", "OpusMicStreamer:I", "*:S"
                )
            )
            proc.inputStream.bufferedReader().readText().takeLast(6000)
        } catch (_: Exception) {
            "(logcat unavailable)"
        }
        val reportTitle = "${getString(R.string.app_name)} Diagnostic Report"
        val report = buildString {
            appendLine("=== $reportTitle ===")
            appendLine("Privacy: Contains NO screen pixels, NO clipboard data, NO private keys.")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            appendLine("Display: ${dm.widthPixels}x${dm.heightPixels} @ ${dm.density}x, size=${preferences.desktopSizes.read(session.desktopFeatures.state.value.pictureKey).name}, hz=${preferences.refreshHz}")
            appendLine("Session State: ${st::class.simpleName}")
            if (st is SessionState.Connected) {
                if (includeLogs) appendLine("Connected Mac: ${st.macName} (macOS ${st.macOSVersion}, Yosei ${st.appVersion})")
                else appendLine("macOS ${st.macOSVersion}, Yosei ${st.appVersion}")
                appendLine("Video: ${session.videoPath.value ?: "pending"}, UDP channel active=${session.udpActive.value}, RTT=${st.rttMs}ms")
            }
            appendLine("Video Decoder: ${stats.width}x${stats.height}, ${stats.fps} fps, frames=${stats.framesDecoded}")
            appendLine("Preferences: touch=${preferences.touchMode}, beside=${preferences.besideMode}, udp=${preferences.udpEnabled}, audio=${preferences.audioDestination}")
            appendLine()
            if (includeLogs) {
                appendLine("--- Recent Local Telemetry ---")
                append(recentLogs)
            }
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, reportTitle)
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(
            Intent.createChooser(
                shareIntent,
                if (isZh) "发送诊断报告" else "Send Diagnostic Report"
            )
        )
    }

    private fun loadSavedPrefs() {
        val sp = getSharedPreferences("yosei_ui_prefs_v3", Context.MODE_PRIVATE)
        val jsonRaw = sp.getString("prefs_json_v4", null)
        if (jsonRaw != null) {
            preferences = runCatching {
                PadUiLogic.deserializePreferences(JSONObject(jsonRaw))
            }.getOrDefault(PadPreferences())
            return
        }
        // Migrate legacy v3 keys with safe PadPreferences defaults (directTouchWhenMouseConnected = false)
        preferences = PadPreferences(
            language = runCatching { AppLanguage.valueOf(sp.getString("lang", "ZH") ?: "ZH") }.getOrDefault(AppLanguage.ZH),
            themeStyle = runCatching { YoseiThemeStyle.valueOf(sp.getString("theme", "BRONZE") ?: "BRONZE") }.getOrDefault(YoseiThemeStyle.BRONZE),
            darkMode = sp.getBoolean("dark", false),
            connectOnLaunch = sp.getBoolean("connectOnLaunch", false),
            keepCellularReady = sp.getBoolean("keepCellularReady", false),
            desktopSizes = DesktopSizes(DesktopStep.legacy(sp.getString("scale", "DEFAULT").orEmpty(), sp.getInt("hz", 60))),
            refreshHz = sp.getInt("hz", 60),
            besideMode = sp.getBoolean("beside", true),
            fillWindows = sp.getBoolean("fillWindows", true),
            showMacPreview = sp.getBoolean("showPreview", true),
            touchMode = runCatching { TouchMode.valueOf(sp.getString("touch", "TRACKPAD") ?: "TRACKPAD") }.getOrDefault(TouchMode.TRACKPAD),
            holdForSecondaryClick = sp.getBoolean("holdSecondary", true),
            trackpadSpeed = sp.getFloat("trackpadSpeed", 0.5f),
            scrollSpeed = sp.getFloat("scrollSpeed", 0.5f),
            naturalScrolling = sp.getBoolean("naturalScroll", true),
            pinchTarget = runCatching { PinchTarget.valueOf(sp.getString("pinch", "MAC_APP") ?: "MAC_APP") }.getOrDefault(PinchTarget.MAC_APP),
            controllerSkin = runCatching { ControllerSkin.valueOf(sp.getString("padSkin", "XBOX") ?: "XBOX") }.getOrDefault(ControllerSkin.XBOX),
            controllerRumble = sp.getBoolean("padRumble", true),
            appHaptics = sp.getBoolean("appHaptics", true),
            customKeyboardHaptics = sp.getBoolean("keyHaptics", true),
            showKeyboardOnTextField = sp.getBoolean("showKbOnText", false),
            clipboardSync = sp.getBoolean("clipboardSync", true),
            directTouchWhenMouseConnected = sp.getBoolean("directTouchWithMouse", false),
            keepSessionSeconds = sp.getInt("keepSessionSec", 25),
            udpEnabled = sp.getBoolean("udp", true)
        )
    }

    private fun savePrefs(p: PadPreferences) {
        val json = PadUiLogic.serializePreferences(p).toString()
        getSharedPreferences("yosei_ui_prefs_v3", Context.MODE_PRIVATE)
            .edit()
            .putString("prefs_json_v4", json)
            .apply()
    }

    private fun openExternalUrl(url: String) {
        if (!url.startsWith("https://")) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        clipboardChangedListener?.let {
            try { clipboardManager.removePrimaryClipChangedListener(it) } catch (_: Exception) {}
        }
        clipboardChangedListener = null
        hardwareMonitor.close()
        retention.close()
        pendingDesktop = null
        macDiscovery.stop()
        stopMicStream()
        touchController.cancelActiveGestures()
        session.disconnect()
        tailnetManager.stop(after = session.pendingDisconnect())
        audioPlayer.muted = true
        audioPlayer.stop()
        videoDecoder.release()
        super.onDestroy()
    }
}
