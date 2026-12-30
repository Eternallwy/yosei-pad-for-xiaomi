package app.yosei.pad.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.input.TouchInputController
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.AgentSessionState
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.MacAppItem
import app.yosei.pad.protocol.QualityMode
import app.yosei.pad.protocol.MacDesktopFeatures
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.SystemEdgeState
import kotlinx.coroutines.flow.StateFlow

/**
 * "用作键盘" Mode (`SessionMode.KEYS_ONLY`, §2.3 & §5.2):
 * Turns the Android Pad into a full-size wireless Mac Keyboard & Multi-Touch Glass Trackpad
 * controlling the Mac's own display directly.
 */
@Composable
fun KeysOnlyScreen(
    connected: SessionState.Connected,
    desktopFeatures: MacDesktopFeatures,
    udpActive: Boolean,
    preferences: PadPreferences,
    macApps: List<MacAppItem>,
    edgeState: SystemEdgeState,
    agentState: AgentSessionState,
    audioDestination: AudioDestination,
    micActive: Boolean,
    micLevelFlow: StateFlow<Float>,
    stickyMods: Long,
    touchController: TouchInputController,
    onToggleStickyMod: (Long) -> Unit,
    onSendKeyTap: (macVk: Int, mods: Long) -> Unit,
    onSendText: (String) -> Unit,
    onSendMedia: (String) -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onToggleEdge: (String) -> Unit,
    onSetTouchMode: (TouchMode) -> Unit,
    onSetQualityMode: (QualityMode) -> Unit,
    onSetBesideMode: (Boolean) -> Unit,
    onBringWindowsHere: () -> Unit,
    onSetAudioDestination: (AudioDestination) -> Unit,
    onSetGameOverlayMode: (GameSessionOverlayMode) -> Unit,
    onToggleMic: () -> Unit,
    onAnswerAgentAsk: (allow: Boolean, alwaysAllow: Boolean) -> Unit,
    onInAppTextFocusChanged: (Boolean) -> Unit = {},
    onDisconnect: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    val isZh = preferences.language == AppLanguage.ZH
    var showSessionPanel by remember { mutableStateOf(false) }
    val frontBundleId = remember(macApps) { macApps.firstOrNull { it.isFront }?.bundleId }

    Box(modifier = Modifier.fillMaxSize()) {
        YoseiAmbientBackdrop()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = palette.cardSurface,
                border = BorderStroke(1.dp, palette.borderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(if (udpActive) palette.success else palette.accent)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${connected.macName} · ${if (isZh) "用作键盘" else "Keyboard & Trackpad"}",
                            color = palette.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        Text(
                            text = "${if (udpActive) "UDP 7703" else "TCP"} · ${connected.rttMs} ms",
                            color = palette.textSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    KeysQuickChip(if (isZh) "调度中心" else "Mission") { onSendMedia("missionControl") }
                    KeysQuickChip("Vol-") { onSendMedia("volumeDown") }
                    KeysQuickChip("Vol+") { onSendMedia("volumeUp") }
                    KeysQuickChip(if (micActive) (if (isZh) "麦克风开" else "Mic ON") else (if (isZh) "麦克风" else "Mic"), micActive, onToggleMic)

                    Surface(
                        shape = CircleShape,
                        color = palette.accentSoft,
                        modifier = Modifier.clickable { showSessionPanel = true }
                    ) {
                        Icon(
                            imageVector = YoseiIcons.MoreHoriz,
                            contentDescription = if (isZh) "会话面板" else "Session Panel",
                            tint = palette.accent,
                            modifier = Modifier.padding(8.dp).size(18.dp)
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = palette.danger.copy(alpha = 0.14f),
                        modifier = Modifier.clickable(onClick = onDisconnect)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Disconnect",
                            tint = palette.danger,
                            modifier = Modifier.padding(8.dp).size(18.dp)
                        )
                    }
                }
            }

            LaptopSplitDeck(
                frontAppBundleId = frontBundleId,
                stickyMods = stickyMods,
                touchController = touchController,
                onToggleStickyMod = onToggleStickyMod,
                onSendKeyTap = onSendKeyTap,
                onSendText = onSendText,
                onInAppTextFocusChanged = onInAppTextFocusChanged,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(22.dp))
            )
        }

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
                    .padding(top = 74.dp)
            )
        }

        if (showSessionPanel) {
            val micLevel by micLevelFlow.collectAsState()
            SessionPanelSheet(
                connected = connected,
                desktopFeatures = desktopFeatures,
                preferences = preferences,
                edgeState = edgeState,
                audioDestination = audioDestination,
                micActive = micActive,
                micLevel = micLevel,
                onDismiss = { showSessionPanel = false },
                onToggleMic = onToggleMic,
                onSwitchToKeysOnly = {},
                onOpenSettings = { onOpenSettings(SettingsPage.MAIN) },
                onOpenGesturesGuide = { onOpenSettings(SettingsPage.GESTURES) },
                onDisconnect = onDisconnect,
                onToggleEdge = onToggleEdge,
                onSetTouchMode = onSetTouchMode,
                onSetQualityMode = onSetQualityMode,
                onSetBesideMode = onSetBesideMode,
                onBringWindowsHere = onBringWindowsHere,
                onSetAudioDestination = onSetAudioDestination,
                onSetGameOverlayMode = onSetGameOverlayMode
            )
        }
    }
}

@Composable
private fun KeysQuickChip(
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    val palette = LocalYoseiPalette.current
    Surface(
        shape = CircleShape,
        color = if (highlighted) palette.accent else palette.bgBase,
        border = BorderStroke(1.dp, if (highlighted) palette.accent else palette.borderSubtle),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = label,
            color = if (highlighted) palette.accentOnFill else palette.textPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
        )
    }
}
