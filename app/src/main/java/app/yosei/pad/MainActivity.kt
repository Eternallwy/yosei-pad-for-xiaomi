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
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.io.ByteArrayOutputStream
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
import app.yosei.pad.crypto.MacUnlockStore
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.crypto.PairingStore
import app.yosei.pad.input.CustomKeyItem
import app.yosei.pad.input.CustomKeyStore
import app.yosei.pad.input.GamepadController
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
import app.yosei.pad.protocol.MacPreviewSnapshot
import app.yosei.pad.protocol.MacPreviewStore
import app.yosei.pad.protocol.SessionMediaCallbacks
import app.yosei.pad.protocol.SessionMode
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.VideoPath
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
import app.yosei.pad.ui.PadUiLogic
import app.yosei.pad.ui.PairingDialog
import app.yosei.pad.ui.RemoteDesktopScreen
import app.yosei.pad.ui.ScalePreset
import app.yosei.pad.ui.ScreenGamepadOverlay
import app.yosei.pad.ui.SettingsPage
import app.yosei.pad.ui.SettingsSheet
import app.yosei.pad.ui.YoseiPadTheme
import app.yosei.pad.ui.YoseiThemeStyle
import app.yosei.pad.ui.yoseiStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private lateinit var pairingStore: PairingStore
    private lateinit var unlockStore: MacUnlockStore
    private lateinit var previewStore: MacPreviewStore
    private lateinit var customKeyStore: CustomKeyStore
    private lateinit var macDiscovery: MacDiscovery
    private lateinit var tailnetManager: BuiltInTailnetManager
    private lateinit var videoDecoder: HevcVideoDecoder
    private lateinit var audioPlayer: OpusAudioPlayer
    private lateinit var micStreamer: OpusMicStreamer
    private lateinit var session: YoseiSession
    private lateinit var touchController: TouchInputController
    private lateinit var gamepadController: GamepadController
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

    private var activeTextureView: TextureView? = null
    private var backgroundGraceJob: Job? = null
    private var pendingMicEnable = false
    @Volatile private var lastClipboardFromMac: String? = null
    @Volatile private var lastClipboardUriFromMac: String? = null
    @Volatile private var lastClipboardImageHashFromMac: String? = null
    @Volatile private var lastSyncedToMacSignature: String? = null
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
            callbacks = object : SessionMediaCallbacks {
                override fun onVideoParamSets(paramSets: List<ByteArray>) {
                    videoDecoder.onParamSets(paramSets)
                }

                override fun onVideoFrame(frame: YoseiWire.DecodedVideoFrame) {
                    videoDecoder.onVideoFrame(frame)
                    session.markScreenStarted()
                }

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
            getFrontAppBundleId = { session.macApps.value.firstOrNull { it.isFront }?.bundleId }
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

        macDiscovery.start()
        tailnetManager.autoStartIfEnabled()

        // §8.2 Connect on Launch if enabled and a paired Mac exists
        if (preferences.connectOnLaunch && pairedMacs.isNotEmpty()) {
            val last = pairedMacs.first()
            session.connect(
                host = last.host,
                port = last.port,
                displayName = last.name,
                displayConfig = buildDisplayConfig(SessionMode.DESKTOP),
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
                    val paired = pairedMacs.firstOrNull {
                        it.host == host || it.tailscaleHost == host || it.name == name
                    }
                    val peerFallback = tailnetStatus.peers.firstOrNull { p ->
                        p.isMac && (p.hostName.equals(name, ignoreCase = true) || name.contains(p.hostName, ignoreCase = true))
                    }?.primaryIp.orEmpty()
                    val fallbackTs = paired?.preferredTailscaleAddress?.ifBlank { peerFallback } ?: peerFallback
                    session.connect(
                        host = host,
                        port = port,
                        displayName = name,
                        displayConfig = buildDisplayConfig(mode),
                        fallbackTailscaleHost = fallbackTs
                    )
                }

                // Re-read display metrics whenever orientation/window size changes (§5.3)
                val dm = remember(screenMetricsTick) { resources.displayMetrics }
                val pxW = dm.widthPixels
                val pxH = dm.heightPixels
                val (logicalW, logicalH) = PadUiLogic.computeLogicalDisplaySize(
                    pxWidth = pxW,
                    pxHeight = pxH,
                    scaleFactor = preferences.scalePreset.scale
                )

                val connectedState = sessionState as? SessionState.Connected
                val isConnected = connectedState != null
                val connectedMode = connectedState?.sessionMode
                val firstFrameReady = connectedState?.firstFrameReceived == true

                LaunchedEffect(isConnected, connectedMode, firstFrameReady, preferences.darkMode) {
                    val readyForSession = isConnected &&
                        (firstFrameReady || connectedMode != SessionMode.DESKTOP)
                    setImmersiveMode(readyForSession && connectedMode == SessionMode.DESKTOP)
                }

                // Run session startup/teardown ONCE per connection (not on every 2s RTT ping update!)
                LaunchedEffect(isConnected, connectedMode) {
                    if (isConnected && connectedMode != null) {
                        pairedMacs = pairingStore.listPairedMacs()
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
                            session.markScreenStarted()
                        }
                    } else {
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

                val updatePrefs: (PadPreferences) -> Unit = { newP ->
                    val oldP = preferences
                    preferences = newP
                    applyTouchPrefs(newP)
                    savePrefs(newP)
                    if (oldP.autoUnlockOnLockScreen != newP.autoUnlockOnLockScreen) {
                        session.setAutoUnlockEnabled(newP.autoUnlockOnLockScreen)
                    }
                    if (session.state.value is SessionState.Connected) {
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
                        if (oldP.scalePreset != newP.scalePreset || oldP.refreshHz != newP.refreshHz) {
                            val mode = (session.state.value as? SessionState.Connected)?.sessionMode ?: SessionMode.DESKTOP
                            session.updateDisplayConfig(buildDisplayConfig(mode))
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
                        capturePreviewAndDisconnect(cur.host, cur.macName)
                    } else {
                        performDisconnect()
                    }
                }

                val rootView = LocalView.current
                var settingsBackdrop by remember { mutableStateOf<LiveBackdropSnapshot?>(null) }

                fun openSettingsSheet(page: SettingsPage) {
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
                                        udpActive = udpActive,
                                        logicalWidth = logicalW,
                                        logicalHeight = logicalH,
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
                                        onSetScalePreset = { p -> updatePrefs(preferences.copy(scalePreset = p)) },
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
                                        connected = s,
                                        videoStatsFlow = videoDecoder.stats,
                                        udpActive = videoPath == VideoPath.UDP,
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
                                        onSetScalePreset = { p -> updatePrefs(preferences.copy(scalePreset = p)) },
                                        onSetTouchMode = { m -> updatePrefs(preferences.copy(touchMode = m)) },
                                        onSetQualityMode = { q -> updatePrefs(preferences.copy(qualityMode = q)) },
                                        onSetBesideMode = { b -> updatePrefs(preferences.copy(besideMode = b)) },
                                        onBringWindowsHere = { id -> session.bringWindowHere(id) },
                                        onRefreshAppsWindows = { session.requestAppsAndWindows() },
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
                                            pairingStore.removePairedMac(key)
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
                                    pairingStore.removePairedMac(key)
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
                        preferences = preferences,
                        pairedMacs = pairedMacs,
                        customKeys = customKeys,
                        screenPxWidth = pxW,
                        screenPxHeight = pxH,
                        initialPage = page,
                        backdrop = settingsBackdrop,
                        tailnetStatus = tailnetStatus,
                        tailnetProbes = tailnetProbes,
                        macTailnetInfo = macTailnetInfo,
                        unlockState = unlockState,
                        connectedMacName = (sessionState as? SessionState.Connected)?.macName.orEmpty(),
                        isSessionConnected = sessionState is SessionState.Connected,
                        onPreferencesChange = updatePrefs,
                        onClearPreviews = {
                            previewStore.clearAll()
                            previews = emptyMap()
                        },
                        onAddCustomKey = { item -> customKeys = customKeyStore.add(item) },
                        onRemoveCustomKey = { id -> customKeys = customKeyStore.remove(id) },
                        onTryControllerSandbox = { controllerSandboxOpen = true },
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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        screenMetricsTick++
        // §5.3: Auto-reflow macOS virtual display on tablet rotation / split-window resize via t="canvas"
        val cur = session.state.value as? SessionState.Connected
        if (cur != null && cur.sessionMode == SessionMode.DESKTOP) {
            Handler(Looper.getMainLooper()).postDelayed({
                if (session.state.value is SessionState.Connected) {
                    session.updateDisplayConfig(buildDisplayConfig(SessionMode.DESKTOP))
                }
            }, 120L)
        }
    }

    override fun onStart() {
        super.onStart()
        // Returned within 25s grace window -> cancel pending auto-disconnect! (§8.5)
        backgroundGraceJob?.cancel()
        backgroundGraceJob = null
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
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

    override fun onStop() {
        super.onStop()
        // §8.5 & §9: Keep session alive for 25s when leaving; keep indefinitely if AI Agents are active!
        if (session.state.value is SessionState.Connected) {
            backgroundGraceJob?.cancel()
            backgroundGraceJob = lifecycleScope.launch {
                delay(preferences.keepSessionSeconds * 1000L)
                val agentsBusy = session.agentState.value.activeAgents.isNotEmpty()
                if (!agentsBusy && session.state.value is SessionState.Connected) {
                    performDisconnect()
                }
            }
        }
    }

    private fun capturePreviewAndDisconnect(host: String, macName: String) {
        val tv = activeTextureView
        if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
            try {
                val targetW = 640
                val targetH = ((tv.height.toFloat() / tv.width) * targetW).roundToInt().coerceIn(240, 800)
                val bmp = tv.getBitmap(targetW, targetH)
                if (bmp != null) {
                    previewStore.savePreview(host, bmp)
                    pairedMacs.firstOrNull { it.host == host || it.name == macName }?.let {
                        previewStore.savePreview(it.keyBase64, bmp)
                    }
                    reloadPreviews()
                }
            } catch (_: Exception) {
            }
        }
        performDisconnect()
    }

    private fun performDisconnect() {
        stopMicStream()
        session.disconnect()
        videoDecoder.release()
    }

    private fun reloadPreviews() {
        val map = LinkedHashMap<String, MacPreviewSnapshot>()
        for (pm in pairedMacs) {
            previewStore.loadPreview(pm.keyBase64)?.let { map[pm.keyBase64] = it }
            previewStore.loadPreview(pm.host)?.let { map[pm.host] = it }
        }
        previewStore.loadPreview("10.0.2.2")?.let { map["10.0.2.2"] = it }
        previews = map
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

    private fun buildDisplayConfig(mode: SessionMode): DisplayConfig {
        val (pxW, pxH) = currentWindowPixelSize()
        val (wPts, hPts) = PadUiLogic.computeLogicalDisplaySize(
            pxWidth = pxW,
            pxHeight = pxH,
            scaleFactor = preferences.scalePreset.scale
        )
        return DisplayConfig(
            widthPoints = wPts,
            heightPoints = hPts,
            scale = 2.0, // Always integer Retina 2x for Mac CGVirtualDisplay HiDPI
            hz = preferences.refreshHz,
            beside = preferences.besideMode,
            audioEnabled = !preferences.besideMode || preferences.audioDestination != AudioDestination.MAC,
            udpEnabled = preferences.udpEnabled,
            qualityMode = preferences.qualityMode,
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
        val clip = try {
            clipboardManager.primaryClip
        } catch (_: Exception) {
            null
        }
        if (clip == null || clip.itemCount <= 0) {
            if (sendPasteAfter) session.sendOrderedPasteCommand()
            return
        }
        val item = clip.getItemAt(0)
        val uri = item.uri
        val desc = clip.description
        val resolvedMime = if (uri != null) contentResolver.getType(uri) else null
        val isImage = uri != null && (
            resolvedMime?.startsWith("image/") == true ||
                desc.hasMimeType("image/*") ||
                isImageUriExtension(uri)
            )
        val rawText = if (!isImage) {
            item.text?.toString() ?: item.coerceToText(this)?.toString()
        } else {
            null
        }

        // Prevent echo loops when Android fires OnPrimaryClipChangedListener / focus regain
        // for content that just came from Mac, or duplicate focus-regain sends.
        if (!sendPasteAfter) {
            if (uri != null && uri.toString() == lastClipboardUriFromMac) return
            if (!isImage && rawText != null && rawText == lastClipboardFromMac) return
            val sig = if (uri != null) "uri:$uri" else if (rawText != null) "text:$rawText" else null
            if (skipIfUnchanged && sig != null && sig == lastSyncedToMacSignature) return
        }

        val onDone: (() -> Unit)? = if (sendPasteAfter) {
            // Strictly ordered over TCP after direct 0x05 OR final 0x08 chunk ACK so ⌘V never overtakes payload
            { session.sendOrderedPasteCommand() }
        } else {
            null
        }

        lifecycleScope.launch(Dispatchers.IO) {
            if (isImage) {
                val imageUri = uri ?: return@launch
                val png = encodeUriToPngBytes(imageUri)
                if (png != null && png.isNotEmpty()) {
                    val hash = sha256Hex(png)
                    if (!sendPasteAfter && hash == lastClipboardImageHashFromMac) return@launch
                    lastSyncedToMacSignature = "uri:$imageUri"
                    Log.i("YoseiClipboard", "Sending tablet clipboard image to Mac (${png.size} bytes)")
                    session.sendClipboardImage(png, name = "image.png", onComplete = onDone)
                    return@launch
                }
                if (sendPasteAfter) session.sendOrderedPasteCommand()
                return@launch
            }
            if (!rawText.isNullOrEmpty()) {
                lastSyncedToMacSignature = "text:$rawText"
                Log.i("YoseiClipboard", "Sending tablet clipboard text to Mac (${rawText.length} chars)")
                session.sendClipboardText(rawText, onComplete = onDone)
            } else if (sendPasteAfter) {
                session.sendOrderedPasteCommand()
            }
        }
    }

    private fun handleDroppedContent(dragEvent: DragEvent, normX: Float, normY: Float) {
        val clip = dragEvent.clipData ?: return
        if (session.state.value !is SessionState.Connected || clip.itemCount <= 0) return

        // CRITICAL (Android 7+/11+ package visibility & URI grant): MUST request DragAndDropPermissions
        // synchronously inside ACTION_DROP BEFORE querying contentResolver.getType() or openInputStream(),
        // otherwise cross-app screenshot/gallery/중转站 providers fail with "Failed to find provider info"!
        val dropPermissions = try {
            requestDragAndDropPermissions(dragEvent)
        } catch (e: Exception) {
            Log.w("YoseiClipboard", "requestDragAndDropPermissions failed: ${e.message}")
            null
        }

        // Move Mac pointer to drop location and click to focus the target Mac window
        val x = normX.toDouble()
        val y = normY.toDouble()
        session.sendControl(YoseiWire.buildPointerControl("move", x, y))
        session.sendControl(YoseiWire.buildPointerControl("down", x, y, button = 0))
        session.sendControl(YoseiWire.buildPointerControl("up", x, y, button = 0))

        val item = clip.getItemAt(0)
        val uri = item.uri
        val desc = clip.description
        val resolvedMime = if (uri != null) {
            try { contentResolver.getType(uri) } catch (_: Exception) { null }
        } else null
        val isImage = uri != null && (
            resolvedMime?.startsWith("image/") == true ||
                desc?.hasMimeType("image/*") == true ||
                isImageUriExtension(uri)
            )
        val fallbackText = if (!isImage) {
            item.text?.toString() ?: item.coerceToText(this)?.toString()
        } else null
        Log.i(
            "YoseiClipboard",
            "Drop received: uri=$uri mime=$resolvedMime descMimes=${desc?.mimeTypeCount ?: 0} isImage=$isImage permGranted=${dropPermissions != null}"
        )
        performAppHaptic()

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (isImage) {
                    val imageUri = uri ?: return@launch
                    val png = encodeUriToPngBytes(imageUri)
                    if (png != null && png.isNotEmpty()) {
                        Log.i("YoseiClipboard", "Sending dropped image to Mac (${png.size} bytes)")
                        session.sendClipboardImage(png, name = "image.png") {
                            lifecycleScope.launch(Dispatchers.IO) {
                                delay(90L)
                                session.sendOrderedPasteCommand()
                            }
                            runOnUiThread {
                                val s = yoseiStrings(preferences.language)
                                Toast.makeText(this@MainActivity, s.clipboardSentToast, Toast.LENGTH_SHORT).show()
                            }
                        }
                        return@launch
                    } else {
                        Log.w("YoseiClipboard", "Dropped image URI unreadable or empty: $imageUri")
                    }
                }
                if (!fallbackText.isNullOrEmpty()) {
                    Log.i("YoseiClipboard", "Sending dropped text to Mac (${fallbackText.length} chars)")
                    session.sendClipboardText(fallbackText) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            delay(90L)
                            session.sendOrderedPasteCommand()
                        }
                        runOnUiThread {
                            val s = yoseiStrings(preferences.language)
                            Toast.makeText(this@MainActivity, s.clipboardSentToast, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } finally {
                try {
                    dropPermissions?.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun isImageUriExtension(uri: Uri): Boolean {
        val path = (uri.lastPathSegment ?: uri.path ?: "").lowercase()
        return path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".jpeg") ||
            path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".heic") ||
            path.endsWith(".heif") || path.endsWith(".bmp")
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

    private fun encodeUriToPngBytes(uri: Uri): ByteArray? = try {
        val raw = (
            try {
                contentResolver.openInputStream(uri)?.use { it.readBytes() }
            } catch (_: Exception) {
                null
            } ?: try {
                contentResolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.use { afd ->
                    afd.createInputStream().use { it.readBytes() }
                }
            } catch (_: Exception) {
                null
            }
            ) ?: return null
        if (raw.isEmpty()) return null
        // Fast path: already PNG and <= 16 MB -> send directly without re-encoding
        val isPng = raw.size >= 8 &&
            raw[0] == 0x89.toByte() &&
            raw[1] == 0x50.toByte() &&
            raw[2] == 0x4E.toByte() &&
            raw[3] == 0x47.toByte()
        if (isPng && raw.size <= 16 * 1024 * 1024) {
            return raw
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        var sampleSize = 1
        val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxSide / sampleSize > 4096) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 95, out)
        bmp.recycle()
        out.toByteArray()
    } catch (e: Exception) {
        Log.w("YoseiClipboard", "Failed to read tablet clipboard image URI: ${e.message}")
        null
    }

    /**
     * §8.13 Diagnostic Report export: ONLY non-sensitive local connection & decoder telemetry.
     * NEVER includes screen pixels, clipboard content, or private keys.
     */
    private fun shareDiagnosticReport() {
        val isZh = preferences.language == AppLanguage.ZH
        val st = session.state.value
        val stats = videoDecoder.stats.value
        val dm = resources.displayMetrics
        val recentLogs = try {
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
            appendLine("Display: ${dm.widthPixels}x${dm.heightPixels} @ ${dm.density}x, preset=${preferences.scalePreset.name}, hz=${preferences.refreshHz}")
            appendLine("Session State: ${st::class.simpleName}")
            if (st is SessionState.Connected) {
                appendLine("Connected Mac: ${st.macName} (macOS ${st.macOSVersion}, Yosei ${st.appVersion})")
                appendLine("Video: ${session.videoPath.value ?: "pending"}, UDP channel active=${session.udpActive.value}, RTT=${st.rttMs}ms")
            }
            appendLine("Video Decoder: ${stats.width}x${stats.height}, ${stats.fps} fps, frames=${stats.framesDecoded}")
            appendLine("Preferences: touch=${preferences.touchMode}, beside=${preferences.besideMode}, udp=${preferences.udpEnabled}, audio=${preferences.audioDestination}")
            appendLine()
            appendLine("--- Recent Local Telemetry ---")
            append(recentLogs)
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
            scalePreset = runCatching { ScalePreset.valueOf(sp.getString("scale", "DEFAULT") ?: "DEFAULT") }.getOrDefault(ScalePreset.DEFAULT),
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
        super.onDestroy()
        clipboardChangedListener?.let {
            try { clipboardManager.removePrimaryClipChangedListener(it) } catch (_: Exception) {}
        }
        clipboardChangedListener = null
        backgroundGraceJob?.cancel()
        macDiscovery.stop()
        stopMicStream()
        session.disconnect()
        tailnetManager.stop()
        audioPlayer.muted = true
        audioPlayer.stop()
        videoDecoder.release()
    }
}
