package app.yosei.pad.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.input.CustomKeyItem
import app.yosei.pad.input.CustomKeyStore
import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.DisconnectLockPolicy
import app.yosei.pad.protocol.LockDelay
import app.yosei.pad.protocol.MacDesktopState
import app.yosei.pad.protocol.PolicyResult
import app.yosei.pad.protocol.MacTailnetInfo
import app.yosei.pad.protocol.MacUnlockPhase
import app.yosei.pad.protocol.MacUnlockSessionState
import app.yosei.pad.protocol.YoseiWire
import app.yosei.pad.tailnet.BuiltInTailnetState
import app.yosei.pad.tailnet.BuiltInTailnetStatus
import app.yosei.pad.tailnet.TailnetPeerProbe
import app.yosei.pad.tailnet.TailnetYoseiProbeState
import kotlin.math.roundToInt

enum class SettingsPage {
    MAIN,
    GESTURES,
    AGENTS,
    CONTROLLER,
    CUSTOM_KEYS,
    VPN,
    VPN_CONNECTIONS,
    AUTO_UNLOCK,
    DISCONNECT_LOCK,
    MOUSE_GUIDE,
    PRIVATE_CONNECTION,
    SCREENS_INFO
}

/**
 * Complete Yosei iOS Settings Sheet reproducing plates/03-settings-a/b/c, 06-gestures,
 * 07-agents, 08-controller, and 09-custom-keys with live search filtering.
 */
@Composable
fun SettingsSheet(
    desktopState: MacDesktopState,
    onApplyLockPolicy: (MacDesktopState, DisconnectLockPolicy) -> Unit,
    preferences: PadPreferences,
    pairedMacs: List<PairedMac>,
    customKeys: List<CustomKeyItem>,
    screenPxWidth: Int,
    screenPxHeight: Int,
    initialPage: SettingsPage = SettingsPage.MAIN,
    initialMacKey: String? = null,
    macApps: List<app.yosei.pad.protocol.MacAppItem> = emptyList(),
    backdrop: LiveBackdropSnapshot? = null,
    tailnetStatus: BuiltInTailnetStatus = BuiltInTailnetStatus(),
    tailnetProbes: Map<String, TailnetPeerProbe> = emptyMap(),
    macTailnetInfo: MacTailnetInfo = MacTailnetInfo(),
    unlockState: MacUnlockSessionState = MacUnlockSessionState(),
    connectedMacName: String = "",
    isSessionConnected: Boolean = false,
    onPreferencesChange: (PadPreferences) -> Unit,
    onClearPreviews: () -> Unit,
    onAddCustomKey: (CustomKeyItem) -> Unit,
    onRemoveCustomKey: (String) -> Unit,
    onTryControllerSandbox: () -> Unit,
    onSendDiagnosticReport: () -> Unit = {},
    onOpenExternalUrl: (String) -> Unit = {},
    onTailnetStartSignIn: () -> Unit = {},
    onTailnetOpenAuthUrl: (String) -> Unit = {},
    onTailnetSignOut: () -> Unit = {},
    onTailnetRefresh: () -> Unit = {},
    onTailnetConnectPeer: (ip: String, name: String) -> Unit = { _, _ -> },
    onMacBuiltInSignIn: () -> Unit = {},
    onSetupMacUnlock: (password: String, enableAway: Boolean) -> Unit = { _, _ -> },
    onSetMacUnlockAway: (Boolean) -> Unit = {},
    onForgetMacUnlock: () -> Unit = {},
    onTriggerManualUnlock: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val isZh = preferences.language == AppLanguage.ZH
    var currentPage by remember { mutableStateOf(initialPage) }
    var vpnKey by remember { mutableStateOf<String?>(null) }
    var selectedMac by remember(initialMacKey) { mutableStateOf(initialMacKey) }
    var searchQuery by remember { mutableStateOf("") }
    val mainScroll = key(searchQuery) { rememberScrollState() }

    fun back() {
        if (vpnKey != null) {
            vpnKey = null
        } else if (currentPage != SettingsPage.MAIN) {
            currentPage = SettingsPage.MAIN
        } else {
            onDismiss()
        }
    }

    BackHandler { back() }

    val grid = LocalDesktops.current?.grid ?: remember(screenPxWidth, screenPxHeight, preferences.refreshHz) {
        DesktopGrid.forWindow(screenPxWidth, screenPxHeight, preferences.refreshHz)
    }

    // Full-screen in-window Liquid Glass overlay (no opaque Dialog scrim!)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = if (palette.isDark) 0.22f else 0.08f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        LiquidGlassSurface(
            cornerRadius = 34.dp,
            backdrop = backdrop,
            blurRadius = 30.dp,
            tintAlpha = if (palette.isDark) 0.50f else 0.54f,
            refractionPx = 18f,
            dispersionPx = 2.4f,
            shadowElevation = 28.dp,
            highlightAlpha = 0.72f,
            modifier = Modifier
                .width(620.dp)
                .fillMaxHeight(0.88f)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
        ) {
            val macKey = selectedMac?.takeIf { key -> pairedMacs.any { it.keyBase64 == key } }
            val privateKey = vpnKey?.takeIf { key -> pairedMacs.any { it.keyBase64 == key } }
            MenuPages(Triple(currentPage, macKey, privateKey), { (page, key, vpn) ->
                if (key != null || vpn != null) 2 else if (page == SettingsPage.MAIN) 0 else 1
            }) { (page, hostKey, editingKey) ->
                val scrollState = if (page == SettingsPage.MAIN) mainScroll else rememberScrollState()
                val selected = pairedMacs.firstOrNull { it.keyBase64 == hostKey }
                if (selected != null) {
                    MacPreferencesPage(selected, preferences, grid, backdrop, onPreferencesChange,
                        onBack = { selectedMac = null }, onDone = onDismiss)
                    return@MenuPages
                }
                Column(modifier = Modifier.fillMaxSize()) {
                    // Keep scrolling controls below the header, including with larger text or a search filter.
                    val scrolled by remember(scrollState) { derivedStateOf { scrollState.value > 12 } }
                    val headerBase = if (palette.isDark) Color(0xFF232329) else Color(0xFFECEEF2)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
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
                                            (if (palette.isDark) Color(0xFF1E1E24) else Color.White).copy(alpha = 0.24f),
                                            Color.Transparent
                                        )
                                    }
                                )
                            )
                            .padding(bottom = 10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (page != SettingsPage.MAIN) {
                                LiquidGlassSurface(
                                    isCircle = true,
                                    backdrop = backdrop,
                                    blurRadius = 10.dp,
                                    tintAlpha = if (palette.isDark) 0.28f else 0.34f,
                                    shadowElevation = 12.dp,
                                    highlightAlpha = 0.85f,
                                    onClick = { back() },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = palette.textPrimary, modifier = Modifier.size(18.dp))
                                    }
                                }
                            } else {
                                Spacer(Modifier.width(60.dp))
                            }

                            Text(
                                text = when (page) {
                                    SettingsPage.MAIN -> if (isZh) "设置" else "Settings"
                                    SettingsPage.GESTURES -> if (isZh) "手势与快捷键" else "Gestures & Shortcuts"
                                    SettingsPage.AGENTS -> if (isZh) "智能体" else "Agents"
                                    SettingsPage.CONTROLLER -> if (isZh) "游戏控制器" else "Game Controller"
                                    SettingsPage.CUSTOM_KEYS -> if (isZh) "自定按键" else "Custom Keys"
                                    SettingsPage.VPN_CONNECTIONS -> if (editingKey != null) {
                                        if (isZh) "使用我的 VPN" else "Use My VPN"
                                    } else if (isZh) "VPN 连接" else "VPN Connections"
                                    SettingsPage.VPN -> if (isZh) "内置 Tailscale" else "Built-in Tailscale"
                                    SettingsPage.DISCONNECT_LOCK -> if (isZh) "断开连接后锁定" else "Lock After Disconnecting"
                                    SettingsPage.AUTO_UNLOCK -> if (isZh) "锁屏自动解锁" else "Auto-Unlock Mac"
                                    SettingsPage.MOUSE_GUIDE -> if (isZh) "设置蓝牙鼠标" else "Bluetooth Mouse Setup"
                                    SettingsPage.PRIVATE_CONNECTION -> if (isZh) "关于私密连接" else "About Private Connections"
                                    SettingsPage.SCREENS_INFO -> if (isZh) "屏幕模式说明" else "About Screen Modes"
                                },
                                color = palette.textPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.weight(1f)
                            )

                            // Independent refracting Liquid Glass "完成" capsule
                            LiquidGlassSurface(
                                cornerRadius = 19.dp,
                                backdrop = backdrop,
                                blurRadius = 10.dp,
                                tintAlpha = if (palette.isDark) 0.28f else 0.32f,
                                refractionPx = 14f,
                                dispersionPx = 0.30f,
                                shadowElevation = 14.dp,
                                highlightAlpha = 0.85f,
                                onClick = onDismiss,
                                modifier = Modifier.height(36.dp)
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

                        // Recessed Frosted Glass Search Pill (§8)
                        if (page == SettingsPage.MAIN) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 20.dp)
                                    .height(38.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (palette.isDark) Color.White.copy(alpha = 0.11f)
                                        else Color.Black.copy(alpha = 0.068f)
                                    )
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = YoseiIcons.SpotlightSearch,
                                        contentDescription = null,
                                        tint = palette.textPrimary.copy(alpha = 0.52f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Box(modifier = Modifier.weight(1f)) {
                                        if (searchQuery.isEmpty()) {
                                            Text(
                                                text = if (isZh) "搜索" else "Search",
                                                color = palette.textPrimary.copy(alpha = 0.48f),
                                                fontSize = 14.sp
                                            )
                                        }
                                        BasicTextField(
                                            value = searchQuery,
                                            onValueChange = { searchQuery = it },
                                            singleLine = true,
                                            textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp),
                                            cursorBrush = SolidColor(palette.accent),
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth().weight(1f)
                            .verticalScroll(scrollState)
                            .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        when (page) {
                            SettingsPage.MAIN -> SettingsMainContent(
                                q = searchQuery.trim().lowercase(),
                                desktopState = desktopState,
                                preferences = preferences,
                                pairedMacs = pairedMacs,
                                onMac = { selectedMac = it.keyBase64 },
                                customKeysCount = customKeys.size,
                                grid = grid,
                                isZh = isZh,
                                tailnetStatus = tailnetStatus,
                                unlockState = unlockState,
                                isSessionConnected = isSessionConnected,
                                onPreferencesChange = onPreferencesChange,
                                onClearPreviews = onClearPreviews,
                                onSendDiagnosticReport = onSendDiagnosticReport,
                                onOpenExternalUrl = onOpenExternalUrl,
                                onNavigate = { currentPage = it }
                            )
                            SettingsPage.GESTURES -> GesturesGuidePage(isZh, preferences)
                            SettingsPage.AGENTS -> AgentsGuidePage(isZh)
                            SettingsPage.CONTROLLER -> ControllerSettingsPage(
                                preferences = preferences,
                                isZh = isZh,
                                onPreferencesChange = onPreferencesChange,
                                onTrySandbox = {
                                    onDismiss()
                                    onTryControllerSandbox()
                                }
                            )
                            SettingsPage.CUSTOM_KEYS -> CustomKeysPage(
                                macApps = macApps,
                                customKeys = customKeys,
                                isZh = isZh,
                                onAdd = onAddCustomKey,
                                onRemove = onRemoveCustomKey
                            )
                            SettingsPage.VPN_CONNECTIONS -> {
                                val editing = pairedMacs.singleOrNull { it.keyBase64 == editingKey }
                                if (editing == null) PrivateVpnList(pairedMacs, isZh) { vpnKey = it }
                                else PrivateVpnEditor(editing, isZh, { vpnKey = null }, inline = true)
                            }
                            SettingsPage.VPN -> BuiltInTailnetPage(
                                isZh = isZh,
                                status = tailnetStatus,
                                probes = tailnetProbes,
                                macTailnetInfo = macTailnetInfo,
                                isSessionConnected = isSessionConnected,
                                onStartSignIn = onTailnetStartSignIn,
                                onOpenAuthUrl = onTailnetOpenAuthUrl,
                                onSignOut = onTailnetSignOut,
                                onRefresh = onTailnetRefresh,
                                onConnectPeer = onTailnetConnectPeer,
                                onMacBuiltInSignIn = onMacBuiltInSignIn
                            )
                            SettingsPage.DISCONNECT_LOCK -> DisconnectLockSettings(
                                desktopState, connectedMacName, isZh, onApplyLockPolicy
                            )
                            SettingsPage.AUTO_UNLOCK -> AutoUnlockSettingsPage(
                                preferences = preferences,
                                unlockState = unlockState,
                                connectedMacName = connectedMacName,
                                isSessionConnected = isSessionConnected,
                                isZh = isZh,
                                onPreferencesChange = onPreferencesChange,
                                onSetupMacUnlock = onSetupMacUnlock,
                                onSetMacUnlockAway = onSetMacUnlockAway,
                                onForgetMacUnlock = onForgetMacUnlock,
                                onTriggerManualUnlock = onTriggerManualUnlock
                            )
                            SettingsPage.MOUSE_GUIDE -> BluetoothMouseGuidePage(isZh)
                            SettingsPage.PRIVATE_CONNECTION -> PrivateConnectionInfoPage(isZh)
                            SettingsPage.SCREENS_INFO -> ScreensLearnMorePage(isZh)
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsMainContent(
    desktopState: MacDesktopState,
    q: String,
    preferences: PadPreferences,
    pairedMacs: List<PairedMac>,
    onMac: (PairedMac) -> Unit,
    customKeysCount: Int,
    grid: DesktopGrid,
    isZh: Boolean,
    tailnetStatus: BuiltInTailnetStatus,
    unlockState: MacUnlockSessionState,
    isSessionConnected: Boolean,
    onPreferencesChange: (PadPreferences) -> Unit,
    onClearPreviews: () -> Unit,
    onSendDiagnosticReport: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onNavigate: (SettingsPage) -> Unit
) {
    val palette = LocalYoseiPalette.current
    fun matches(vararg keys: String): Boolean = q.isEmpty() || keys.any { it.lowercase().contains(q) }

    // §8.1 Mac
    if (matches("mac", "配对", "加密", "paired", "电量", "合盖", "唤醒", "battery", "lid", "power", "画质", "比特率", "帧速率", "分辨率", "颜色", "picture", "quality", "bit rate")) {
        SettingsGroup(
            header = "Mac",
            footer = if (isZh) "与这些 Mac 的连接均经过端对端加密（Noise XX + CPace255）。" else "Connections to these Macs are end-to-end encrypted."
        ) {
            if (pairedMacs.isEmpty()) {
                SettingsRowText(if (isZh) "尚未配对 Mac" else "No paired Macs yet", "")
            } else {
                pairedMacs.forEachIndexed { idx, pm ->
                    if (idx > 0) SettingsDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onMac(pm) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(pm.name, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(if (isZh) "通过代码配对 · ${pm.host}" else "Paired via code · ${pm.host}", color = palette.textSecondary, fontSize = 12.sp)
                            if (isSessionConnected && pm.keyBase64 == desktopState.pictureKey) {
                                val power = desktopState.power
                                val summary = power.summary(isZh)
                                if (summary.isNotBlank()) Text(summary, color = palette.textSecondary, fontSize = 12.sp)
                                power.warning(isZh)?.let { Text(it, color = palette.warning, fontSize = 12.sp) }
                            }
                        }
                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = palette.accent, modifier = Modifier.size(15.dp))
                        Text(if (pm.keyBase64 == desktopState.pictureKey) {
                            if (isZh) "已连接" else "Connected"
                        } else grid.resolve(preferences.desktopSizes.read(pm.keyBase64)).sizeText, fontSize = 13.sp,
                            color = palette.textSecondary, modifier = Modifier.padding(start = 8.dp))
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = palette.textSecondary,
                            modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }

    // §8.2 连接
    if (matches("连接", "启动", "蜂窝", "udp", "connection", "vpn", "锁屏", "自动解锁", "密码", "unlock", "password", "断开连接后锁定", "lock after disconnecting")) {
        SettingsGroup(
            header = if (isZh) "连接" else "Connection",
            footer = if (isZh) "App 启动时打开你上次使用的 Mac。启用 UDP 7703 可获得最低延迟传输，不可达时自动回退 TCP。" else "Open your last Mac on launch. UDP 7703 provides lowest latency with automatic TCP fallback."
        ) {
            SettingsToggleRow(
                title = if (isZh) "启动时连接" else "Connect on Launch",
                checked = preferences.connectOnLaunch,
                onCheckedChange = { onPreferencesChange(preferences.copy(connectOnLaunch = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "让蜂窝数据保持就绪" else "Keep Cellular Ready",
                checked = preferences.keepCellularReady,
                onCheckedChange = { onPreferencesChange(preferences.copy(keepCellularReady = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "UDP 7703 加密加速" else "UDP 7703 Low-Latency",
                checked = preferences.udpEnabled,
                onCheckedChange = { onPreferencesChange(preferences.copy(udpEnabled = it)) }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "VPN 连接" else "VPN Connections", trailing = "",
                onClick = { onNavigate(SettingsPage.VPN_CONNECTIONS) }
            )
            SettingsDivider()
            val tsBadge = when (tailnetStatus.state) {
                BuiltInTailnetState.RUNNING -> tailnetStatus.selfIp.ifBlank { if (isZh) "已连接" else "Connected" }
                BuiltInTailnetState.STARTING -> if (isZh) "正在启动…" else "Starting…"
                BuiltInTailnetState.NEEDS_SIGN_IN -> if (isZh) "等待登录" else "Sign In"
                BuiltInTailnetState.NEEDS_APPROVAL -> if (isZh) "待批准" else "Approval"
                BuiltInTailnetState.FAILED -> if (isZh) "出错" else "Error"
                BuiltInTailnetState.OFF -> when {
                    tailnetStatus.systemTailscaleIp.isNotBlank() -> if (isZh) "系统 VPN" else "System VPN"
                    else -> if (isZh) "未开启" else "Off"
                }
            }
            SettingsNavRow(
                title = if (isZh) "内置 Tailscale（出门也能连）" else "Built-in Tailscale (Away)",
                trailing = tsBadge,
                onClick = { onNavigate(SettingsPage.VPN) }
            )
            SettingsDivider()
            val unlockBadge = when {
                isSessionConnected && unlockState.isConfigured -> if (isZh) "已绑定" else "Ready"
                isSessionConnected -> if (isZh) "未配置" else "Not Set"
                preferences.autoUnlockOnLockScreen -> if (isZh) "已开启" else "On"
                else -> if (isZh) "关闭" else "Off"
            }
            SettingsNavRow(
                title = if (isZh) "锁屏自动解锁 Mac" else "Auto-Unlock Mac at Lock Screen",
                trailing = unlockBadge,
                onClick = { onNavigate(SettingsPage.AUTO_UNLOCK) }
            )
            val policy = desktopState.policy
            if (isSessionConnected && policy != null) {
                SettingsDivider()
                SettingsNavRow(
                    title = if (isZh) "断开连接后锁定" else "Lock After Disconnecting",
                    trailing = when {
                        desktopState.result == PolicyResult.WAITING -> if (isZh) "等待确认…" else "Pending…"
                        policy.near == policy.away -> policy.near.label(isZh)
                        else -> if (isZh) "自定" else "Custom"
                    },
                    onClick = { onNavigate(SettingsPage.DISCONNECT_LOCK) }
                )
            }
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "关于私密连接…" else "About Private Connections…",
                trailing = "",
                onClick = { onNavigate(SettingsPage.PRIVATE_CONNECTION) }
            )
        }
    }

    // §8.5 预览与会话保持
    if (matches("预览", "壁纸", "保留会话", "25", "preview", "wallpaper", "keep session")) {
        SettingsGroup(
            header = null,
            footer = if (isZh) "关闭预览会清除平板上的预览图和壁纸。短暂切到后台时，会话保留最多 ${preferences.keepSessionSeconds} 秒。有智能体工作时会继续等待。点「断开连接」会直接结束会话。"
                else "Turning off previews clears cached screens and wallpapers. The session waits up to ${preferences.keepSessionSeconds}s in the background, longer while an agent works. Disconnect ends the session immediately."
        ) {
            SettingsToggleRow(
                title = if (isZh) "显示 Mac 预览" else "Show Mac Preview",
                checked = preferences.showMacPreview,
                onCheckedChange = {
                    onPreferencesChange(preferences.copy(showMacPreview = it))
                    if (!it) onClearPreviews()
                }
            )
            SettingsDivider()
            SettingsRowText(
                title = if (isZh) "离开后保留会话" else "Keep Session When Leaving",
                trailing = if (isZh) "最多 ${preferences.keepSessionSeconds} 秒" else "Up to ${preferences.keepSessionSeconds}s"
            )
        }
    }

    // §8.3 显示大小
    if (matches("显示大小", "分辨率", "缩放", "刷新率", "display", "scale", "120")) {
        DesktopSizeSettings(null, preferences, grid, onPreferencesChange)
    }

    // §8.4 窗口
    if (matches("窗口", "填满", "window", "fill")) {
        SettingsGroup(
            header = if (isZh) "窗口" else "Windows",
            footer = if (isZh) "你切换到的每个窗口都会填满此显示器一次，就像 Mac 上的「窗口」›「填充」一样。你自己调整过大小的窗口会保持原样。" else "Each window you switch to fills this display once, respecting windows you resize."
        ) {
            SettingsToggleRow(
                title = if (isZh) "填满窗口" else "Fill Windows",
                checked = preferences.fillWindows,
                onCheckedChange = { onPreferencesChange(preferences.copy(fillWindows = it)) }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "了解更多（屏幕模式）" else "Learn More (Screen Modes)",
                trailing = "",
                onClick = { onNavigate(SettingsPage.SCREENS_INFO) }
            )
        }
    }

    // §8.6 触摸 & 触摸并按住
    if (matches("触摸", "直接", "触控板", "按住", "跟踪速度", "滚动速度", "自然滚动", "scroll", "右键", "拖移", "touch", "trackpad", "hold")) {
        SettingsGroup(
            header = if (isZh) "触摸" else "Touch",
            footer = touchHelp(preferences.touchMode).hint(isZh)
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    RadioIllustrationCard(
                        title = if (isZh) "直接" else "Direct",
                        subtitle = if (isZh) "手指点哪即点按" else "Tap directly",
                        selected = preferences.touchMode == TouchMode.DIRECT,
                        onClick = { onPreferencesChange(preferences.copy(touchMode = TouchMode.DIRECT)) },
                        modifier = Modifier.weight(1f)
                    )
                    RadioIllustrationCard(
                        title = if (isZh) "触控板" else "Trackpad",
                        subtitle = if (isZh) "滑动移动指针" else "Slide pointer",
                        selected = preferences.touchMode == TouchMode.TRACKPAD,
                        onClick = { onPreferencesChange(preferences.copy(touchMode = TouchMode.TRACKPAD)) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "使用鼠标或触控板时直接触控" else "Direct Touch with Mouse/Trackpad",
                checked = preferences.directTouchWhenMouseConnected,
                onCheckedChange = { onPreferencesChange(preferences.copy(directTouchWhenMouseConnected = it)) }
            )
            SettingsDivider()
            AnimatedVisibility(preferences.touchMode != TouchMode.DIRECT) {
                Column(Modifier.menuInput(preferences.touchMode != TouchMode.DIRECT)) {
                    SettingsToggleRow(
                        title = if (isZh) "按住为辅助点按" else "Hold for Secondary Click",
                        checked = preferences.holdForSecondaryClick,
                        onCheckedChange = { onPreferencesChange(preferences.copy(holdForSecondaryClick = it)) }
                    )
                    SettingsDivider()
                }
            }
            SettingsNavRow(
                title = if (isZh) "设置蓝牙鼠标" else "Set Up Bluetooth Mouse",
                trailing = "",
                onClick = { onNavigate(SettingsPage.MOUSE_GUIDE) }
            )
        }
    }

    // §8.7 触控板参数
    AnimatedVisibility(preferences.touchMode != TouchMode.DIRECT &&
        matches("触控板", "跟踪速度", "滚动速度", "自然滚动", "trackpad", "scroll"),
        modifier = Modifier.menuInput(preferences.touchMode != TouchMode.DIRECT)) {
        SettingsGroup(header = if (isZh) "触控板" else "Trackpad",
            footer = if (isZh) "按住后移动可拖移。打开「按住为辅助点按」，按住后直接松开可右键点按。"
                else "Hold and move to drag. With Hold for Secondary Click enabled, release without moving to right-click.") {
            SettingsSliderRow(
                title = if (isZh) "跟踪速度" else "Tracking Speed",
                value = preferences.trackpadSpeed,
                onValueChange = { onPreferencesChange(preferences.copy(trackpadSpeed = it)) }
            )
            SettingsDivider()
            SettingsSliderRow(
                title = if (isZh) "滚动速度" else "Scrolling Speed",
                value = preferences.scrollSpeed,
                onValueChange = { onPreferencesChange(preferences.copy(scrollSpeed = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "自然滚动" else "Natural Scrolling",
                checked = preferences.naturalScrolling,
                onCheckedChange = { onPreferencesChange(preferences.copy(naturalScrolling = it)) }
            )
        }
    }

    // §8.8 捏合
    if (matches("捏合", "缩放", "pinch", "zoom")) {
        SettingsGroup(
            header = if (isZh) "捏合" else "Pinch",
            footer = touchHelp(preferences.touchMode).pinch(isZh, preferences.pinchTarget)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RadioIllustrationCard(
                    title = "Mac App",
                    subtitle = if (isZh) "在 App 内缩放" else "Zoom inside App",
                    selected = preferences.pinchTarget == PinchTarget.MAC_APP,
                    onClick = { onPreferencesChange(preferences.copy(pinchTarget = PinchTarget.MAC_APP)) },
                    modifier = Modifier.weight(1f)
                )
                RadioIllustrationCard(
                    title = if (isZh) "画面" else "View",
                    subtitle = if (isZh) "放大视频视口" else "Zoom video view",
                    selected = preferences.pinchTarget == PinchTarget.VIEWPORT,
                    onClick = { onPreferencesChange(preferences.copy(pinchTarget = PinchTarget.VIEWPORT)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }

    // §8.9–8.11 键盘 / 实体键盘 / 控制条 / App 按键
    if (matches("键盘", "esc", "控制条", "音量", "siri", "app 按键", "自定按键", "keyboard", "custom")) {
        SettingsGroup(
            header = if (isZh) "键盘与控制条" else "Keyboard & Control Strip",
            footer = if (isZh) "实体键盘接入后不再自动弹出软键盘，仍可点工具栏的键盘按钮打开。按住 App 按键可为前台 App 设置快捷键。"
                else "With a hardware keyboard, tap the toolbar keyboard button to open the soft keyboard manually. Hold an app key to add a shortcut for the frontmost app."
        ) {
            SettingsRowText(if (isZh) "实体键盘" else "Hardware Keyboard",
                if (LocalInputHardware.current.keyboard) { if (isZh) "已连接" else "Connected" }
                else if (isZh) "未检测到" else "Not Detected")
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "文本栏时显示键盘" else "Show on Text Fields",
                checked = preferences.showKeyboardOnTextField,
                onCheckedChange = { onPreferencesChange(preferences.copy(showKeyboardOnTextField = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "实体键盘时显示 Esc 键" else "Esc Key with Hardware Keyboard",
                checked = preferences.showEscWithPhysicalKeyboard,
                onCheckedChange = { onPreferencesChange(preferences.copy(showEscWithPhysicalKeyboard = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "控制条：音量和静音" else "Control Strip: Volume & Mute",
                checked = preferences.controlStripVolume,
                onCheckedChange = { onPreferencesChange(preferences.copy(controlStripVolume = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "控制条：Siri" else "Control Strip: Siri",
                checked = preferences.controlStripSiri,
                onCheckedChange = { onPreferencesChange(preferences.copy(controlStripSiri = it)) }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "自定按键" else "Custom Keys",
                trailing = if (customKeysCount > 0) "$customKeysCount" else if (isZh) "无" else "None",
                onClick = { onNavigate(SettingsPage.CUSTOM_KEYS) }
            )
        }
    }

    // §8.12 剪贴板
    if (matches("剪贴板", "粘贴", "图片", "clipboard", "paste", "image")) {
        SettingsGroup(
            header = if (isZh) "剪贴板" else "Clipboard",
            footer = if (isZh) "开启自动发送后，Yosei-Mi 在前台可读取剪贴板时会同步新拷贝的文字或图片。点「粘贴」或按 ⌘V 会主动读取并粘贴一项内容。拖放支持一段文字、一个链接或一张图片。"
                else "Auto-send syncs new text or images when Android allows foreground clipboard access. Paste or ⌘V explicitly reads one item. Drag one text selection, link or image to the Mac."
        ) {
            SettingsToggleRow(
                title = if (isZh) "双向剪贴板同步（文字与图片）" else "Shared Clipboard (Text & Images)",
                checked = preferences.clipboardSync,
                onCheckedChange = { onPreferencesChange(preferences.copy(clipboardSync = it)) }
            )
            if (preferences.clipboardSync) {
                SettingsDivider()
                SettingsToggleRow(
                    title = if (isZh) "自动将平板拷贝的内容发送到 Mac" else "Auto-Send Tablet Copies to Mac",
                    checked = preferences.sendTabletClipboardToMac,
                    onCheckedChange = { onPreferencesChange(preferences.copy(sendTabletClipboardToMac = it)) }
                )
            }
        }
    }

    // §8.13 游戏控制器 & 触感反馈
    if (matches("游戏", "控制器", "手柄", "触感", "振动", "controller", "haptic")) {
        SettingsGroup(header = if (isZh) "游戏控制器与触感反馈" else "Game Controller & Haptics") {
            SettingsNavRow(
                title = if (isZh) "游戏控制器" else "Game Controller",
                trailing = preferences.controllerSkin.label,
                onClick = { onNavigate(SettingsPage.CONTROLLER) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "App 触感反馈" else "App Haptics",
                checked = preferences.appHaptics,
                onCheckedChange = { onPreferencesChange(preferences.copy(appHaptics = it)) }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "自定键盘触感反馈" else "Custom Keyboard Haptics",
                checked = preferences.customKeyboardHaptics,
                onCheckedChange = { onPreferencesChange(preferences.copy(customKeyboardHaptics = it)) }
            )
        }
    }

    // §8.14 App 图标配色 & 外观语言
    if (matches("图标", "青铜", "主题", "深色", "语言", "theme", "bronze", "dark", "language")) {
        SettingsGroup(
            header = if (isZh) "App 图标与外观" else "App Icon & Appearance",
            footer = if (isZh) "主题色随 App 图标配色变化（连接按钮、开关、滑块、选中态同步应用）。" else "Accent color follows your chosen icon palette."
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                YoseiThemeStyle.entries.forEach { style ->
                    val swatch = paletteFor(style, preferences.darkMode).accent
                    val selected = preferences.themeStyle == style
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) swatch.copy(alpha = 0.16f) else palette.bgBase,
                        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) swatch else palette.borderSubtle),
                        modifier = Modifier
                            .weight(1f)
                            .clickable { onPreferencesChange(preferences.copy(themeStyle = style)) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Box(Modifier.size(12.dp).clip(CircleShape).background(swatch))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (isZh) style.labelZh else style.labelEn,
                                color = palette.textPrimary,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "深色外观" else "Dark Appearance",
                checked = preferences.darkMode,
                onCheckedChange = { onPreferencesChange(preferences.copy(darkMode = it)) }
            )
            SettingsDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (isZh) "界面语言" else "Language", color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BronzeSegmentChip("简体中文", preferences.language == AppLanguage.ZH, {
                        onPreferencesChange(preferences.copy(language = AppLanguage.ZH))
                    })
                    BronzeSegmentChip("English", preferences.language == AppLanguage.EN, {
                        onPreferencesChange(preferences.copy(language = AppLanguage.EN))
                    })
                }
            }
        }
    }

    // §8.16 帮助与诊断
    if (matches("帮助", "手势", "智能体", "诊断", "报告", "agent", "gesture", "help", "diagnostic")) {
        SettingsGroup(
            header = if (isZh) "帮助" else "Help",
            footer = if (isZh) "诊断报告仅包含本地连接与解码统计日志，绝不包含屏幕画面、剪贴板内容或加密私钥。" else "Diagnostic reports contain only local connection telemetry—never screen images, clipboard data, or private keys."
        ) {
            SettingsNavRow(
                title = if (isZh) "手势与快捷键" else "Gestures & Shortcuts",
                trailing = "",
                onClick = { onNavigate(SettingsPage.GESTURES) }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "智能体" else "Agents",
                trailing = "",
                onClick = { onNavigate(SettingsPage.AGENTS) }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "发送诊断报告" else "Send Diagnostic Report",
                trailing = if (isZh) "分享日志" else "Share",
                onClick = onSendDiagnosticReport
            )
        }
    }

    // §8.17 关于与开源仓库
    val repoUrl = "https://github.com/Eternallwy/yosei-pad-for-xiaomi"
    if (matches("关于", "开源", "仓库", "源码", "github", "repo", "about", "source", repoUrl)) {
        SettingsGroup(
            header = if (isZh) "关于" else "About"
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenExternalUrl(repoUrl) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(
                            if (palette.isDark) Color.White.copy(alpha = 0.10f)
                            else Color.Black.copy(alpha = 0.06f)
                        )
                        .clickable { onOpenExternalUrl(repoUrl) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = YoseiIcons.GitHub,
                        contentDescription = "GitHub",
                        tint = palette.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isZh) "GitHub 仓库" else "GitHub Repository",
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = repoUrl.removePrefix("https://"),
                        color = palette.textSecondary,
                        fontSize = 12.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = palette.textSecondary.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/**
 * §6 Complete Gestures & Shortcuts guide matching plate 06-gestures.png
 */
@Composable
private fun GesturesGuidePage(isZh: Boolean, preferences: PadPreferences) {
    val help = touchHelp(preferences.touchMode)
    val direct = help != TouchHelp.TRACKPAD
    val native = help == TouchHelp.NATIVE
    fun t(c: String, e: String) = if (isZh) c else e
    val palette = LocalYoseiPalette.current
    SettingsGroup(
        header = if (isZh) "触摸" else "Touch",
        footer = help.hint(isZh)
    ) {
        val touchItems = buildList {
            if (direct) {
                add(Triple(1, t("轻点", "Tap"), t("点按手指所指的位置", "Click under your finger")))
                if (native) add(Triple(1, t("单指轻扫", "Swipe"), t("滚动", "Scroll")))
                if (help == TouchHelp.FALLBACK) add(Triple(2, t("双指拖移", "Two-finger drag"), t("滚动", "Scroll")))
                add(Triple(1, t("按住，然后移动", "Hold, then move"), t("选择文本或移动项目", "Select text or drag")))
            } else {
                add(Triple(1, t("单指滑动", "Slide with one finger"), t("移动指针", "Move pointer")))
                add(Triple(1, t("轻点", "Tap"), t("在指针处点按", "Click at pointer")))
                add(Triple(2, t("双指拖移", "Two-finger drag"), t("滚动", "Scroll")))
                add(Triple(1, t("按住，然后移动", "Hold, then move"), t("选择文本或移动项目", "Select text or drag")))
            }
            add(Triple(1, t("轻点两下", "Double-tap"), t("连按", "Double-click")))
            if (native) {
                add(Triple(2, t("捏合", "Pinch"), t("由 Mac 处理", "Handled by Mac")))
            } else {
                if (preferences.holdForSecondaryClick)
                    add(Triple(1, t("按住，然后松开", "Hold, then lift"), t("右键点按", "Right-click")))
                add(Triple(2, t("双指轻点", "Two-finger tap"), t("右键点按", "Right-click")))
                add(Triple(3, t("三指轻点", "Three-finger tap"), t("中键点按", "Middle-click")))
                add(Triple(3, t("三指轻点两下", "Three-finger double-tap"), t("缩放画面或还原", "Zoom view or reset")))
                add(Triple(2, t("捏合", "Pinch"), if (preferences.pinchTarget == PinchTarget.VIEWPORT)
                    t("放大平板画面", "Zoom view") else t("在 Mac App 中缩放", "Zoom in Mac app")))
            }
            add(Triple(4, t("四指轻点", "Four-finger tap"), t("显示或隐藏控制", "Show or hide controls")))
        }
        touchItems.forEachIndexed { idx, (dots, gesture, action) ->
            if (idx > 0) SettingsDivider()
            GestureRow(dots, gesture, action)
        }
    }

    SettingsGroup(
        header = if (isZh) "触控板" else "Trackpad",
        footer = if (isZh) "当「触摸」设为「触控板」时，一根手指移动指针或拖动期间可用。" else "While moving or dragging with one finger in Trackpad mode."
    ) {
        GestureRow(2, if (isZh) "轻点第二根手指" else "Tap second finger", if (isZh) "在指针处点按 / 连按" else "Click / double-click")
        SettingsDivider()
        GestureRow(2, if (isZh) "按住第二根手指" else "Hold second finger", if (isZh) "右键点按" else "Right-click")
        SettingsDivider()
        GestureRow(2, if (isZh) "拖移时再加一根手指" else "Add finger while dragging", if (isZh) "接力继续拖移" else "Hand-off drag")
    }

    SettingsGroup(
        header = if (isZh) "更多触控板手势" else "More Trackpad Gestures",
        footer = if (isZh) "双指轻点会稍等片刻，看是否还有下一次轻点（智能缩放）。" else "Two-finger tap waits briefly to distinguish Smart Zoom."
    ) {
        GestureRow(2, if (isZh) "双指轻点两下" else "Two-finger double-tap", if (isZh) "智能缩放" else "Smart Zoom")
        SettingsDivider()
        GestureRow(3, if (isZh) "三指左右轻扫" else "Three-finger swipe L/R", if (isZh) "在全屏幕 App 之间轻扫" else "Switch Spaces")
        SettingsDivider()
        GestureRow(3, if (isZh) "三指向上轻扫" else "Three-finger swipe up", if (isZh) "调度中心" else "Mission Control")
        SettingsDivider()
        GestureRow(3, if (isZh) "三指向下轻扫" else "Three-finger swipe down", if (isZh) "应用程序 Exposé" else "App Exposé")
        SettingsDivider()
        GestureRow(4, if (isZh) "四指左右轻扫" else "Four-finger swipe L/R", if (isZh) "切换 App" else "Switch App")
    }

    SettingsGroup(header = if (isZh) "键盘快捷键" else "Keyboard Shortcuts") {
        SettingsRowText("⌃⌥⌘C", if (isZh) "显示或隐藏控制" else "Show or Hide Controls")
        SettingsDivider()
        SettingsRowText("⌃⌥⌘D", if (isZh) "在 Mac 上听写" else "Dictate on Mac")
        SettingsDivider()
        SettingsRowText("⌘Z", if (isZh) "在 Mac 上撤销" else "Undo on Mac")
        SettingsDivider()
        SettingsRowText("⌘V", if (isZh) "粘贴平板拷贝的内容" else "Paste from Tablet")
    }
}

@Composable
private fun GestureRow(dots: Int, gesture: String, action: String) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.width(34.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(dots) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(palette.accent))
            }
        }
        Text(gesture, color = palette.textPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text(action, color = palette.textSecondary, fontSize = 13.sp)
    }
}

/**
 * §9 Agents Guide matching plate 07-agents.png
 */
@Composable
private fun AgentsGuidePage(isZh: Boolean) {
    val palette = LocalYoseiPalette.current
    val items = listOf(
        (if (isZh) "在独立屏幕上" else "On Their Own Screen") to
            (if (isZh) "它会打开自己的 App 并在其中工作，带有一个此 App 颜色的专属指针。你的指针和键盘照常可用。" else "Each agent works in its own space with a colored pointer while yours remains free."),
        (if (isZh) "一次多个" else "Many at Once") to
            (if (isZh) "最多八个智能体可以在那里一起工作，每个都有自己的 App 和独有颜色的指针。" else "Up to eight agents can work side by side with unique colored pointers."),
        (if (isZh) "不碍事" else "Out of the Way") to
            (if (isZh) "它们的横幅会折叠成屏幕侧边的一个把手。每个智能体操作时，其圆点会亮起，你可以在圆点下方切换。" else "Their banner folds into a side handle with glowing dots for each active agent."),
        (if (isZh) "你优先" else "You Come First") to
            (if (isZh) "轻点它们的屏幕或「暂停」，它们会停下，直到你让它们继续。智能体工作时，离开 App 也不会中断会话。" else "Tap their screen or Pause to take over. Sessions stay alive while agents work."),
        (if (isZh) "会先询问" else "Asks First") to
            (if (isZh) "在使用受保护的 App（例如「终端」或你的密码）之前，它会在这台平板上弹出确认。" else "Before touching protected apps like Terminal or Passwords, it asks here first.")
    )
    SettingsGroup(
        header = null,
        footer = if (isZh) "在 Mac 上的「Yosei」›「设置」›「智能体」中，选取智能体可以做什么及需要询问的 App。" else "Configure allowed actions in Yosei › Settings › Agents on your Mac."
    ) {
        items.forEachIndexed { idx, (title, desc) ->
            if (idx > 0) SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(title, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(desc, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

/**
 * §10 Game Controller Settings matching plate 08-controller.png
 */
@Composable
private fun ControllerSettingsPage(
    preferences: PadPreferences,
    isZh: Boolean,
    onPreferencesChange: (PadPreferences) -> Unit,
    onTrySandbox: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    SettingsGroup(
        header = null,
        footer = if (isZh) "来自 Mac 游戏的振动和扳机效果，适用于受支持的控制器和屏幕控制器。" else "Rumble and trigger haptics for hardware and on-screen controllers."
    ) {
        SettingsRowText(if (isZh) "实体手柄" else "Hardware Controller",
            if (LocalInputHardware.current.gamepad) { if (isZh) "已连接" else "Connected" }
            else if (isZh) "未检测到" else "Not Detected")
        SettingsDivider()
        SettingsToggleRow(
            title = if (isZh) "控制器振动" else "Controller Rumble",
            checked = preferences.controllerRumble,
            onCheckedChange = { onPreferencesChange(preferences.copy(controllerRumble = it)) }
        )
    }

    SettingsGroup(
        header = if (isZh) "屏幕控制器" else "On-Screen Controller",
        footer = if (isZh) "无需 Mac，即可在「试用控制器」中测试布局和振动反馈。Mac 游戏会将其识别为 DualSense。" else "Try your layout and rumble without a Mac. Reported as DualSense to Mac games."
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ControllerSkin.entries.forEach { skin ->
                RadioIllustrationCard(
                    title = skin.label,
                    subtitle = if (skin == ControllerSkin.XBOX) "A B X Y" else "DualSense",
                    selected = preferences.controllerSkin == skin,
                    onClick = { onPreferencesChange(preferences.copy(controllerSkin = skin)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
        SettingsDivider()
        SettingsNavRow(
            leadingIcon = YoseiIcons.Gamepad,
            title = if (isZh) "在游戏中试用控制器" else "Try Controller",
            trailing = if (isZh) "无需 Mac" else "Offline",
            onClick = onTrySandbox
        )
    }

    SettingsGroup(
        header = if (isZh) "会话中" else "In Session",
        footer = if (isZh) "「屏幕上」会将手柄叠放在 Mac 画面上。接入实体手柄时隐藏这层按键，断开后恢复。「仅控制器」仍可使用屏幕按键。"
            else "A connected gamepad hides the on-screen overlay until unplugged. The dedicated Controller Only screen remains available."
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            ControllerInSessionPlacement.entries.forEach { p ->
                RadioIllustrationCard(
                    title = if (isZh) p.labelZh else p.labelEn,
                    subtitle = if (p == ControllerInSessionPlacement.ON_SCREEN) "Overlay" else "Mac Screen",
                    selected = preferences.controllerPlacement == p,
                    onClick = { onPreferencesChange(preferences.copy(controllerPlacement = p)) },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

/**
 * §7.4 Custom Keys Manager matching plate 09-custom-keys.png
 */
@Composable
private fun CustomKeysPage(
    macApps: List<app.yosei.pad.protocol.MacAppItem>,
    customKeys: List<CustomKeyItem>,
    isZh: Boolean,
    onAdd: (CustomKeyItem) -> Unit,
    onRemove: (String) -> Unit
) {
    val palette = LocalYoseiPalette.current
    var adding by remember { mutableStateOf(false) }
    if (adding) {
        ShortcutEditor(isZh, macApps, onSave = {
            onAdd(it)
            adding = false
        }, onDismiss = { adding = false })
    }
    SettingsGroup(null) {
        SettingsNavRow(if (isZh) "新增快捷键" else "Add Shortcut", "", Icons.Rounded.Add) { adding = true }
    }

    if (customKeys.isEmpty()) {
        SettingsGroup(header = null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(if (isZh) "尚无自定按键" else "No Custom Keys Yet", color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (isZh) "添加你常用的快捷键，例如 ⇧F。它会出现在「快捷键」列表中，位于 App 按键和 Mac 按键行的末尾。" else "Add shortcuts like ⇧F. They appear in Shortcuts and at the end of the Mac key row.",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                Text(if (isZh) "添加自定按键" else "Add Custom Key", color = palette.accent,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable { adding = true }.padding(12.dp))
            }
        }
    } else {
        SettingsGroup(header = if (isZh) "已保存的自定按键" else "Saved Custom Keys") {
            customKeys.forEachIndexed { idx, item ->
                if (idx > 0) SettingsDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.label, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(
                            text = CustomKeyStore.formatShortcutBadge(item.macVk, item.mods) +
                                (item.bundleId?.let { id -> " · " + (macApps.firstOrNull { it.bundleId == id }?.name ?: id) }
                                    ?: if (isZh) " · 所有 App" else " · All Apps"),
                            color = palette.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                    IconButton(onClick = { onRemove(item.id) }) {
                        Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = palette.danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }

}

fun charToMacVk(ch: Char): Int? = MacKeyMap.charToHidUsage(ch)

// --- Shared iOS-styled Settings Primitives ---

@Composable
private fun BronzeRadioCircle(selected: Boolean) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(if (selected) palette.accent else Color.Transparent)
            .border(1.5.dp, if (selected) palette.accent else palette.textSecondary.copy(alpha = 0.45f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(13.dp))
        }
    }
}

@Composable
private fun RadioIllustrationCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(
                when {
                    selected -> palette.accent.copy(alpha = if (palette.isDark) 0.24f else 0.14f)
                    palette.isDark -> Color.White.copy(alpha = 0.08f)
                    else -> Color.Black.copy(alpha = 0.045f)
                }
            )
            .border(
                width = if (selected) 1.5.dp else 0.6.dp,
                color = if (selected) palette.accent else Color.White.copy(alpha = if (palette.isDark) 0.14f else 0.50f),
                shape = RoundedCornerShape(16.dp)
            )
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Text(title, color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = palette.textPrimary.copy(alpha = 0.60f), fontSize = 11.sp)
            Spacer(Modifier.height(2.dp))
            BronzeRadioCircle(selected = selected)
        }
    }
}

@Composable
fun BronzeSegmentChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.iosSoftShadow(
                        isCircle = true,
                        elevation = 6.dp,
                        isDark = palette.isDark,
                        alphaOverride = if (palette.isDark) 0.28f else 0.08f
                    )
                } else Modifier
            )
            .clip(CircleShape)
            .background(
                if (selected) {
                    if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.94f)
                } else {
                    if (palette.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.055f)
                }
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (selected) palette.textPrimary else palette.textPrimary.copy(alpha = 0.72f),
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        )
    }
}

@Composable
fun BronzeIconSegmentChip(
    icon: ImageVector,
    contentDesc: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    Box(
        modifier = modifier
            .then(
                if (selected) {
                    Modifier.iosSoftShadow(
                        isCircle = true,
                        elevation = 6.dp,
                        isDark = palette.isDark,
                        alphaOverride = if (palette.isDark) 0.28f else 0.08f
                    )
                } else Modifier
            )
            .clip(CircleShape)
            .background(
                if (selected) {
                    if (palette.isDark) Color.White.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.94f)
                } else {
                    if (palette.isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.055f)
                }
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDesc,
                tint = if (selected) palette.textPrimary else palette.textPrimary.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

@Composable
internal fun SettingsGroup(
    header: String?,
    footer: String? = null,
    content: @Composable () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!header.isNullOrBlank()) {
            Text(
                text = header,
                color = palette.textPrimary.copy(alpha = 0.62f),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(start = 14.dp)
            )
        }
        // Translucent frosted glass group container letting background colors glow softly through
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(
                    if (palette.isDark) Color.White.copy(alpha = 0.09f)
                    else Color.White.copy(alpha = 0.58f)
                )
                .border(
                    width = 0.6.dp,
                    color = Color.White.copy(alpha = if (palette.isDark) 0.14f else 0.68f),
                    shape = RoundedCornerShape(20.dp)
                )
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
        if (!footer.isNullOrBlank()) {
            Text(
                text = footer,
                color = palette.textPrimary.copy(alpha = 0.56f),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(horizontal = 14.dp)
            )
        }
    }
}

@Composable
internal fun SettingsDivider() {
    val palette = LocalYoseiPalette.current
    HorizontalDivider(
        color = palette.textPrimary.copy(alpha = if (palette.isDark) 0.10f else 0.07f),
        modifier = Modifier.padding(start = 16.dp)
    )
}

@Composable
private fun BuiltInTailnetPage(
    isZh: Boolean,
    status: BuiltInTailnetStatus,
    probes: Map<String, TailnetPeerProbe>,
    macTailnetInfo: MacTailnetInfo,
    isSessionConnected: Boolean,
    onStartSignIn: () -> Unit,
    onOpenAuthUrl: (String) -> Unit,
    onSignOut: () -> Unit,
    onRefresh: () -> Unit,
    onConnectPeer: (ip: String, name: String) -> Unit,
    onMacBuiltInSignIn: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val statusDotColor = when (status.state) {
        BuiltInTailnetState.RUNNING -> palette.success
        BuiltInTailnetState.STARTING, BuiltInTailnetState.NEEDS_SIGN_IN, BuiltInTailnetState.NEEDS_APPROVAL -> palette.accent
        BuiltInTailnetState.FAILED -> palette.danger
        BuiltInTailnetState.OFF -> palette.textSecondary.copy(alpha = 0.45f)
    }
    val statusTitle = when (status.state) {
        BuiltInTailnetState.OFF -> if (isZh) "内置 Tailscale 未开启" else "Built-in Tailscale Off"
        BuiltInTailnetState.STARTING -> if (isZh) "正在启动内置 Tailscale 节点…" else "Starting Built-in Tailscale…"
        BuiltInTailnetState.NEEDS_SIGN_IN -> if (isZh) "请在浏览器中登录 Tailscale" else "Sign In to Tailscale in Browser"
        BuiltInTailnetState.NEEDS_APPROVAL -> if (isZh) "等待 Tailnet 管理员批准此设备" else "Waiting for Tailnet Admin Approval"
        BuiltInTailnetState.RUNNING -> if (isZh) "内置 Tailscale 已就绪" else "Built-in Tailscale Connected"
        BuiltInTailnetState.FAILED -> if (isZh) "内置 Tailscale 启动失败" else "Built-in Tailscale Error"
    }

    SettingsGroup(
        header = if (isZh) "免安装内置 Tailscale (tsnet)" else "Install-Free Built-in Tailscale (tsnet)",
        footer = if (isZh) "内置 Tailscale 不占用系统 VPN，可直连或通过中继连接 Mac。使用独立版时，请到「Mac 设置 → 专用 VPN」保存地址。" else "Built-in Tailscale supports direct and relayed connections without using the Android VPN slot. For standalone Tailscale, use Mac Settings → Private VPN."
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusTitle,
                        color = palette.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    val sub = when {
                        status.state == BuiltInTailnetState.RUNNING && status.tailnetName.isNotBlank() ->
                            "${status.tailnetName} · ${status.selfIp}"
                        status.state == BuiltInTailnetState.FAILED && status.error.isNotBlank() ->
                            status.error
                        status.state == BuiltInTailnetState.NEEDS_SIGN_IN && status.authUrl.isNotBlank() ->
                            status.authUrl
                        else -> if (isZh) "用户态 WireGuard · 端对端加密" else "User-space WireGuard · End-to-End Encrypted"
                    }
                    Text(
                        text = sub,
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                }
            }

            if (status.state == BuiltInTailnetState.RUNNING) {
                if (status.selfIp.isNotBlank()) {
                    SettingsRowText(
                        title = if (isZh) "本机 Tailscale IP" else "Tablet Tailscale IP",
                        trailing = status.selfIp
                    )
                }
                if (status.selfDns.isNotBlank()) {
                    SettingsRowText(
                        title = "MagicDNS",
                        trailing = status.selfDns
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (status.state) {
                    BuiltInTailnetState.OFF, BuiltInTailnetState.FAILED -> {
                        Button(
                            onClick = onStartSignIn,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "开启并登录 Tailscale" else "Enable & Sign In")
                        }
                    }
                    BuiltInTailnetState.STARTING -> {
                        Button(
                            onClick = onRefresh,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "刷新登录状态" else "Refresh Status")
                        }
                    }
                    BuiltInTailnetState.NEEDS_SIGN_IN -> {
                        Button(
                            onClick = {
                                if (status.authUrl.isNotBlank()) onOpenAuthUrl(status.authUrl)
                                else onStartSignIn()
                            },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "打开 Tailscale 登录页" else "Open Tailscale Login")
                        }
                    }
                    BuiltInTailnetState.NEEDS_APPROVAL -> {
                        Button(
                            onClick = onRefresh,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "检查批准状态" else "Check Approval")
                        }
                    }
                    BuiltInTailnetState.RUNNING -> {
                        Button(
                            onClick = onRefresh,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (palette.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.07f),
                                contentColor = palette.textPrimary
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "刷新设备列表" else "Refresh Peers")
                        }
                        Button(
                            onClick = onSignOut,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.danger.copy(alpha = 0.14f),
                                contentColor = palette.danger
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isZh) "退出登录" else "Sign Out")
                        }
                    }
                }
            }
        }
    }

    if (status.systemTailscaleIp.isNotBlank()) {
        SettingsGroup(header = if (isZh) "系统级 VPN 检测" else "System VPN") {
            SettingsRowText(
                title = if (isZh) "系统 Tailscale 已激活" else "System Tailscale Active",
                trailing = status.systemTailscaleIp
            )
        }
    }

    val macPeers = status.peers
        .filter { it.isMac && it.primaryIp != null }
        .sortedWith(
            compareByDescending<app.yosei.pad.tailnet.TailnetPeer> {
                it.online && probes[it.primaryIp]?.state == TailnetYoseiProbeState.AVAILABLE
            }
                .thenByDescending { it.online }
                .thenByDescending { it.curAddr.isNotBlank() }
                .thenBy { it.hostName.lowercase() }
        )
    if (status.state == BuiltInTailnetState.RUNNING) {
        val readyCount = macPeers.count { it.online && probes[it.primaryIp]?.state == TailnetYoseiProbeState.AVAILABLE }
        SettingsGroup(
            header = if (isZh) "Tailnet 中的 Mac（$readyCount 台已开 Yosei / 共 ${macPeers.size} 台）"
            else "Macs in Tailnet ($readyCount Yosei ready / ${macPeers.size} total)",
            footer = if (isZh) "仅检测到已开启 Yosei 服务的在线 Mac 会自动显示在首页「电脑」列表中；此处保留全部 Tailnet 节点以便排查或手动直连。"
            else "Only online Macs running Yosei appear automatically on Computers; all Tailnet Macs remain listed here for diagnostics."
        ) {
            if (macPeers.isEmpty()) {
                SettingsRowText(
                    title = if (isZh) "暂未发现其它 Mac 设备" else "No Mac peers found yet",
                    trailing = if (isZh) "请在 Mac 上登录同一账号" else "Sign in on Mac"
                )
            } else {
                macPeers.forEachIndexed { idx, peer ->
                    if (idx > 0) SettingsDivider()
                    val ip = peer.primaryIp ?: return@forEachIndexed
                    val probe = probes[ip]
                    val yoseiReady = peer.online && probe?.state == TailnetYoseiProbeState.AVAILABLE
                    val dotColor = when {
                        !peer.online -> palette.textSecondary.copy(alpha = 0.35f)
                        yoseiReady -> palette.success
                        probe?.state == TailnetYoseiProbeState.PROBING -> palette.accent
                        else -> palette.textSecondary.copy(alpha = 0.55f)
                    }
                    val displayTitle = probe?.hostName?.takeIf { it.isNotBlank() && it != peer.hostName }
                        ?.let { "${peer.hostName} ($it)" }
                        ?: peer.hostName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onConnectPeer(ip, probe?.hostName?.ifBlank { peer.hostName } ?: peer.hostName) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(displayTitle, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            val yoseiTag = when {
                                !peer.online -> if (isZh) "离线" else "Offline"
                                probe?.state == TailnetYoseiProbeState.AVAILABLE -> if (isZh) "Yosei 就绪" else "Yosei Ready"
                                probe?.state == TailnetYoseiProbeState.PROBING -> if (isZh) "检测 Yosei 中…" else "Checking Yosei…"
                                probe?.state == TailnetYoseiProbeState.UNAVAILABLE -> if (isZh) "未检测到 Yosei (7700)" else "No Yosei on 7700"
                                else -> if (isZh) "在线" else "Online"
                            }
                            val routeTag = when {
                                !peer.online -> ""
                                peer.curAddr.isNotBlank() -> if (isZh) " · 直连" else " · Direct"
                                peer.relay.isNotBlank() -> if (isZh) " · 中继 (${peer.relay})" else " · Relay (${peer.relay})"
                                else -> ""
                            }
                            Text("$ip · $yoseiTag$routeTag", color = palette.textSecondary, fontSize = 12.sp)
                        }
                        BronzeSegmentChip(
                            text = if (isZh) "连接" else "Connect",
                            selected = yoseiReady,
                            onClick = { onConnectPeer(ip, probe?.hostName?.ifBlank { peer.hostName } ?: peer.hostName) }
                        )
                    }
                }
            }
        }
    }

    if (isSessionConnected) {
        SettingsGroup(
            header = if (isZh) "当前已连接的 Mac" else "Connected Mac",
            footer = if (isZh) "如果 Mac 端尚未登录内置 Tailscale，可直接从这里触发 Mac 端打开 Tailscale 登录页。" else "Trigger built-in Tailscale sign-in on your connected Mac directly from here."
        ) {
            SettingsRowText(
                title = if (isZh) "Mac 端内置 Tailscale 状态" else "Mac Built-in Tailnet",
                trailing = macTailnetInfo.address.ifBlank { macTailnetInfo.state }
            )
            SettingsDivider()
            SettingsNavRow(
                title = if (isZh) "在 Mac 上打开 Tailscale 登录" else "Sign In Tailscale on Mac",
                trailing = "",
                onClick = onMacBuiltInSignIn
            )
        }
    }
}

@Composable
private fun BluetoothMouseGuidePage(isZh: Boolean) {
    val palette = LocalYoseiPalette.current
    SettingsGroup(
        header = if (isZh) "蓝牙鼠标与外接键盘" else "Bluetooth Mouse & Keyboard",
        footer = if (isZh) "开启「使用鼠标或触控板时直接触控」后，使用鼠标移动指针的同时仍可直接用手指点按 Mac 屏幕元素。" else "Enable Direct Touch with Mouse to tap Mac UI elements with your finger while also using a Bluetooth mouse."
    ) {
        val items = listOf(
            (if (isZh) "配对鼠标" else "Pair Your Mouse") to
                (if (isZh) "在 Android 平板「系统设置」›「蓝牙」中配对任意蓝牙鼠标或触控板。" else "Pair any Bluetooth mouse or trackpad in Android Settings › Bluetooth."),
            (if (isZh) "原生右键、中键与滚轮" else "Native Right-Click, Middle-Click & Scroll") to
                (if (isZh) "$APP_TITLE 直接透传 Android 鼠标悬停坐标、左/右/中键点按与高精度平滑滚轮到 macOS。" else "$APP_TITLE forwards hover coordinates, primary/secondary/middle clicks, and smooth scroll directly to macOS."),
            (if (isZh) "外接硬件键盘快捷键" else "Hardware Keyboard Shortcuts") to
                (if (isZh) "支持 ⌘/⌥/⌃/⇧ 完整映射；按 ⌃⌥⌘C 可快速显示或隐藏顶部控制条，按 ⌃⌥⌘D 触发 Mac 听写。" else "Full ⌘/⌥/⌃/⇧ mapping; press ⌃⌥⌘C to toggle controls and ⌃⌥⌘D for Mac dictation.")
        )
        items.forEachIndexed { idx, (t, d) ->
            if (idx > 0) SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(t, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(d, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun PrivateConnectionInfoPage(isZh: Boolean) {
    val palette = LocalYoseiPalette.current
    SettingsGroup(
        header = if (isZh) "端对端加密架构" else "End-to-End Encryption",
        footer = if (isZh) "画面、输入、音频和剪贴板在平板与 Mac 之间加密传输。使用 Tailscale 时，网络可能经过中继。" else "Video, input, audio and clipboard data are encrypted between the tablet and Mac. Tailscale connections can use a relay."
    ) {
        val items = listOf(
            "Noise_XX_25519_AESGCM_SHA256" to
                (if (isZh) "每次会话建立双向认证的 X25519 临时密钥交换与 AES-256-GCM 传输加密，具备前向保密性。" else "Mutually authenticated X25519 ephemeral key exchange with AES-256-GCM and forward secrecy."),
            "CPace255 6-Digit PAKE" to
                (if (isZh) "首次配对使用 6 位一次性验证码执行密码认证密钥交换，防止中间人攻击与暴力猜测。" else "First-time pairing uses password-authenticated key exchange with your Mac's 6-digit code."),
            "DatagramCipher (UDP 7703)" to
                (if (isZh) "UDP 视频与音频数据报使用独立 HKDF-SHA256 派生密钥与 64 包防重放滑动窗口保护。" else "UDP video & audio packets use separate HKDF-SHA256 keys with a 64-packet anti-replay window.")
        )
        items.forEachIndexed { idx, (t, d) ->
            if (idx > 0) SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(t, color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(3.dp))
                Text(d, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

@Composable
private fun ScreensLearnMorePage(isZh: Boolean) {
    val palette = LocalYoseiPalette.current
    SettingsGroup(
        header = if (isZh) "屏幕与窗口模式" else "Screens & Window Modes"
    ) {
        val items = listOf(
            (if (isZh) "仅此屏幕" else "Only This Screen") to
                (if (isZh) "由 Mac 处理程序坞和窗口的迁移。其他桌面上的窗口可能留在原处。回到普通桌面后，可用「将窗口移到这里」请求 Mac 移动窗口。" else "The Mac handles the Dock and windows. Windows on other Spaces may remain there. Return to a desktop to move a window here."),
            (if (isZh) "在 Mac 旁边" else "Beside Your Mac") to
                (if (isZh) "将 Android 平板作为 Mac 的一块独立 Retina 扩展副屏，可直接把窗口拖移到平板或使用「将窗口移到这里」。" else "Uses your Android tablet as a Retina sidecar display beside your Mac."),
            (if (isZh) "横竖屏自动重排" else "Automatic Rotation Reflow") to
                (if (isZh) "旋转平板或分屏调整窗口大小时， $APP_TITLE 会自动向 Mac 发送 canvas 尺寸更新，实时适配 Mac 虚拟显示器比例。" else "Rotating your tablet automatically sends a canvas update so macOS reflows cleanly.")
        )
        items.forEachIndexed { idx, (t, d) ->
            if (idx > 0) SettingsDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(t, color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(3.dp))
                Text(d, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

/**
 * Authentic borderless iOS 26 Toggle Switch (51×31dp capsule, pure white floating thumb with
 * soft knockout shadow, smooth spring travel, zero Material outline).
 */
@Composable
fun IosSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalYoseiPalette.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) {
            palette.accent
        } else {
            if (palette.isDark) Color(0xFF39393D) else Color(0xFFDCDCE0)
        },
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "iosSwitchTrack"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
        label = "iosSwitchThumb"
    )
    Box(
        modifier = modifier
            .width(51.dp)
            .height(31.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onCheckedChange(!checked) }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffset.roundToPx(), 0) }
                .size(27.dp)
                .iosSoftShadow(
                    isCircle = true,
                    elevation = 4.dp,
                    isDark = false,
                    alphaOverride = 0.16f
                )
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}

@Composable
internal fun SettingsToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = { onCheckedChange(!checked) }
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        IosSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
internal fun SettingsRowText(title: String, trailing: String) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (trailing.isNotEmpty()) {
            Text(trailing, color = palette.textSecondary, fontSize = 14.sp)
        }
    }
}

@Composable
internal fun SettingsNavRow(
    title: String,
    trailing: String,
    leadingIcon: ImageVector? = null,
    onClick: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(19.dp)
            )
            Spacer(Modifier.width(10.dp))
        }
        Text(title, color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
        if (trailing.isNotEmpty()) {
            Text(trailing, color = palette.textSecondary, fontSize = 14.sp)
            Spacer(Modifier.width(6.dp))
        }
        Icon(
            imageVector = YoseiIcons.ChevronRight,
            contentDescription = null,
            tint = palette.textSecondary,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun SettingsSliderRow(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit
) {
    val palette = LocalYoseiPalette.current
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, color = palette.textPrimary, fontSize = 15.sp)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = YoseiIcons.SpeedSlow,
                contentDescription = "Slow",
                tint = palette.textSecondary,
                modifier = Modifier.size(18.dp)
            )
            Slider(
                value = value,
                onValueChange = onValueChange,
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = palette.accent),
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = YoseiIcons.SpeedFast,
                contentDescription = "Fast",
                tint = palette.textSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun AutoUnlockSettingsPage(
    preferences: PadPreferences,
    unlockState: MacUnlockSessionState,
    connectedMacName: String,
    isSessionConnected: Boolean,
    isZh: Boolean,
    onPreferencesChange: (PadPreferences) -> Unit,
    onSetupMacUnlock: (password: String, enableAway: Boolean) -> Unit,
    onSetMacUnlockAway: (Boolean) -> Unit,
    onForgetMacUnlock: () -> Unit,
    onTriggerManualUnlock: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var enableAwayOnSetup by remember { mutableStateOf(true) }

    // Clear password field immediately once Mac accepts setup
    LaunchedEffect(unlockState.isConfigured) {
        if (unlockState.isConfigured) {
            password = ""
        }
    }

    SettingsGroup(
        header = if (isZh) "自动解锁行为" else "Auto-Unlock Behavior",
        footer = if (isZh) {
            "采用 Mac Yosei 原生 unlock/1 协议：Mac 端通过系统事件精准上报锁屏状态，密码经 Noise XX 加密传给 Mac 后加密存入 macOS Keychain；Pad 端不保存明文密码，仅在 Android Keystore 硬件安全区保存 ECDSA P-256 签名私钥与轮换分片密钥。"
        } else {
            "Uses Mac Yosei's native unlock/1 protocol: Mac reports lock state directly and seals your password in macOS Keychain. Pad never stores plaintext passwords—only a hardware-backed Android Keystore P-256 signing key and rotating split token."
        }
    ) {
        SettingsToggleRow(
            title = if (isZh) "检测到锁屏时自动解锁" else "Auto-Unlock When Lock Screen Detected",
            checked = preferences.autoUnlockOnLockScreen,
            onCheckedChange = { onPreferencesChange(preferences.copy(autoUnlockOnLockScreen = it)) }
        )
    }

    val macLabel = connectedMacName.ifBlank { if (isZh) "当前 Mac" else "Current Mac" }
    SettingsGroup(
        header = if (isZh) "当前连接设备（$macLabel）" else "Connected Mac ($macLabel)",
        footer = when {
            !isSessionConnected -> if (isZh) "请先在首页连接到目标 Mac，再在此页面完成一次自动解锁绑定。" else "Connect to your Mac first to configure auto-unlock for it."
            unlockState.isConfigured -> if (isZh) "每次自动解锁后，Mac 与 Pad 会自动轮换分片密钥；如果 Mac 端修改了系统密码，需重新绑定。" else "The split unlock token rotates automatically after every unlock. Re-configure if you change your Mac login password."
            unlockState.locked -> if (isZh) "首次绑定需在 Mac 处于已解锁状态时完成；请先手动解锁当前 Mac。" else "First-time setup requires your Mac to be unlocked; unlock it manually once first."
            else -> if (isZh) "首次绑定需输入一次 Mac 登录密码（建议在局域网直连时设置）。" else "Enter your Mac login password once on your local network to bind auto-unlock."
        }
    ) {
        if (!isSessionConnected) {
            SettingsRowText(
                title = if (isZh) "连接状态" else "Session Status",
                trailing = if (isZh) "未连接 Mac" else "Not Connected"
            )
        } else if (unlockState.isConfigured) {
            SettingsRowText(
                title = if (isZh) "绑定状态" else "Binding Status",
                trailing = if (isZh) "已启用 · 硬件密钥保护" else "Active · Hardware Key"
            )
            if (unlockState.account.isNotBlank()) {
                SettingsDivider()
                SettingsRowText(
                    title = if (isZh) "Mac 账户" else "Mac Account",
                    trailing = unlockState.account
                )
            }
            SettingsDivider()
            SettingsRowText(
                title = if (isZh) "当前锁屏状态" else "Lock State",
                trailing = if (unlockState.locked) {
                    if (isZh) "已锁屏" else "Locked"
                } else {
                    if (isZh) "已解锁" else "Unlocked"
                }
            )
            SettingsDivider()
            SettingsToggleRow(
                title = if (isZh) "允许通过 Tailscale 远程解锁" else "Allow Remote Unlock via Tailscale",
                checked = unlockState.awayAllowed,
                onCheckedChange = { onSetMacUnlockAway(it) }
            )
            if (unlockState.locked) {
                SettingsDivider()
                Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Button(
                        onClick = onTriggerManualUnlock,
                        enabled = unlockState.phase != MacUnlockPhase.UNLOCKING,
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (unlockState.phase == MacUnlockPhase.UNLOCKING) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                color = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(if (isZh) "正在解锁…" else "Unlocking…", fontWeight = FontWeight.SemiBold)
                        } else {
                            Text(if (isZh) "立即解锁 Mac" else "Unlock Mac Now", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
            SettingsDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onForgetMacUnlock)
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (isZh) "清除此 Mac 的自动解锁凭据" else "Remove Auto-Unlock for This Mac",
                    color = palette.danger,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (isZh) "输入 Mac 登录密码完成一次绑定" else "Enter Mac login password for one-time setup",
                    color = palette.textPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    singleLine = true,
                    placeholder = {
                        Text(
                            if (isZh) "Mac 登录密码" else "Mac login password",
                            color = palette.textSecondary.copy(alpha = 0.7f),
                            fontSize = 14.sp
                        )
                    },
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        Text(
                            text = if (showPassword) (if (isZh) "隐藏" else "Hide") else (if (isZh) "显示" else "Show"),
                            color = palette.accent,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clickable { showPassword = !showPassword }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isZh) "同时允许 Tailscale 远程解锁" else "Also allow Tailscale remote unlock",
                        color = palette.textPrimary,
                        fontSize = 14.sp,
                        modifier = Modifier.weight(1f)
                    )
                    IosSwitch(
                        checked = enableAwayOnSetup,
                        onCheckedChange = { enableAwayOnSetup = it }
                    )
                }
                Button(
                    onClick = {
                        val pwd = password
                        if (pwd.isNotEmpty()) {
                            onSetupMacUnlock(pwd, enableAwayOnSetup)
                        }
                    },
                    enabled = password.isNotEmpty() && !unlockState.locked && unlockState.phase != MacUnlockPhase.SETTING_UP,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (unlockState.phase == MacUnlockPhase.SETTING_UP) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            color = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (isZh) "正在验证并绑定…" else "Verifying & Binding…", fontWeight = FontWeight.SemiBold)
                    } else {
                        Text(if (isZh) "验证并启用自动解锁" else "Verify & Enable Auto-Unlock", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        val errCode = unlockState.lastError
        if (!errCode.isNullOrBlank()) {
            SettingsDivider()
            Text(
                text = YoseiWire.localizeUnlockRefusal(errCode, isZh),
                color = palette.danger,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }
}

private fun LockDelay.label(zh: Boolean) = when (this) {
    LockDelay.IMMEDIATELY -> if (zh) "立即" else "Immediately"
    LockDelay.NEVER -> if (zh) "永不" else "Never"
    else -> if (zh) "${seconds / 60} 分钟" else "${seconds / 60} min"
}

@Composable
private fun DisconnectLockSettings(
    state: MacDesktopState,
    name: String,
    zh: Boolean,
    apply: (MacDesktopState, DisconnectLockPolicy) -> Unit
) {
    val palette = LocalYoseiPalette.current
    val saved = state.policy
    if (saved == null) {
        SettingsGroup(header = null) {
            SettingsRowText(if (zh) "当前 Mac 未提供锁定设置" else "Lock settings unavailable", "")
        }
        return
    }
    var draft by remember(state.generation, saved, state.result) { mutableStateOf(saved) }
    val waiting = state.result == PolicyResult.WAITING
    val changed = draft != saved
    val status = when {
        changed && draft.isLessRestrictiveThan(saved) -> if (zh) "延迟或取消锁定后，旁人可能直接使用这台 Mac。"
            else "Delaying or disabling locking may let others use this Mac."
        changed -> if (zh) "确认后会将这两项设置保存到 Mac。" else "Confirm to save both settings on your Mac."
        waiting -> if (zh) "正在等待 Mac 确认，请留意 Mac 上的验证提示。" else "Waiting for the Mac. Check for an approval prompt."
        state.result == PolicyResult.CONFIRMED -> if (zh) "Mac 已确认" else "Confirmed by Mac"
        state.result == PolicyResult.DIFFERENT -> if (zh) "Mac 未接受更改，已保留它回传的设置。" else "The Mac returned different settings."
        state.result == PolicyResult.TIMEOUT -> if (zh) "未收到确认，仍显示上次上报的值。请在 Mac 上核实。" else "No reply. Check the last reported values on your Mac."
        state.result == PolicyResult.NOT_SENT -> if (zh) "发送失败，请检查连接。" else "Not sent. Check the connection."
        else -> if (zh) "断开后，Mac 会根据连接方式决定使用哪一项延时。" else "The Mac decides which delay applies when you disconnect."
    }
    SettingsGroup(header = name, footer = status) {
        LockDelayOptions(if (zh) "附近" else "Nearby", draft.near, zh, waiting) {
            draft = draft.copy(near = it)
        }
        SettingsDivider()
        LockDelayOptions(if (zh) "外出" else "Away", draft.away, zh, waiting) {
            draft = draft.copy(away = it)
        }
    }
    if (changed || waiting) {
        Button(
            onClick = { apply(state, draft) },
            enabled = changed && !waiting,
            colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (waiting) {
                CircularProgressIndicator(strokeWidth = 2.dp, color = Color.White, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
            }
            Text(if (waiting) {
                if (zh) "等待 Mac 确认…" else "Waiting for Mac…"
            } else {
                if (zh) "确认更改" else "Apply Changes"
            }, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun LockDelayOptions(
    title: String,
    value: LockDelay,
    zh: Boolean,
    waiting: Boolean,
    choose: (LockDelay) -> Unit
) {
    SettingsRowText(title, value.label(zh))
    if (waiting) return
    // Same segmented controls as refresh rate. Fall back to the sheet's radio
    // rows in split screen or with large system text.
    val palette = LocalYoseiPalette.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
        val minWidth = if (zh) 442.dp else 532.dp
        if (maxWidth >= minWidth * LocalDensity.current.fontScale) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LockDelay.entries.forEach { option ->
                    BronzeSegmentChip(
                        text = option.label(zh),
                        selected = option == value,
                        onClick = { choose(option) },
                        modifier = Modifier.weight(1f).semantics { selected = option == value }
                    )
                }
            }
        } else {
            Column {
                LockDelay.entries.forEach { option ->
                    Row(
                        Modifier.fillMaxWidth().semantics { selected = option == value }
                            .clickable { choose(option) }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(option.label(zh), color = palette.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f))
                        BronzeRadioCircle(selected = option == value)
                    }
                }
            }
        }
    }
}
