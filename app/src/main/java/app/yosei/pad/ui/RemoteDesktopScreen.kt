package app.yosei.pad.ui

import android.content.ClipData
import android.graphics.SurfaceTexture
import android.view.DragEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.yosei.pad.input.AppShortcuts
import app.yosei.pad.input.CustomKeyItem
import app.yosei.pad.input.CustomKeyStore
import app.yosei.pad.input.GamepadSnapshot
import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.forFrontApp
import app.yosei.pad.input.TouchInputController
import app.yosei.pad.input.KeyboardPanel
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.NativeCursorMode
import app.yosei.pad.media.HevcVideoDecoder
import app.yosei.pad.media.VideoStats
import app.yosei.pad.protocol.AgentAskRequest
import app.yosei.pad.protocol.AgentSessionState
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.MacAppItem
import app.yosei.pad.protocol.MacUnlockPhase
import app.yosei.pad.protocol.MacUnlockSessionState
import app.yosei.pad.protocol.MacWindowItem
import app.yosei.pad.protocol.QualityMode
import app.yosei.pad.protocol.RemoteCursorState
import app.yosei.pad.protocol.MacDesktopFeatures
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.SystemEdgeState
import app.yosei.pad.protocol.YoseiWire
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.roundToInt

private val AGENT_COLORS = listOf(
    Color(0xFFA88668), Color(0xFF4CAEE8), Color(0xFF52CC8A),
    Color(0xFFC98BF0), Color(0xFFFF9F0A), Color(0xFFFF6B6B)
)

/**
 * Full Yosei iOS/iPadOS Session Screen reproducing plates/02-connect-session.png,
 * 10-session-panel.png, 11-keyboard.png, and §4, §6, §7, §9, §10.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RemoteDesktopScreen(
    localSheetOpen: Boolean,
    onOverlayChanged: (Boolean) -> Unit,
    connected: SessionState.Connected,
    desktopFeatures: MacDesktopFeatures,
    videoStatsFlow: StateFlow<VideoStats>,
    logicalWidth: Int,
    logicalHeight: Int,
    cursorStateFlow: StateFlow<RemoteCursorState>,
    pointerLifted: Boolean,
    controlsVisible: Boolean,
    onToggleControls: () -> Unit,
    viewportZoom: Float,
    preferences: PadPreferences,
    macApps: List<MacAppItem>,
    macWindows: List<MacWindowItem>,
    readingWindows: Boolean,
    customKeys: List<CustomKeyItem>,
    edgeState: SystemEdgeState,
    agentState: AgentSessionState,
    audioDestination: AudioDestination,
    macTextFieldFocused: Boolean = false,
    unlockState: MacUnlockSessionState = MacUnlockSessionState(),
    micActive: Boolean,
    micLevelFlow: StateFlow<Float>,
    stickyMods: Long,
    decoder: HevcVideoDecoder,
    touchController: TouchInputController,
    onTextureViewReady: (TextureView?) -> Unit,
    onDropExternalClip: (DragEvent, Float, Float) -> Unit = { _, _, _ -> },
    onResetViewportZoom: () -> Unit,
    onHapticApp: () -> Unit,
    onHapticKey: () -> Unit,
    onTriggerDictate: () -> Unit,
    onToggleTouchMode: () -> Unit,
    onPasteToMac: () -> Unit,
    onToggleEdge: (String) -> Unit,
    onSwitchToKeysOnly: () -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onTriggerManualUnlock: () -> Unit = {},
    onSetTouchMode: (TouchMode) -> Unit,
    onSetQualityMode: (QualityMode) -> Unit,
    onSetBesideMode: (Boolean) -> Unit,
    onOpenMacWindows: (Boolean) -> Boolean,
    onChooseMacWindow: (MacWindowItem) -> Unit,
    onDismissMacWindows: () -> Unit,
    onActivateMacApp: (String) -> Unit,
    onSetAudioDestination: (AudioDestination) -> Unit,
    onSetGameOverlayMode: (GameSessionOverlayMode) -> Unit,
    onGamepadSnapshot: (GamepadSnapshot) -> Unit,
    onToggleMic: () -> Unit,
    onAgentAction: (action: String, agentId: String?) -> Unit,
    onAnswerAgentAsk: (allow: Boolean, alwaysAllow: Boolean) -> Unit,
    onToggleStickyMod: (Long) -> Unit,
    onSendKeyTap: (macVk: Int, mods: Long) -> Unit,
    onSendText: (String) -> Unit,
    onSendMedia: (String) -> Unit,
    onAddCustomKey: (CustomKeyItem) -> Unit,
    onRequestKeyframe: () -> Unit,
    onHiddenImeBufferChanged: (Boolean) -> Unit = {},
    onDisconnect: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val isZh = preferences.language == AppLanguage.ZH
    val keyboardController = LocalSoftwareKeyboardController.current
    val imeFocusRequester = remember { FocusRequester() }

    var showSessionPanel by remember { mutableStateOf(false) }
    val panelTransition = remember { MutableTransitionState(false) }
    panelTransition.targetState = showSessionPanel
    // Keep input and remote IME forwarding suppressed through the very last exit frame.
    val panelPresent = showSessionPanel || panelTransition.currentState || !panelTransition.isIdle
    var showShortcutsMenu by remember { mutableStateOf(false) }
    var showAppSwitcher by remember { mutableStateOf(false) }
    var windowsOnly by remember { mutableStateOf(false) }
    val hardware = LocalInputHardware.current
    var keyboardPanel by remember { mutableStateOf(KeyboardPanel.HIDDEN) }
    val keyboardOpen = keyboardPanel.visible

    // Back also toggles controls on tablets that reserve multi-finger gestures.
    BackHandler(enabled = !keyboardOpen &&
        !panelPresent && !showShortcutsMenu && !showAppSwitcher &&
        !(preferences.gameOverlayMode == GameSessionOverlayMode.CONTROLLER &&
            preferences.controllerPlacement == ControllerInSessionPlacement.CONTROLLER_ONLY)
    ) { onToggleControls() }

    BackHandler(enabled = panelPresent || showShortcutsMenu || showAppSwitcher || keyboardOpen) {
        when {
            showShortcutsMenu -> showShortcutsMenu = false
            showAppSwitcher -> showAppSwitcher = false
            panelPresent -> showSessionPanel = false
            keyboardOpen -> keyboardPanel = keyboardPanel.dismiss(macTextFieldFocused)
        }
    }

    var showContextKeysRow by remember { mutableStateOf(true) }
    var agentBannerExpanded by remember { mutableStateOf(false) }
    var recordCustomKeyForBundle by remember { mutableStateOf<String?>(null) }
    val localOverlay = localSheetOpen || panelPresent || showShortcutsMenu || showAppSwitcher ||
        keyboardOpen || recordCustomKeyForBundle != null || agentState.pendingAsk != null
    DisposableEffect(localOverlay) {
        onOverlayChanged(localOverlay)
        onDispose { if (localOverlay) onOverlayChanged(false) }
    }

    var liveTextureView by remember { mutableStateOf<TextureView?>(null) }
    var videoBoundsInRoot by remember { mutableStateOf(Rect.Zero) }
    var externalDragHovering by remember { mutableStateOf(false) }

    val needGlassBackdrop = panelPresent || showShortcutsMenu || showAppSwitcher ||
        keyboardOpen || viewportZoom > 1.02f || agentState.pendingAsk != null
    val glassBackdrop = rememberLiveVideoBackdrop(
        textureView = liveTextureView,
        videoBoundsInRoot = videoBoundsInRoot,
        active = needGlassBackdrop
    )

    // Hidden IME bridge text state: starts empty (no leading space sentinel that triggers emoji
    // bars like WeType's 🤣) and keeps committed context verbatim so CJK associative prediction (联想)
    // and auto-correct work natively. Backspace on an empty buffer is forwarded via KEYCODE_DEL.
    var imeFieldValue by remember { mutableStateOf(TextFieldValue(text = "", selection = TextRange.Zero)) }
    var imeCommittedText by remember { mutableStateOf("") }

    val frontApp = remember(macApps) { macApps.firstOrNull { it.isFront } }
    val frontBundleId = frontApp?.bundleId
    val (appGroupName, appShortcuts) = remember(frontBundleId) {
        AppShortcuts.forBundle(frontBundleId)
    }

    val editingOverlay = localSheetOpen || panelPresent || showShortcutsMenu || showAppSwitcher ||
        recordCustomKeyForBundle != null || agentState.pendingAsk != null ||
        (preferences.gameOverlayMode == GameSessionOverlayMode.CONTROLLER &&
            preferences.controllerPlacement == ControllerInSessionPlacement.CONTROLLER_ONLY)
    val composing = imeFieldValue.composition != null
    LaunchedEffect(macTextFieldFocused, preferences.showKeyboardOnTextField, hardware.keyboard, editingOverlay, composing) {
        keyboardPanel = keyboardPanel.update(macTextFieldFocused, preferences.showKeyboardOnTextField,
            hardware.keyboard, editingOverlay, composing)
    }

    LaunchedEffect(keyboardOpen) {
        if (keyboardOpen) {
            try {
                imeFocusRequester.requestFocus()
                keyboardController?.show()
            } catch (_: Exception) {
            }
        } else {
            keyboardController?.hide()
            imeFieldValue = TextFieldValue(text = "", selection = TextRange.Zero)
            imeCommittedText = ""
            onHiddenImeBufferChanged(false)
        }
    }

    // If Game Controller is set to CONTROLLER_ONLY in session, show full-screen controller (§10)
    if (preferences.gameOverlayMode == GameSessionOverlayMode.CONTROLLER &&
        preferences.controllerPlacement == ControllerInSessionPlacement.CONTROLLER_ONLY
    ) {
        ScreenGamepadOverlay(
            skin = preferences.controllerSkin,
            isDedicatedScreen = true,
            title = "${connected.macName} · ${preferences.controllerSkin.label}",
            onSnapshot = onGamepadSnapshot,
            onHaptic = { if (preferences.controllerRumble) onHapticApp() },
            onClose = { onSetGameOverlayMode(GameSessionOverlayMode.OFF) }
        )
        return
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .imePadding()
    ) {
        // §4.1 Pure-Black Top Control Bar (hides cleanly on 4-finger tap or ⌃⌥⌘C)
        AnimatedVisibility(
            visible = controlsVisible,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.Black)
                    .statusBarsPadding()
                    .height(44.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left cluster: 听写 | 触摸模式状态按钮 | 键盘
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TopBarIconBtn(
                        icon = YoseiIcons.Waveform,
                        contentDesc = if (isZh) "听写" else "Dictate",
                        onClick = {
                            onHapticApp()
                            onTriggerDictate()
                        }
                    )

                    // Touch Mode Status Button (sleek minimal iOS dark-glass capsule)
                    Surface(
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.12f),
                        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.16f)),
                        modifier = Modifier
                            .height(30.dp)
                            .clickable {
                                onHapticApp()
                                onToggleTouchMode()
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = if (preferences.touchMode == TouchMode.DIRECT) {
                                    YoseiIcons.PointerDirect
                                } else {
                                    YoseiIcons.PointerTrackpad
                                },
                                contentDescription = null,
                                tint = Color.White.copy(alpha = 0.92f),
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = when (preferences.touchMode) {
                                    TouchMode.DIRECT -> if (isZh) "直接" else "Direct"
                                    TouchMode.TRACKPAD -> if (isZh) "触控板" else "Trackpad"
                                    TouchMode.LAPTOP_SPLIT -> if (isZh) "分屏" else "Split"
                                },
                                color = Color.White.copy(alpha = 0.92f),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    TopBarIconBtn(
                        icon = YoseiIcons.Keyboard,
                        highlighted = keyboardOpen,
                        contentDesc = if (isZh) "键盘" else "Keyboard",
                        onClick = {
                            onHapticApp()
                            keyboardPanel = keyboardPanel.toggle(macTextFieldFocused)
                        }
                    )
                    if (hardware.keyboard && preferences.showEscWithPhysicalKeyboard && !keyboardOpen) {
                        MacKeyRowPill("Esc") {
                            onHapticKey()
                            onSendKeyTap(MacKeyMap.KVK_ESCAPE, 0L)
                        }
                    }
                }

                // Center subtle telemetry / live mic dot
                Spacer(Modifier.weight(1f))
                if (micActive) {
                    Surface(
                        shape = CircleShape,
                        color = palette.success.copy(alpha = 0.22f),
                        modifier = Modifier.clickable { showSessionPanel = true }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(palette.success)
                            )
                            Icon(
                                imageVector = YoseiIcons.MicOn,
                                contentDescription = null,
                                tint = palette.success,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = if (isZh) "麦克风" else "MIC",
                                color = palette.success,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))

                // Right cluster: 在 Mac 上粘贴 | 程序坞 | 更多 (⋯)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    TopBarIconBtn(
                        icon = YoseiIcons.PasteClipboard,
                        contentDesc = if (isZh) "在 Mac 上粘贴" else "Paste on Mac",
                        onClick = {
                            onHapticApp()
                            onPasteToMac()
                        }
                    )
                    TopBarIconBtn(
                        icon = YoseiIcons.DockEdge,
                        highlighted = edgeState.dockVisible,
                        contentDesc = if (isZh) "程序坞" else "Dock",
                        onClick = {
                            onHapticApp()
                            onToggleEdge("dock")
                        }
                    )
                    TopBarIconBtn(
                        icon = YoseiIcons.MoreHoriz,
                        contentDesc = if (isZh) "会话面板" else "Session Panel",
                        onClick = {
                            onHapticApp()
                            showSessionPanel = true
                        }
                    )
                }
            }
        }

        // §4.3 Mac Screen Content Area
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color.Black)
        ) {
            // Only resolution changes affect layout. Do not recompose for bitrate or FPS.
            val frameFlow = remember(videoStatsFlow) {
                videoStatsFlow.map { it.width to it.height }.distinctUntilChanged()
            }
            val frame by frameFlow.collectAsState(initial = 0 to 0)
            val knownFrame = frame.first > 0 && frame.second > 0
            val (viewW, viewH) = PadUiLogic.fitDesktop(
                constraints.maxWidth, constraints.maxHeight,
                if (knownFrame) frame.first else logicalWidth,
                if (knownFrame) frame.second else logicalHeight
            )
            val density = LocalDensity.current

            // Invisible native Android IME input bridge (§7.1: preserves CJK composition & associative prediction!)
            if (keyboardOpen) {
                BasicTextField(
                    value = imeFieldValue,
                    onValueChange = { updated ->
                        val diff = PadUiLogic.processImeBridgeUpdate(
                            previousCommittedText = imeCommittedText,
                            updatedText = updated.text,
                            hasComposition = updated.composition != null,
                            stickyMods = stickyMods
                        )
                        repeat(diff.backspaces) {
                            onSendKeyTap(MacKeyMap.KVK_DELETE, stickyMods)
                        }
                        if (diff.shortcutVk != null) {
                            onSendKeyTap(diff.shortcutVk, diff.shortcutMods)
                        } else {
                            if (diff.textToSend.isNotEmpty()) onSendText(diff.textToSend)
                            if (diff.sendReturn) onSendKeyTap(MacKeyMap.KVK_RETURN, stickyMods)
                        }
                        imeCommittedText = diff.nextCommittedText
                        imeFieldValue = if (diff.keepUpdatedField) {
                            updated
                        } else {
                            TextFieldValue(
                                text = diff.nextCommittedText,
                                selection = TextRange(diff.nextCommittedText.length)
                            )
                        }
                        onHiddenImeBufferChanged(imeFieldValue.text.isNotEmpty())
                    },
                    textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                    cursorBrush = SolidColor(Color.Transparent),
                    modifier = Modifier
                        .size(1.dp)
                        .focusRequester(imeFocusRequester)
                )
            }

            // Keep the cursor, drag target and touch coordinates in the video's exact bounds.
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(with(density) { viewW.toDp() }, with(density) { viewH.toDp() })
                    .clipToBounds()
            ) {
                // Live HEVC Mac TextureView (composes cleanly with Compose zoom, liquid-glass sheets & preview capture)
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            liveTextureView = this
                            onTextureViewReady(this)
                            var currentSurface: Surface? = null
                            val desktopGeneration = desktopFeatures.state.value.generation
                            var awaitingPresentation = !desktopFeatures.state.value.framePresented
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    currentSurface?.release()
                                    val s = Surface(st)
                                    currentSurface = s
                                    decoder.attachSurface(s)
                                    onRequestKeyframe()
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                    touchController.onNativeSurfaceSizeChanged(width, height)
                                    // MediaCodec renders directly into the same SurfaceTexture; no reconfigure needed
                                }

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    touchController.cancelNativeTouch()
                                    desktopFeatures.wallpaper.surfaceDetached()
                                    liveTextureView = null
                                    onTextureViewReady(null)
                                    decoder.attachSurface(null)
                                    currentSurface?.release()
                                    currentSurface = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                    decoder.stills.paintedMotion(st.timestamp)
                                    if (awaitingPresentation && decoder.surfaceStats(st.timestamp) != null) {
                                        awaitingPresentation = false
                                        desktopFeatures.framePresented(desktopGeneration)
                                    }
                                    val wallpaper = desktopFeatures.wallpaper
                                    val transition = wallpaper.view.value
                                    if (transition.localResize) {
                                        if (transition.liveBridge || transition.imageFrames != null) {
                                            val pts = st.timestamp
                                            wallpaper.rendered(decoder.surfaceStats(pts), transition, pts)
                                        } else wallpaper.rendered(decoder.stats.value, transition)
                                    }
                                }
                            }
                            setOnTouchListener { v, ev ->
                                val consumed = touchController.onTouchEvent(ev, v.width, v.height)
                                // Request per-gesture low-latency input only after a native grant.
                                if (ev.actionMasked == MotionEvent.ACTION_DOWN && touchController.hasNativeGesture) {
                                    v.requestUnbufferedDispatch(ev)
                                }
                                consumed
                            }
                            setOnHoverListener { v, ev ->
                                touchController.onHoverEvent(ev, v.width, v.height)
                            }
                            setOnGenericMotionListener { v, ev ->
                                touchController.onGenericMotionEvent(ev, v.width, v.height)
                            }
                            setOnContextClickListener { true }
                            // §6.7 Cross-App Drag & Drop onto Mac screen
                            setOnDragListener { v, ev ->
                                when (ev.action) {
                                    DragEvent.ACTION_DRAG_STARTED -> true
                                    DragEvent.ACTION_DRAG_ENTERED -> {
                                        externalDragHovering = true
                                        true
                                    }
                                    DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
                                        externalDragHovering = false
                                        true
                                    }
                                    DragEvent.ACTION_DROP -> {
                                        externalDragHovering = false
                                        val clip = ev.clipData
                                        if (clip != null && clip.itemCount > 0 && v.width > 0 && v.height > 0) {
                                            val nx = (ev.x / v.width.toFloat()).coerceIn(0f, 1f)
                                            val ny = (ev.y / v.height.toFloat()).coerceIn(0f, 1f)
                                            onDropExternalClip(ev, nx, ny)
                                            true
                                        } else false
                                    }
                                    else -> true
                                }
                            }
                        }.let { live -> decoder.stills.wrap(live) }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .onGloballyPositioned { coords ->
                            videoBoundsInRoot = coords.boundsInRoot()
                        }
                        .graphicsLayer(
                            scaleX = viewportZoom,
                            scaleY = viewportZoom
                        )
                )

                // Short transition on a real canvas change or an explicit host hold.
                WallpaperTransition(desktopFeatures)

                // §6.7 Cross-App Drag & Drop hover outline
                if (externalDragHovering) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(8.dp)
                            .border(2.dp, palette.accent.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                            .background(palette.accent.copy(alpha = 0.08f), RoundedCornerShape(16.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        LiquidGlassSurface(
                            cornerRadius = 18.dp,
                            backdrop = glassBackdrop,
                            blurRadius = 18.dp,
                            tintAlpha = 0.48f,
                            shadowElevation = 14.dp
                        ) {
                            Text(
                                text = if (isZh) "松开以粘贴到 Mac" else "Drop to Paste on Mac",
                                color = palette.textPrimary,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp)
                            )
                        }
                    }
                }

                // Remote Mac Cursor + Pointer Lift Ring (§8.6) — isolated leaf composable so 120Hz cursor updates
                // never recompose RemoteDesktopScreen or MainActivity!
                RemoteCursorOverlay(
                    cursorStateFlow = cursorStateFlow,
                    nativeModeFlow = touchController.nativeCursorMode,
                    touchMode = preferences.touchMode,
                    pointerLifted = pointerLifted,
                    viewW = viewW,
                    viewH = viewH,
                    viewportZoom = viewportZoom
                )
            }

            // §4.4 Zoom Minimap ("Mac 屏幕示意图", Liquid Glass floating card — only shown when zoomed)
            if (viewportZoom > 1.02f) {
                LiquidGlassSurface(
                    cornerRadius = 16.dp,
                    backdrop = glassBackdrop,
                    blurRadius = 20.dp,
                    tintAlpha = 0.48f,
                    shadowElevation = 12.dp,
                    onClick = {
                        onHapticApp()
                        onResetViewportZoom()
                    },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 14.dp, end = 14.dp)
                        .width(126.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(palette.coverBottom.copy(alpha = 0.55f))
                                .border(1.dp, palette.borderSubtle, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            val frac = (1f / viewportZoom).coerceIn(0.32f, 1f)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(frac)
                                    .fillMaxHeight(frac)
                                    .clip(RoundedCornerShape(5.dp))
                                    .border(1.5.dp, palette.accent, RoundedCornerShape(5.dp))
                                    .background(palette.accent.copy(alpha = 0.18f))
                            )
                        }
                        Text(
                            text = if (isZh) "已放大 ${"%.1f".format(viewportZoom)} 倍" else "${"%.1f".format(viewportZoom)}× Zoom",
                            color = palette.textPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // Native Mac Yosei `unlock/1` Lock-Screen Status & Quick Unlock Pill
            if (unlockState.locked || unlockState.phase == MacUnlockPhase.UNLOCKED) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = Color(0xD91A1B20),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                    shadowElevation = 10.dp,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        when (unlockState.phase) {
                            MacUnlockPhase.UNLOCKING -> {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    color = palette.accent,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (isZh) "正在自动解锁 Mac…" else "Auto-unlocking Mac…",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            MacUnlockPhase.UNLOCKED -> {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = palette.success,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (isZh) "已自动解锁 Mac" else "Mac Unlocked",
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            else -> {
                                Icon(
                                    Icons.Rounded.Lock,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.88f),
                                    modifier = Modifier.size(15.dp)
                                )
                                Column {
                                    Text(
                                        text = if (isZh) "Mac 已锁屏" else "Mac Locked",
                                        color = Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    val err = unlockState.lastError ?: unlockState.hostWhy
                                    if (!err.isNullOrBlank()) {
                                        Text(
                                            text = YoseiWire.localizeUnlockRefusal(err, isZh),
                                            color = Color.White.copy(alpha = 0.72f),
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (unlockState.isConfigured) {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = palette.accent,
                                        modifier = Modifier.clickable {
                                            onHapticApp()
                                            onTriggerManualUnlock()
                                        }
                                    ) {
                                        Text(
                                            text = if (isZh) "一键解锁" else "Unlock",
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                        )
                                    }
                                } else {
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = Color.White.copy(alpha = 0.16f),
                                        modifier = Modifier.clickable {
                                            onHapticApp()
                                            onOpenSettings(SettingsPage.AUTO_UNLOCK)
                                        }
                                    ) {
                                        Text(
                                            text = if (isZh) "自动解锁设置" else "Auto-Unlock",
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // §9 Agent Side Handle (folded dots on right edge; expands on tap)
            if (agentState.activeAgents.isNotEmpty()) {
                val agentColors = AGENT_COLORS
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 10.dp)
                ) {
                    if (!agentBannerExpanded) {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = palette.surfaceGlass,
                            border = BorderStroke(1.dp, palette.glassHighlight),
                            shadowElevation = 8.dp,
                            modifier = Modifier.clickable {
                                onHapticApp()
                                agentBannerExpanded = true
                            }
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                agentState.activeAgents.take(8).forEachIndexed { idx, ag ->
                                    val c = agentColors[idx % agentColors.size]
                                    Box(
                                        modifier = Modifier
                                            .size(if (ag.paused) 8.dp else 10.dp)
                                            .clip(CircleShape)
                                            .background(if (ag.paused) c.copy(alpha = 0.4f) else c)
                                    )
                                }
                            }
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = palette.surfaceElevated,
                            border = BorderStroke(1.dp, palette.glassHighlight),
                            shadowElevation = 14.dp,
                            modifier = Modifier.width(320.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (isZh) "智能体 (${agentState.activeAgents.size})" else "Agents (${agentState.activeAgents.size})",
                                        color = palette.textPrimary,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = if (isZh) "全部停止" else "Stop All",
                                        color = palette.danger,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clickable { onAgentAction("stopAll", null) }
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Collapse",
                                        tint = palette.textSecondary,
                                        modifier = Modifier.size(18.dp).clickable { agentBannerExpanded = false }
                                    )
                                }
                                agentState.activeAgents.forEachIndexed { idx, ag ->
                                    val c = agentColors[idx % agentColors.size]
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Box(Modifier.size(9.dp).clip(CircleShape).background(c))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(ag.title, color = palette.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                            if (ag.task.isNotBlank()) {
                                                Text(ag.task, color = palette.textSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        Text(
                                            text = if (ag.paused) (if (isZh) "继续" else "Resume") else (if (isZh) "暂停" else "Pause"),
                                            color = palette.accent,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.clickable {
                                                onAgentAction(if (ag.paused) "resume" else "pause", ag.id)
                                            }
                                        )
                                        Text(
                                            text = if (isZh) "停止" else "Stop",
                                            color = palette.danger,
                                            fontSize = 12.sp,
                                            modifier = Modifier.clickable { onAgentAction("stop", ag.id) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // §9 Agent Permission Approval Popup (`agentAsk`)
            val pendingAsk = agentState.pendingAsk
            if (pendingAsk != null) {
                AgentAskCard(
                    ask = pendingAsk,
                    isZh = isZh,
                    onAllow = { onAnswerAgentAsk(true, false) },
                    onAlwaysAllow = { onAnswerAgentAsk(true, true) },
                    onDeny = { onAnswerAgentAsk(false, false) },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 18.dp)
                )
            }

            // §10 On-Screen Game Controller Overlay (when Games = Controller & Placement = On Screen)
            if (preferences.gameOverlayMode == GameSessionOverlayMode.CONTROLLER &&
                preferences.controllerPlacement == ControllerInSessionPlacement.ON_SCREEN &&
                !(hardware.gamepad && preferences.gamepadEnabled)
            ) {
                ScreenGamepadOverlay(
                    skin = preferences.controllerSkin,
                    isDedicatedScreen = false,
                    title = null,
                    onSnapshot = onGamepadSnapshot,
                    onHaptic = { if (preferences.controllerRumble) onHapticApp() }
                )
            } else if (preferences.gameOverlayMode == GameSessionOverlayMode.KEYS) {
                // §5.9 On-Screen Game Keys Overlay (WASD + Space/Shift/Esc)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 24.dp, vertical = 22.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        MacKeyRowPill("W") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_W, 0L) }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            MacKeyRowPill("A") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_A, 0L) }
                            MacKeyRowPill("S") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_S, 0L) }
                            MacKeyRowPill("D") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_D, 0L) }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MacKeyRowPill("Esc") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_ESCAPE, 0L) }
                        MacKeyRowPill("Shift") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_LEFT_SHIFT, MacKeyMap.MOD_SHIFT) }
                        MacKeyRowPill("Space") { onHapticKey(); onSendKeyTap(MacKeyMap.KVK_SPACE, 0L) }
                    }
                }
            }
        }

        // §7.1–7.2 Keyboard-Open Mode: Yosei Mac Key Row right above Android System Keyboard!
        if (keyboardOpen) {
            Column(modifier = Modifier.fillMaxWidth().background(Color(0xFF161619))) {
                // Contextual App Keys sub-row (if toggled on) — LONG PRESS to record custom shortcut (§7.4)!
                if (showContextKeysRow) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = frontApp?.name ?: appGroupName,
                            color = palette.accent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(end = 4.dp)
                        )
                        appShortcuts.forEach { sc ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color.White.copy(alpha = 0.12f),
                                modifier = Modifier.combinedClickable(
                                    onClick = {
                                        onHapticKey()
                                        onSendKeyTap(sc.macVk, sc.mods)
                                    },
                                    onLongClick = {
                                        onHapticApp()
                                        recordCustomKeyForBundle = frontBundleId.orEmpty()
                                    }
                                )
                            ) {
                                Text(
                                    text = sc.label,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                        // User custom keys appended at end (§7.4)
                        customKeys.forFrontApp(frontBundleId).forEach { ck ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = palette.accent.copy(alpha = 0.28f),
                                border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.6f)),
                                modifier = Modifier.clickable {
                                    onHapticKey()
                                    onSendKeyTap(ck.macVk, ck.mods)
                                }
                            ) {
                                Text(
                                    text = "${ck.label} ${CustomKeyStore.formatShortcutBadge(ck.macVk, ck.mods)}",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }

                // Main Yosei Mac Key Row (46dp high, scrollable per §7.2)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(46.dp)
                        .background(Color.Black)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    MacKeyRowPill("esc") {
                        onHapticKey()
                        onSendKeyTap(MacKeyMap.KVK_ESCAPE, stickyMods)
                    }
                    MacKeyRowPill(frontApp?.name?.take(8) ?: "Apps") {
                        onHapticApp()
                        windowsOnly = false
                        showAppSwitcher = onOpenMacWindows(false)
                    }
                    MacKeyRowPill(
                        label = if (isZh) "App 按键" else "App Keys",
                        highlighted = showContextKeysRow
                    ) {
                        onHapticKey()
                        showContextKeysRow = !showContextKeysRow
                    }
                    MacKeyRowIconPill(YoseiIcons.KeyTab, contentDesc = "Tab") {
                        onHapticKey()
                        onSendKeyTap(MacKeyMap.KVK_TAB, stickyMods)
                    }
                    listOf(
                        Triple(YoseiIcons.KeyControl, "Control", MacKeyMap.MOD_CONTROL),
                        Triple(YoseiIcons.KeyOption, "Option", MacKeyMap.MOD_OPTION),
                        Triple(YoseiIcons.KeyShift, "Shift", MacKeyMap.MOD_SHIFT),
                        Triple(YoseiIcons.KeyCommand, "Command", MacKeyMap.MOD_COMMAND)
                    ).forEach { (vec, desc, bit) ->
                        val active = (stickyMods and bit) != 0L
                        MacKeyRowIconPill(vec, contentDesc = desc, highlighted = active) {
                            onHapticKey()
                            onToggleStickyMod(bit)
                        }
                    }
                    if (preferences.controlStripVolume) {
                        MacKeyRowIconPill(YoseiIcons.VolumeDown, contentDesc = "Volume Down") { onSendMedia("volumeDown") }
                        MacKeyRowIconPill(YoseiIcons.VolumeUp, contentDesc = "Volume Up") { onSendMedia("volumeUp") }
                        MacKeyRowIconPill(YoseiIcons.VolumeMute, contentDesc = "Mute") { onSendMedia("mute") }
                    }
                    if (preferences.controlStripSiri) {
                        MacKeyRowPill("Siri") { onTriggerDictate() }
                    }
                    MacKeyRowIconPill(YoseiIcons.KeyCommand, contentDesc = if (isZh) "快捷键" else "Shortcuts") {
                        onHapticApp()
                        showShortcutsMenu = true
                    }
                    MacKeyRowIconPill(YoseiIcons.KeyboardHide, contentDesc = if (isZh) "收起键盘" else "Hide Keyboard") {
                        onHapticApp()
                        keyboardPanel = keyboardPanel.dismiss(macTextFieldFocused)
                    }
                }
            }
        } else {
            // §4.2 Pure-Black Bottom Mac Action Row (6 equal buttons, hides on 4-finger tap)
            AnimatedVisibility(
                visible = controlsVisible,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .background(Color.Black)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 1. Live Frontmost Mac App Switcher (§4.2)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable {
                                onHapticApp()
                                windowsOnly = false
                                showAppSwitcher = onOpenMacWindows(false)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (frontApp?.icon != null) {
                                Image(
                                    bitmap = frontApp.icon.asImageBitmap(),
                                    contentDescription = frontApp.name,
                                    modifier = Modifier.size(20.dp).clip(RoundedCornerShape(5.dp))
                                )
                                Box(Modifier.size(5.dp).clip(CircleShape).background(palette.success))
                            } else {
                                Icon(
                                    imageVector = YoseiIcons.AppSwitcher,
                                    contentDescription = frontApp?.name ?: (if (isZh) "切换 App" else "Apps"),
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            Text(
                                text = frontApp?.name ?: (if (isZh) "切换 App" else "Apps"),
                                color = Color.White.copy(alpha = 0.88f),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // 2. Spotlight
                    BottomMacBarBtn(
                        icon = YoseiIcons.SpotlightSearch,
                        label = "Spotlight",
                        modifier = Modifier.weight(1f)
                    ) {
                        onHapticKey()
                        onSendKeyTap(MacKeyMap.KVK_SPACE, MacKeyMap.MOD_COMMAND)
                    }

                    // 3. 调度中心 (Mission Control)
                    BottomMacBarBtn(
                        icon = YoseiIcons.MissionControl,
                        label = if (isZh) "调度中心" else "Mission",
                        modifier = Modifier.weight(1f)
                    ) {
                        onHapticKey()
                        onSendMedia("missionControl")
                    }

                    // 4. App 窗口 (Exposé)
                    BottomMacBarBtn(
                        icon = YoseiIcons.AppWindows,
                        label = if (isZh) "App 窗口" else "Windows",
                        modifier = Modifier.weight(1f)
                    ) {
                        onHapticKey()
                        onSendKeyTap(MacKeyMap.KVK_DOWN_ARROW, MacKeyMap.MOD_CONTROL)
                    }

                    // 5. 撤销 (⌘Z)
                    BottomMacBarBtn(
                        icon = YoseiIcons.Undo,
                        label = if (isZh) "撤销" else "Undo",
                        modifier = Modifier.weight(1f)
                    ) {
                        onHapticKey()
                        onSendKeyTap(MacKeyMap.KVK_Z, MacKeyMap.MOD_COMMAND)
                    }

                    // 6. 快捷键列表 (§7.3)
                    BottomMacBarBtn(
                        icon = YoseiIcons.KeyCommand,
                        label = if (isZh) "快捷键" else "Shortcuts",
                        modifier = Modifier.weight(1f)
                    ) {
                        onHapticApp()
                        showShortcutsMenu = true
                    }
                }
            }
        }
    }

    // §5 True In-Window Liquid-Glass "会话" Panel (real live Mac video blur & refraction!)
    AnimatedVisibility(visibleState = panelTransition,
        enter = fadeIn(tween(160)), exit = fadeOut(tween(150))) {
        val micLevel by micLevelFlow.collectAsState()
        CompositionLocalProvider(LocalMenuActive provides showSessionPanel) {
            Box(Modifier.fillMaxSize().menuInput(showSessionPanel)) {
                SessionPanelSheet(
                    connected = connected,
                    desktopFeatures = desktopFeatures,
                    modifier = Modifier.animateEnterExit(
                        enter = slideInHorizontally(tween(250)) { it / 2 },
                        exit = slideOutHorizontally(tween(170)) { it / 2 }
                    ),
                    preferences = preferences,
                    edgeState = edgeState,
                    audioDestination = audioDestination,
                    micActive = micActive,
                    micLevel = micLevel,
                    backdrop = glassBackdrop,
                    onDismiss = { showSessionPanel = false },
                    onToggleMic = onToggleMic,
                    onSwitchToKeysOnly = onSwitchToKeysOnly,
                    onOpenSettings = { onOpenSettings(SettingsPage.MAIN) },
                    onOpenGesturesGuide = { onOpenSettings(SettingsPage.GESTURES) },
                    onScreenInfo = { onOpenSettings(SettingsPage.SCREENS_INFO) },
                    onDisconnect = onDisconnect,
                    onToggleEdge = onToggleEdge,
                    onSetTouchMode = onSetTouchMode,
                    onSetQualityMode = onSetQualityMode,
                    onSetBesideMode = onSetBesideMode,
                    onBringWindowsHere = {
                        if (onOpenMacWindows(true)) {
                            showSessionPanel = false
                            windowsOnly = true
                            showAppSwitcher = true
                        }
                    },
                    onSetAudioDestination = onSetAudioDestination,
                    onSetGameOverlayMode = onSetGameOverlayMode
                )
            }
        }
    }

    // §7.3 Scrollable Grouped Shortcuts Liquid-Glass Menu (plate 11-keyboard.png right)
    if (showShortcutsMenu) {
        ShortcutsPopoverOverlay(
            isZh = isZh,
            customKeys = customKeys.forFrontApp(frontBundleId),
            backdrop = glassBackdrop,
            onTrigger = { vk, mods ->
                showShortcutsMenu = false
                onHapticKey()
                onSendKeyTap(vk, mods)
            },
            onDismiss = { showShortcutsMenu = false }
        )
    }

    // Live Mac App & Window Switcher Liquid-Glass Overlay
    if (showAppSwitcher) {
        DisposableEffect(Unit) { onDispose { onDismissMacWindows() } }
        MacAppSwitcherOverlay(
            isZh = isZh,
            windowsOnly = windowsOnly,
            readingWindows = readingWindows,
            macApps = macApps,
            macWindows = macWindows,
            backdrop = glassBackdrop,
            onActivateApp = { bundle ->
                showAppSwitcher = false
                onActivateMacApp(bundle)
            },
            onBringWindow = { item ->
                showAppSwitcher = false
                onChooseMacWindow(item)
            },
            onDismiss = { showAppSwitcher = false }
        )
    }

    // §7.4 Long-press App Key -> Quick Record Custom Shortcut for Frontmost Mac App
    recordCustomKeyForBundle?.let { bundle ->
        ShortcutEditor(
            zh = isZh, apps = macApps, initialBundle = bundle,
            onSave = { item ->
                onAddCustomKey(item)
                recordCustomKeyForBundle = null
            },
            onDismiss = { recordCustomKeyForBundle = null }
        )
    }
    }
}

@Composable
private fun TopBarIconBtn(
    icon: ImageVector,
    contentDesc: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(30.dp)
            .clip(CircleShape)
            .background(if (highlighted) Color.White.copy(alpha = 0.16f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDesc,
            tint = Color.White.copy(alpha = if (highlighted) 1f else 0.88f),
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun BottomMacBarBtn(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Row(
        modifier = modifier
            .fillMaxHeight()
            .clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(label, color = Color.White.copy(alpha = 0.88f), fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun MacKeyRowIconPill(
    icon: ImageVector,
    contentDesc: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (highlighted) palette.accent else Color.White.copy(alpha = 0.14f),
        modifier = Modifier
            .height(34.dp)
            .clickable(onClick = onClick)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 11.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                tint = Color.White,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
private fun MacKeyRowPill(
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (highlighted) palette.accent else Color.White.copy(alpha = 0.14f),
        modifier = Modifier
            .height(34.dp)
            .clickable(onClick = onClick)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp)) {
            Text(
                text = label,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}

/**
 * §7.3 Authentic Grouped Shortcuts List matching plate 11-keyboard.png right panel.
 */
@Composable
private fun ShortcutsPopoverOverlay(
    isZh: Boolean,
    customKeys: List<CustomKeyItem>,
    backdrop: LiveBackdropSnapshot?,
    onTrigger: (vk: Int, mods: Long) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val CMD = MacKeyMap.MOD_COMMAND
    val SHIFT = MacKeyMap.MOD_SHIFT
    val OPT = MacKeyMap.MOD_OPTION

    val groups = listOf(
        (if (isZh) "编辑" else "Edit") to listOf(
            Triple(if (isZh) "拷贝" else "Copy", "⌘C", MacKeyMap.KVK_C to CMD),
            Triple(if (isZh) "剪切" else "Cut", "⌘X", MacKeyMap.KVK_X to CMD),
            Triple(if (isZh) "粘贴" else "Paste", "⌘V", MacKeyMap.KVK_V to CMD),
            Triple(if (isZh) "全选" else "Select All", "⌘A", MacKeyMap.KVK_A to CMD),
            Triple(if (isZh) "重做" else "Redo", "⇧⌘Z", MacKeyMap.KVK_Z to (CMD or SHIFT)),
            Triple(if (isZh) "查找" else "Find", "⌘F", MacKeyMap.KVK_F to CMD),
            Triple(if (isZh) "存储" else "Save", "⌘S", MacKeyMap.KVK_S to CMD)
        ),
        (if (isZh) "App 与窗口" else "Apps & Windows") to listOf(
            Triple("Spotlight", "⌘Space", MacKeyMap.KVK_SPACE to CMD),
            Triple(if (isZh) "切换 App" else "Switch App", "⌘Tab", MacKeyMap.KVK_TAB to CMD),
            Triple(if (isZh) "新建标签页" else "New Tab", "⌘T", MacKeyMap.KVK_T to CMD),
            Triple(if (isZh) "关闭窗口" else "Close Window", "⌘W", MacKeyMap.KVK_W to CMD),
            Triple(if (isZh) "隐藏" else "Hide", "⌘H", MacKeyMap.KVK_H to CMD),
            Triple(if (isZh) "退出" else "Quit", "⌘Q", MacKeyMap.KVK_Q to CMD),
            Triple(if (isZh) "强制退出…" else "Force Quit…", "⌥⌘⎋", MacKeyMap.KVK_ESCAPE to (CMD or OPT))
        ),
        (if (isZh) "导航与缩放" else "Navigation & Zoom") to listOf(
            Triple(if (isZh) "放大" else "Zoom In", "⌘+", MacKeyMap.KVK_EQUALS to CMD),
            Triple(if (isZh) "缩小" else "Zoom Out", "⌘-", MacKeyMap.KVK_MINUS to CMD),
            Triple(if (isZh) "实际大小" else "Actual Size", "⌘0", MacKeyMap.KVK_0 to CMD),
            Triple(if (isZh) "重新载入" else "Reload", "⌘R", MacKeyMap.KVK_R to CMD)
        )
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.06f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        LiquidGlassSurface(
            cornerRadius = 26.dp,
            backdrop = backdrop,
            blurRadius = 28.dp,
            tintAlpha = if (palette.isDark) 0.48f else 0.54f,
            refractionPx = 16f,
            dispersionPx = 2.4f,
            shadowElevation = 24.dp,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 60.dp)
                .width(300.dp)
                .height(480.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 12.dp)
            ) {
                groups.forEachIndexed { gIdx, (header, items) ->
                    if (gIdx > 0) HorizontalDivider(color = palette.textPrimary.copy(alpha = 0.08f), modifier = Modifier.padding(vertical = 6.dp))
                    Text(
                        text = header,
                        color = palette.textPrimary.copy(alpha = 0.58f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)
                    )
                    items.forEach { (title, keys, pair) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTrigger(pair.first, pair.second) }
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(title, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            Text(keys, color = palette.textPrimary.copy(alpha = 0.58f), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
                if (customKeys.isNotEmpty()) {
                    HorizontalDivider(color = palette.textPrimary.copy(alpha = 0.08f), modifier = Modifier.padding(vertical = 6.dp))
                    Text(
                        text = if (isZh) "自定按键" else "Custom Keys",
                        color = palette.accent,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp)
                    )
                    customKeys.forEach { ck ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onTrigger(ck.macVk, ck.mods) }
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(ck.label, color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
                            Text(
                                CustomKeyStore.formatShortcutBadge(ck.macVk, ck.mods),
                                color = palette.accent,
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MacAppSwitcherOverlay(
    isZh: Boolean,
    windowsOnly: Boolean,
    readingWindows: Boolean,
    macApps: List<MacAppItem>,
    macWindows: List<MacWindowItem>,
    backdrop: LiveBackdropSnapshot?,
    onActivateApp: (String) -> Unit,
    onBringWindow: (MacWindowItem) -> Unit,
    onDismiss: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.06f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        LiquidGlassSurface(
            cornerRadius = 28.dp,
            backdrop = backdrop,
            blurRadius = 28.dp,
            tintAlpha = if (palette.isDark) 0.48f else 0.54f,
            refractionPx = 16f,
            dispersionPx = 2.4f,
            shadowElevation = 24.dp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 18.dp, bottom = 60.dp)
                .width(420.dp)
                .height(460.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (windowsOnly) {
                            if (isZh) "将窗口移到这里" else "Bring Windows Here"
                        } else if (isZh) "切换 Mac App 与窗口" else "Mac Apps & Windows",
                        color = palette.textPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    NestedLiquidGlass(
                        isCircle = true,
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = palette.textPrimary, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (windowsOnly) {
                        if (macWindows.isEmpty()) {
                            val hint = if (readingWindows) {
                                if (isZh) "正在读取普通窗口…" else "Looking for windows…"
                            } else {
                                if (isZh) "Mac 暂未返回可移动的普通窗口" else "No movable windows reported by Mac"
                            }
                            Text(hint, color = palette.textPrimary.copy(alpha = 0.65f), fontSize = 13.sp)
                        }
                    } else if (macApps.isEmpty()) {
                        Text(if (isZh) "正在等待 Mac 同步运行中的 App…" else "Waiting for Mac apps…", color = palette.textPrimary.copy(alpha = 0.65f), fontSize = 13.sp)
                    } else {
                        macApps.forEach { app ->
                            NestedLiquidGlass(
                                cornerRadius = 14.dp,
                                fillColor = if (app.isFront) palette.accent.copy(alpha = 0.22f) else Color.White.copy(alpha = if (palette.isDark) 0.10f else 0.36f),
                                onClick = { onActivateApp(app.bundleId) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    if (app.icon != null) {
                                        Image(app.icon.asImageBitmap(), contentDescription = app.name, modifier = Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)))
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(
                                                    if (palette.isDark) Color.White.copy(alpha = 0.12f)
                                                    else Color.Black.copy(alpha = 0.06f)
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = YoseiIcons.AppSwitcher,
                                                contentDescription = app.name,
                                                tint = palette.textPrimary.copy(alpha = 0.82f),
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    Text(app.name, color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                                    if (app.isFront) {
                                        Text(if (isZh) "当前" else "Front", color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                    if (macWindows.isNotEmpty()) {
                        HorizontalDivider(color = palette.textPrimary.copy(alpha = 0.08f), modifier = Modifier.padding(vertical = 4.dp))
                        Text(if (isZh) "窗口" else "Windows", color = palette.textPrimary.copy(alpha = 0.58f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        macWindows.forEach { w ->
                            NestedLiquidGlass(
                                cornerRadius = 12.dp,
                                fillColor = Color.White.copy(alpha = if (palette.isDark) 0.10f else 0.34f),
                                onClick = { onBringWindow(w) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val label = if (w.targeted) {
                                        val app = macApps.firstOrNull { it.bundleId == w.bundleId }?.name ?: w.bundleId
                                        if (w.title.isBlank() || w.title == app) app else "$app · ${w.title}"
                                    } else w.title
                                    Text(label, color = palette.textPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(if (isZh) "移到这里" else "Bring Here", color = palette.accent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun AgentAskCard(
    ask: AgentAskRequest,
    isZh: Boolean,
    onAllow: () -> Unit,
    onAlwaysAllow: () -> Unit,
    onDeny: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = palette.surfaceElevated,
        border = BorderStroke(1.5.dp, palette.accent),
        shadowElevation = 14.dp,
        modifier = modifier.width(440.dp)
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (isZh) "智能体请求确认 · ${ask.agentName}" else "Agent Request · ${ask.agentName}",
                color = palette.accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold
            )
            Text(ask.summary, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (ask.details.isNotBlank()) {
                Text(ask.details, color = palette.textSecondary, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(onClick = onDeny, shape = CircleShape, border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.5f))) {
                    Text(if (isZh) "拒绝" else "Deny", color = palette.danger, fontSize = 12.sp)
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = onAlwaysAllow, shape = CircleShape, border = BorderStroke(1.dp, palette.accent.copy(alpha = 0.6f))) {
                    Text(if (isZh) "始终允许" else "Always", color = palette.accent, fontSize = 12.sp)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = onAllow,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White)
                ) {
                    Text(if (isZh) "允许" else "Allow", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun RemoteCursorOverlay(
    cursorStateFlow: StateFlow<RemoteCursorState>,
    nativeModeFlow: StateFlow<NativeCursorMode>,
    touchMode: TouchMode,
    pointerLifted: Boolean,
    viewW: Int,
    viewH: Int,
    viewportZoom: Float
) {
    val nativeMode by nativeModeFlow.collectAsState()
    if (nativeMode.hidesCursor(touchMode == TouchMode.DIRECT, pointerLifted)) return
    val cursorState by cursorStateFlow.collectAsState()
    if (!cursorState.visible || (touchMode == TouchMode.DIRECT && cursorState.bitmap == null && !pointerLifted)) {
        return
    }
    val palette = LocalYoseiPalette.current
    val density = LocalDensity.current
    val (cxF, cyF) = PadUiLogic.computeZoomedCursorPx(
        normX = cursorState.x,
        normY = cursorState.y,
        viewW = viewW,
        viewH = viewH,
        zoom = viewportZoom
    )
    val cx = cxF.roundToInt()
    val cy = cyF.roundToInt()
    val liftHalfPx = with(density) { 24.dp.roundToPx() }
    val dotHalfPx = with(density) { 7.dp.roundToPx() }
    if (pointerLifted) {
        Box(
            modifier = Modifier
                .offset { IntOffset(cx - liftHalfPx, cy - liftHalfPx) }
                .size(48.dp)
                .clip(CircleShape)
                .background(palette.accent.copy(alpha = 0.28f))
                .border(2.dp, palette.accent, CircleShape)
        )
    }
    val bmp = cursorState.bitmap
    if (bmp != null) {
        val imageBmp = remember(bmp) { bmp.asImageBitmap() }
        val renderDp = if (pointerLifted) 34.dp else 28.dp
        val renderPx = with(density) { renderDp.toPx() }
        val hotScaleX = if (bmp.width > 0) renderPx / bmp.width.toFloat() else 1f
        val hotScaleY = if (bmp.height > 0) renderPx / bmp.height.toFloat() else 1f
        Image(
            bitmap = imageBmp,
            contentDescription = null,
            modifier = Modifier
                .offset {
                    IntOffset(
                        (cx - cursorState.hotSpotX * hotScaleX).roundToInt(),
                        (cy - cursorState.hotSpotY * hotScaleY).roundToInt()
                    )
                }
                .size(renderDp)
        )
    } else {
        Box(
            modifier = Modifier
                .offset { IntOffset(cx - dotHalfPx, cy - dotHalfPx) }
                .size(14.dp)
                .clip(CircleShape)
                .background(palette.accent.copy(alpha = 0.9f))
                .border(1.5.dp, Color.White, CircleShape)
        )
    }
}
