package app.yosei.pad.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.QualityMode
import app.yosei.pad.protocol.MacDesktopFeatures
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.SystemEdgeState

/**
 * Authentic iOS 26 Liquid Glass "会话" Panel strictly reproducing plates/10-session-panel.png (§5):
 * - True in-window Liquid Glass with AGSL convex rim refraction & live Mac color bleed
 * - Plump translucent glass "完成" capsule, silky borderless circular glass actions with uniform thin SF strokes
 * - Detailed miniature macOS desktop thumbnails (menu bar + traffic-light windows + dock)
 * - Sleek iOS 36dp recessed segmented controls with crisp floating white pills
 * - Miniature Tablet & MacBook+Tablet illustrations matching iOS Yosei
 */
@Composable
fun SessionPanelSheet(
    connected: SessionState.Connected,
    desktopFeatures: MacDesktopFeatures,
    preferences: PadPreferences,
    edgeState: SystemEdgeState,
    audioDestination: AudioDestination,
    micActive: Boolean,
    micLevel: Float,
    modifier: Modifier = Modifier,
    backdrop: LiveBackdropSnapshot? = null,
    onDismiss: () -> Unit,
    onToggleMic: () -> Unit,
    onSwitchToKeysOnly: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenGesturesGuide: () -> Unit,
    onDisconnect: () -> Unit,
    onToggleEdge: (String) -> Unit,
    onSetTouchMode: (TouchMode) -> Unit,
    onSetQualityMode: (QualityMode) -> Unit,
    onSetBesideMode: (Boolean) -> Unit,
    onBringWindowsHere: () -> Unit,
    onSetAudioDestination: (AudioDestination) -> Unit,
    onSetGameOverlayMode: (GameSessionOverlayMode) -> Unit,
    onScreenInfo: (() -> Unit)? = null
) {
    val palette = LocalYoseiPalette.current
    val isZh = preferences.language == AppLanguage.ZH
    val power = desktopFeatures.state.collectAsState().value.power
    val warning = power.warning(isZh)
    val pictures = LocalPictures.current
    val live = pictures?.takeIf { it.key.isNotBlank() }
    val showPicture = remember(live?.key, live?.mac?.generation) { mutableStateOf(false) }
    val panelScroll = rememberScrollState()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.isDark) 0.22f else 0.06f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            )
    ) {
        LiquidGlassSurface(
            modifier = modifier
                .align(Alignment.CenterEnd)
                .padding(top = 12.dp, bottom = 12.dp, end = 16.dp)
                .width(380.dp)
                .fillMaxHeight()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                ),
            cornerRadius = 34.dp,
            backdrop = backdrop,
            blurRadius = 30.dp,
            tintAlpha = if (palette.isDark) 0.72f else 0.70f,
            refractionPx = 18f,
            dispersionPx = 2.4f,
            shadowElevation = 28.dp
        ) {
            MenuPages(showPicture.value && live != null, { if (it) 1 else 0 }) { connection ->
                if (connection && live != null) {
                    PicturePages(live.key, live.name, preferences, backdrop,
                        onBack = { showPicture.value = false }, onDone = onDismiss, inSession = true)
                    return@MenuPages
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    val scrollState = panelScroll
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = 72.dp)
                            .verticalScroll(scrollState)
                            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        SessionSummary(connected, live?.route, warning, isZh, canOpen = live != null) {
                            showPicture.value = true
                        }

                        // §5.2 Four Circular Translucent Action Buttons (uniform thin SF strokes, zero harsh white rings)
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                SessionGlassCircleAction(
                                    icon = if (micActive) YoseiIcons.MicOn else YoseiIcons.MicOff,
                                    label = if (isZh) "麦克风" else "Mic",
                                    active = micActive,
                                    onClick = onToggleMic
                                )
                                SessionGlassCircleAction(
                                    icon = YoseiIcons.Keyboard,
                                    label = if (isZh) "键盘" else "Keyboard",
                                    active = false,
                                    onClick = {
                                        onDismiss()
                                        onSwitchToKeysOnly()
                                    }
                                )
                                SessionGlassCircleAction(
                                    icon = YoseiIcons.SettingsGear,
                                    label = if (isZh) "设置" else "Settings",
                                    active = false,
                                    onClick = {
                                        onDismiss()
                                        onOpenSettings()
                                    }
                                )
                                SessionGlassCircleAction(
                                    icon = YoseiIcons.DisconnectScreen,
                                    label = if (isZh) "断开连接" else "Disconnect",
                                    active = false,
                                    onClick = {
                                        onDismiss()
                                        onDisconnect()
                                    }
                                )
                            }
                            if (micActive) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(
                                    progress = { micLevel.coerceIn(0f, 1f) },
                                    color = palette.success,
                                    trackColor = palette.textPrimary.copy(alpha = 0.12f),
                                    modifier = Modifier
                                        .fillMaxWidth(0.74f)
                                        .height(4.dp)
                                        .clip(CircleShape)
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (connected.sessionMode == app.yosei.pad.protocol.SessionMode.DESKTOP) {
                                SessionDesktopStepper(isZh)
                            }

                            // §5.4 Menu Bar & Dock sleek frosted pills
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                GlassEdgeTogglePill(
                                    icon = YoseiIcons.MenuBarEdge,
                                    label = if (isZh) "菜单栏" else "Menu Bar",
                                    active = edgeState.menuBarVisible,
                                    enabled = edgeState.menuBarCanHide,
                                    onClick = { onToggleEdge("menuBar") },
                                    modifier = Modifier.weight(1f)
                                )
                                GlassEdgeTogglePill(
                                    icon = YoseiIcons.DockEdge,
                                    label = if (isZh) "程序坞" else "Dock",
                                    active = edgeState.dockVisible,
                                    enabled = edgeState.dockCanHide,
                                    onClick = { onToggleEdge("dock") },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // §5.5 Touch Segmented Control + Miniature Tablet Hint Illustration
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = if (isZh) "触摸" else "Touch",
                                color = palette.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            GlassSegmentedTrack(if (preferences.touchMode == TouchMode.DIRECT) 0 else 1) {
                                GlassSegmentOption(
                                    label = if (isZh) "直接" else "Direct",
                                    selected = preferences.touchMode == TouchMode.DIRECT,
                                    onClick = { onSetTouchMode(TouchMode.DIRECT) },
                                    modifier = Modifier.weight(1f)
                                )
                                GlassSegmentOption(
                                    label = if (isZh) "触控板" else "Trackpad",
                                    selected = preferences.touchMode != TouchMode.DIRECT,
                                    onClick = { onSetTouchMode(TouchMode.TRACKPAD) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                MiniTabletIllustration(
                                    isDirect = preferences.touchMode == TouchMode.DIRECT,
                                    accent = palette.accent
                                )
                                Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                    .clickable(role = Role.Button) {
                                        onDismiss()
                                        onOpenGesturesGuide()
                                    }.heightIn(min = 44.dp).padding(horizontal = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (isZh) "手势与快捷键" else "Gestures & Shortcuts",
                                        color = palette.textPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
                                    Icon(YoseiIcons.ChevronRight, null, tint = palette.textSecondary, modifier = Modifier.size(16.dp))
                                }
                            }
                        }

                        // Desktop picture controls live exclusively under Connection.
                        if (connected.sessionMode != app.yosei.pad.protocol.SessionMode.DESKTOP) Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (isZh) "画面" else "Picture",
                                color = palette.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            GlassSegmentedTrack(if (preferences.qualityMode == QualityMode.AUTOMATIC) 0 else 1) {
                                GlassSegmentOption(
                                    label = if (isZh) "自动" else "Automatic",
                                    selected = preferences.qualityMode == QualityMode.AUTOMATIC,
                                    onClick = { onSetQualityMode(QualityMode.AUTOMATIC) },
                                    modifier = Modifier.weight(1f)
                                )
                                GlassSegmentOption(
                                    label = if (isZh) "低数据" else "Low Data",
                                    selected = preferences.qualityMode == QualityMode.LOW_DATA,
                                    onClick = { onSetQualityMode(QualityMode.LOW_DATA) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // §5.7 Screens (在 Mac 旁边 / 仅此屏幕) + Dual-Display Mini Diagram + Glass Action Button
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = if (isZh) "屏幕" else "Screens",
                                color = palette.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            SettingsGroup(null) {
                                ScreenOption(if (isZh) "在 Mac 旁边" else "Beside Your Mac", preferences.besideMode) {
                                    onSetBesideMode(true)
                                }
                                SettingsDivider()
                                ScreenOption(if (isZh) "仅此屏幕" else "Only This Screen", !preferences.besideMode) {
                                    onSetBesideMode(false)
                                }
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                MiniScreensDiagram(beside = preferences.besideMode, accent = palette.accent)
                                Column(Modifier.weight(1f).animateContentSize()) {
                                    val text = if (preferences.besideMode) {
                                        if (isZh) "这台平板是第二块屏幕。Mac 自己的屏幕仍在使用。"
                                        else "The tablet is a second display. Your Mac stays active."
                                    } else {
                                        if (isZh) "Mac 的屏幕保持黑屏且静音，它的窗口都在这里。"
                                        else "Your Mac stays dark and muted, with its windows here."
                                    }
                                    Text(text, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 17.sp)
                                    if (onScreenInfo != null) {
                                        Text(if (isZh) "了解更多" else "Learn More", color = palette.accent, fontSize = 14.sp,
                                            modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) {
                                                onDismiss()
                                                onScreenInfo()
                                            }.padding(vertical = 11.dp))
                                    }
                                }
                            }
                            NestedLiquidGlass(
                                cornerRadius = 13.dp,
                                fillColor = if (palette.isDark) Color.White.copy(alpha = 0.11f) else Color.Black.copy(alpha = 0.055f),
                                showSpecularRim = false,
                                onClick = onBringWindowsHere,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(42.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = YoseiIcons.BringWindows,
                                        contentDescription = null,
                                        tint = palette.textPrimary.copy(alpha = 0.88f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(7.dp))
                                    Text(
                                        text = if (isZh) "将窗口移到这里" else "Bring Windows Here",
                                        color = palette.textPrimary.copy(alpha = 0.90f),
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium
                                    )
                                }
                            }
                        }

                        // §5.8 Audio Destination (Mac / 平板 / 两者)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isZh) "音频" else "Audio",
                                color = palette.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            GlassSegmentedTrack(when (audioDestination) {
                                AudioDestination.MAC -> 0
                                AudioDestination.DEVICE -> 1
                                AudioDestination.BOTH -> 2
                            }, 3) {
                                GlassSegmentOption(
                                    label = "Mac",
                                    selected = audioDestination == AudioDestination.MAC,
                                    onClick = { onSetAudioDestination(AudioDestination.MAC) },
                                    modifier = Modifier.weight(1f)
                                )
                                GlassSegmentOption(
                                    label = if (isZh) "平板" else "Tablet",
                                    selected = audioDestination == AudioDestination.DEVICE,
                                    onClick = { onSetAudioDestination(AudioDestination.DEVICE) },
                                    modifier = Modifier.weight(1f)
                                )
                                GlassSegmentOption(
                                    label = if (isZh) "两者" else "Both",
                                    selected = audioDestination == AudioDestination.BOTH,
                                    onClick = { onSetAudioDestination(AudioDestination.BOTH) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // §5.9 Games (关 / 按键 / 控制器)
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isZh) "游戏" else "Games",
                                color = palette.textPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            GlassSegmentedTrack(preferences.gameOverlayMode.ordinal, GameSessionOverlayMode.entries.size) {
                                GameSessionOverlayMode.entries.forEach { m ->
                                    GlassSegmentOption(
                                        label = if (isZh) m.labelZh else m.labelEn,
                                        selected = preferences.gameOverlayMode == m,
                                        onClick = { onSetGameOverlayMode(m) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    // Floating Top Header Bar ("会话" + Jewel-like Liquid Glass "完成" capsule)
                    val scrolled by remember { derivedStateOf { scrollState.value > 12 } }
                    val headerBase = if (palette.isDark) Color(0xFF232329) else Color(0xFFEAECEF)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                            .background(
                                Brush.verticalGradient(
                                    colors = if (scrolled) {
                                        listOf(
                                            headerBase.copy(alpha = 0.96f),
                                            headerBase.copy(alpha = 0.88f),
                                            Color.Transparent
                                        )
                                    } else {
                                        listOf(
                                            (if (palette.isDark) Color(0xFF1E1E24) else Color.White).copy(alpha = 0.22f),
                                            Color.Transparent
                                        )
                                    }
                                )
                            )
                            .padding(horizontal = 18.dp)
                            .padding(bottom = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isZh) "会话" else "Session",
                            color = palette.textPrimary,
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        LiquidGlassSurface(
                            cornerRadius = 19.dp,
                            backdrop = backdrop,
                            blurRadius = 10.dp,
                            tintAlpha = if (palette.isDark) 0.26f else 0.30f,
                            refractionPx = 14f,
                            dispersionPx = 0.30f,
                            shadowElevation = 14.dp,
                            highlightAlpha = 0.85f,
                            onClick = onDismiss,
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .height(36.dp)
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .padding(horizontal = 16.dp)
                            ) {
                                Text(
                                    text = if (isZh) "完成" else "Done",
                                    color = palette.textPrimary,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The device summary is one button, not a live decoder dashboard. */
@Composable
internal fun SessionSummary(
    connected: SessionState.Connected, route: app.yosei.pad.protocol.PictureRoute?, warning: String?,
    zh: Boolean, canOpen: Boolean, open: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val secondary = palette.textPrimary.copy(alpha = .72f)
    val label = if (zh) "连接" else "Connection"
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
            .background(if (palette.isDark) Color.White.copy(.09f) else Color.White.copy(.58f))
            .clickable(enabled = canOpen, onClickLabel = label, role = Role.Button, onClick = open)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(connected.macName.ifBlank { "Mac" }, color = palette.textPrimary, fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            if (canOpen) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = secondary,
                modifier = Modifier.size(18.dp))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(route?.shortName(zh) ?: if (zh) "已连接" else "Connected",
                color = secondary, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f))
            if (connected.rttMs > 0) Text(
                if (zh) "往返 ${connected.rttMs} 毫秒" else "Round trip ${connected.rttMs} ms",
                color = secondary, fontSize = 13.sp, maxLines = 1)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(YoseiIcons.DisplayScreen, null, tint = secondary, modifier = Modifier.size(14.dp))
            val desktop = connected.sessionMode == app.yosei.pad.protocol.SessionMode.DESKTOP
            val status = when {
                !desktop -> if (zh) "键盘和触控板" else "Keyboard & Trackpad"
                !connected.firstFrameReceived -> if (zh) "正在等待 Mac 画面" else "Waiting for Mac Screen"
                else -> if (zh) "正在显示 Mac 的屏幕" else "Showing Mac’s Screen"
            }
            Text(warning ?: status, color = if (warning == null) secondary else palette.warning,
                fontSize = 13.sp, maxLines = if (warning == null) 1 else 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SessionGlassCircleAction(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick
        )
    ) {
        NestedLiquidGlass(
            isCircle = true,
            highlighted = active,
            showSpecularRim = active,
            fillColor = when {
                active -> palette.accent.copy(alpha = 0.90f)
                palette.isDark -> Color.White.copy(alpha = 0.12f)
                else -> Color.Black.copy(alpha = 0.068f)
            },
            modifier = Modifier.size(52.dp)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize()
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = if (active) Color.White else palette.textPrimary.copy(alpha = 0.88f),
                    modifier = Modifier.size(21.dp)
                )
            }
        }
        Text(
            text = label,
            color = palette.textPrimary.copy(alpha = 0.78f),
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Normal
        )
    }
}

@Composable
private fun GlassEdgeTogglePill(
    icon: ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    val contentAlpha = if (enabled) 0.90f else 0.40f
    NestedLiquidGlass(
        cornerRadius = 13.dp,
        showSpecularRim = false,
        fillColor = when {
            !enabled -> Color.Black.copy(alpha = if (palette.isDark) 0.14f else 0.048f)
            active -> if (palette.isDark) Color.White.copy(alpha = 0.15f) else Color.Black.copy(alpha = 0.062f)
            else -> if (palette.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.042f)
        },
        onClick = if (enabled) onClick else null,
        modifier = modifier.height(42.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = palette.textPrimary.copy(alpha = contentAlpha),
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = label,
                color = palette.textPrimary.copy(alpha = contentAlpha),
                fontSize = 13.5.sp,
                fontWeight = if (active && enabled) FontWeight.Medium else FontWeight.Normal
            )
        }
    }
}

@Composable
private fun ScreenOption(label: String, selected: Boolean, choose: () -> Unit) {
    val palette = LocalYoseiPalette.current
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) { if (!selected) choose() }
        .heightIn(min = 46.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (selected) Icon(Icons.Rounded.Check, null, tint = palette.accent, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun GlassSegmentedTrack(index: Int, count: Int = 2, content: @Composable RowScope.() -> Unit) {
    val palette = LocalYoseiPalette.current
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(40.dp).clip(CircleShape)
            .background(if (palette.isDark) Color.White.copy(alpha = .10f) else Color.Black.copy(alpha = .078f))
            .padding(2.5.dp)
    ) {
        val cell = maxWidth / count
        val left = animateDpAsState(cell * index, label = "Segment selection")
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(left.value.roundToPx(), 0) }
            .width(cell).fillMaxHeight()
            .iosSoftShadow(isCircle = true, elevation = 8.dp, isDark = palette.isDark,
                alphaOverride = if (palette.isDark) .30f else .08f)
            .clip(CircleShape).background(Color.White.copy(alpha = if (palette.isDark) .24f else .96f)))
        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
private fun GlassSegmentOption(
    label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = modifier.fillMaxHeight().clip(CircleShape)
            .selectable(selected = selected, role = Role.RadioButton) { if (!selected) onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) palette.textPrimary else palette.textPrimary.copy(alpha = 0.72f),
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

/**
 * Miniature macOS desktop thumbnail matching iOS Yosei plate 10-session-panel.png:
 * Warm bronze/sand wallpaper, top menu bar, two staggered macOS windows with traffic lights, and bottom Dock.
 */
@Composable
internal fun DisplaySizeThumb(
    label: String,
    densityTier: Int, // quick slots from 0 (larger text) to 4 (more space)
    enabled: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    val outerRadius = 13.dp
    Column(
        modifier = modifier.clickable(
            enabled = enabled,
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick
        ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .then(
                    if (selected) {
                        Modifier
                            .border(2.dp, palette.textPrimary.copy(alpha = 0.88f), RoundedCornerShape(outerRadius))
                            .padding(2.dp)
                    } else {
                        Modifier.border(0.6.dp, Color.Black.copy(alpha = 0.12f), RoundedCornerShape(outerRadius))
                    }
                )
                .clip(RoundedCornerShape(if (selected) 11.dp else outerRadius))
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Soft warm sand/bronze macOS wallpaper gradient
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color(0xFFF3EFE9),
                            Color(0xFFD6C4B2),
                            Color(0xFFA88E76)
                        )
                    )
                )

                // Top macOS menu bar strip
                val barH = (7 - densityTier * .75f).dp.toPx()
                drawRect(
                    color = Color.White.copy(alpha = 0.52f),
                    size = Size(size.width, barH)
                )

                // Back subtle Finder/secondary window (more visible in Default / More Space)
                val wScale = .72f - densityTier * .075f
                val hScale = .62f - densityTier * .055f
                val winW = size.width * wScale
                val winH = size.height * hScale
                val winR = 4.dp.toPx()

                if (densityTier >= 1) {
                    val backX = size.width - winW - 5.dp.toPx()
                    val backY = barH + 10.dp.toPx()
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.55f),
                        topLeft = Offset(backX, backY),
                        size = Size(winW, winH),
                        cornerRadius = CornerRadius(winR, winR)
                    )
                }

                // Front active macOS window with subtle drop shadow + 3 traffic lights
                val fx = 6.dp.toPx()
                val fy = barH + 5.dp.toPx()
                drawRoundRect(
                    color = Color.Black.copy(alpha = 0.10f),
                    topLeft = Offset(fx, fy + 1.5.dp.toPx()),
                    size = Size(winW, winH),
                    cornerRadius = CornerRadius(winR, winR)
                )
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.96f),
                    topLeft = Offset(fx, fy),
                    size = Size(winW, winH),
                    cornerRadius = CornerRadius(winR, winR)
                )

                // Tiny macOS traffic light dots
                val dotR = (1.6f - densityTier * .15f).dp.toPx()
                val dotY = fy + 4.dp.toPx()
                val dotStart = fx + 4.5.dp.toPx()
                val dotGap = dotR * 2.8f
                drawCircle(Color(0xFFFF5F56), dotR, Offset(dotStart, dotY))
                drawCircle(Color(0xFFFFBD2E), dotR, Offset(dotStart + dotGap, dotY))
                drawCircle(Color(0xFF27C93F), dotR, Offset(dotStart + dotGap * 2f, dotY))

                // Tiny translucent macOS Dock pill at bottom center
                val dockW = size.width * (.54f - densityTier * .045f)
                val dockH = (4.5f - densityTier * .375f).dp.toPx()
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.58f),
                    topLeft = Offset((size.width - dockW) / 2f, size.height - dockH - 2.5.dp.toPx()),
                    size = Size(dockW, dockH),
                    cornerRadius = CornerRadius(dockH / 2f, dockH / 2f)
                )
            }
        }
        Text(
            text = label,
            color = if (selected) palette.textPrimary else palette.textPrimary.copy(alpha = 0.62f),
            fontSize = 11.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

/**
 * Miniature tablet bezel diagram matching plate 10-session-panel.png under "触摸".
 */
@Composable
private fun MiniTabletIllustration(isDirect: Boolean, accent: Color) {
    Box(
        modifier = Modifier
            .width(60.dp)
            .height(42.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0xFF1C1C1E))
            .padding(3.dp)
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(5.dp))
        ) {
            drawRect(
                brush = Brush.verticalGradient(listOf(Color(0xFFF3EFE9), Color(0xFFCBB8A6)))
            )
            // Mini window inside tablet
            drawRoundRect(
                color = Color.White.copy(alpha = 0.92f),
                topLeft = Offset(5.dp.toPx(), 5.dp.toPx()),
                size = Size(size.width * 0.62f, size.height * 0.58f),
                cornerRadius = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())
            )
            // Touch dot (Direct) or subtle pointer cursor (Trackpad)
            if (isDirect) {
                drawCircle(
                    color = accent.copy(alpha = 0.38f),
                    radius = 5.dp.toPx(),
                    center = Offset(size.width * 0.58f, size.height * 0.55f)
                )
                drawCircle(
                    color = accent,
                    radius = 2.4.dp.toPx(),
                    center = Offset(size.width * 0.58f, size.height * 0.55f)
                )
            } else {
                drawCircle(
                    color = Color(0xFF1C1C1E),
                    radius = 2.2.dp.toPx(),
                    center = Offset(size.width * 0.52f, size.height * 0.44f)
                )
            }
        }
    }
}

/**
 * Miniature MacBook + Tablet diagram matching plate 10-session-panel.png under "屏幕".
 */
@Composable
private fun MiniScreensDiagram(beside: Boolean, accent: Color) {
    Row(
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        // Miniature Mac screen
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .width(46.dp)
                    .height(30.dp)
                    .clip(RoundedCornerShape(5.dp))
                    .background(Color(0xFF1C1C1E))
                    .padding(2.5.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(3.dp))
                        .background(
                            if (beside) {
                                Brush.verticalGradient(listOf(Color(0xFFF3EFE9), accent.copy(alpha = 0.72f)))
                            } else {
                                Brush.verticalGradient(listOf(Color(0xFF2B2B2E), Color(0xFF1C1C1E)))
                            }
                        )
                )
            }
            Box(
                modifier = Modifier
                    .width(54.dp)
                    .height(2.5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0xFF8E8E93))
            )
        }
        // Miniature Tablet screen
        Box(
            modifier = Modifier
                .width(34.dp)
                .height(24.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color(0xFF1C1C1E))
                .padding(2.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(3.dp))
                    .background(
                        Brush.verticalGradient(listOf(Color(0xFFF3EFE9), accent.copy(alpha = 0.78f)))
                    )
            )
        }
    }
}
