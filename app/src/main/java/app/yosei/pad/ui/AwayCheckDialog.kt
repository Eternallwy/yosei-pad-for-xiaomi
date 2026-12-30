package app.yosei.pad.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.protocol.AwayResult
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun AwayCheckDialog(mac: PairedMac, zh: Boolean, dismiss: () -> Unit) {
    val actions = LocalPrivateVpn.current
    val palette = LocalYoseiPalette.current
    fun t(c: String, e: String) = if (zh) c else e
    var attempt by remember(mac.keyBase64) { mutableIntStateOf(0) }
    var result by remember(mac.keyBase64, attempt) { mutableStateOf<AwayResult?>(null) }
    var checked by remember(mac.keyBase64, attempt) { mutableStateOf("") }
    val canCheck = actions?.canConnect == true && actions.testAway != null
    // A result is local to this presentation. Recomposition, RTT and peer list updates never retry.
    LaunchedEffect(mac.keyBase64, attempt, canCheck) {
        val outcome = if (canCheck) actions.testAway.invoke(mac.keyBase64) else null
        if (outcome != null && outcome != AwayResult.STOPPED && outcome != AwayResult.NO_ROUTE &&
            outcome != AwayResult.VPN_REQUIRED) {
            checked = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        }
        result = outcome ?: AwayResult.STOPPED
    }
    Dialog(onDismissRequest = dismiss) {
        Surface(
            shape = RoundedCornerShape(32.dp), color = palette.surfaceElevated,
            border = BorderStroke(1.dp, palette.borderSubtle), modifier = Modifier.width(440.dp)
        ) {
            Column(Modifier.fillMaxWidth().heightIn(max = 580.dp).verticalScroll(rememberScrollState())
                .padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                IconButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) {
                    Icon(Icons.Rounded.Close, t("关闭", "Close"), tint = palette.textSecondary)
                }
                Spacer(Modifier.height(30.dp))
                AnimatedContent(result, label = "Away check status",
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { status ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(64.dp), contentAlignment = Alignment.Center) {
                            when (status) {
                                null -> CircularProgressIndicator(Modifier.size(40.dp), color = palette.accent)
                                AwayResult.REACHABLE -> Surface(shape = CircleShape, color = palette.success.copy(.12f)) {
                                    Icon(Icons.Rounded.Check, null, tint = palette.success, modifier = Modifier.size(60.dp).padding(12.dp))
                                }
                                else -> Icon(YoseiIcons.Globe, null, tint = palette.textSecondary, modifier = Modifier.size(48.dp))
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        val title = when (status) {
                            null -> t("正在检查连接…", "Checking Connection…")
                            AwayResult.REACHABLE -> t("已连通 Mac", "Mac Reachable")
                            AwayResult.STOPPED -> t("已停止检查", "Check Stopped")
                            AwayResult.NO_ROUTE -> t("尚未设置外出连接", "Away Access Not Set Up")
                            AwayResult.VPN_REQUIRED -> t("请连接 VPN", "Connect to VPN")
                            AwayResult.DIFFERENT_MAC -> t("这不是已配对的 Mac", "Different Mac")
                            AwayResult.FAILED -> t("无法连通 Mac", "Mac Unreachable")
                        }
                        val message = when (status) {
                            null -> mac.name
                            AwayResult.REACHABLE -> t("连接端口有响应。开始会话，检查能否看到 Mac 屏幕并滚动页面。",
                                "The connection port responded. Start a session and check that you can see the Mac screen and scroll.")
                            AwayResult.NO_ROUTE -> t("请在「Mac 设置」中保存专用 VPN 地址，或设置内置 Tailscale。",
                                "Save a private VPN address in Mac Settings or set up built-in Tailscale.")
                            AwayResult.VPN_REQUIRED -> t("请先连接独立 Tailscale 或系统 VPN，再重新检查。",
                                "Connect standalone Tailscale or your system VPN, then try again.")
                            AwayResult.DIFFERENT_MAC -> t("请检查这台 Mac 的外出地址。", "Check this Mac’s away address.")
                            AwayResult.STOPPED -> t("请在没有会话时重新检查。", "Try again when no session is active.")
                            AwayResult.FAILED -> t("请确认 Mac 已唤醒、Yosei 正在运行且外出连接可用。",
                                "Check that the Mac is awake, Yosei is running, and away access is available.")
                        }
                        Text(title, color = palette.textPrimary, fontSize = 26.sp, fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center, lineHeight = 32.sp)
                        Spacer(Modifier.height(12.dp))
                        Text(message, color = palette.textSecondary, fontSize = 15.sp, lineHeight = 21.sp,
                            textAlign = TextAlign.Center)
                    }
                }
                Box(Modifier.heightIn(min = 46.dp).animateContentSize(), contentAlignment = Alignment.Center) {
                    if (checked.isNotEmpty()) Text(t("上次检查时间为 $checked", "Last checked at $checked"),
                        color = palette.textSecondary, fontSize = 12.sp)
                }
                Spacer(Modifier.height(32.dp))
                Button(onClick = dismiss, shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.accentOnFill),
                    modifier = Modifier.widthIn(max = 340.dp).fillMaxWidth().heightIn(min = 50.dp)) {
                    Text(t("完成", "Done"), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                TextButton(onClick = { if (result != null) { result = null; attempt++ } },
                    enabled = canCheck && result != null,
                    colors = ButtonDefaults.textButtonColors(contentColor = palette.accent)) {
                    Text(t("测试外出连接", "Test Away Connection"))
                }
            }
        }
    }
}
