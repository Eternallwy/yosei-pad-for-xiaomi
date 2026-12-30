package app.yosei.pad.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.protocol.LiveResult
import app.yosei.pad.protocol.PictureRoute
import app.yosei.pad.protocol.RefreshRequest
import app.yosei.pad.protocol.SessionState
import kotlinx.coroutines.delay

@Composable
private fun LinkDiagram(route: PictureRoute, zh: Boolean) {
    val palette = LocalYoseiPalette.current
    @Composable
    fun node(name: String, middle: Boolean = false) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(Modifier.size(42.dp).background(palette.accent.copy(alpha = .1f), CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(if (middle) YoseiIcons.Globe else YoseiIcons.DisplayScreen, null,
                    modifier = Modifier.size(22.dp), tint = palette.accent)
            }
            Text(name, fontSize = 13.sp, color = palette.textPrimary, maxLines = 2,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        node(if (zh) "平板" else "Tablet")
        Box(Modifier.weight(1f).padding(bottom = 20.dp).height(2.dp).background(palette.accent.copy(.45f)))
        node(route.shortName(zh), middle = true)
        Box(Modifier.weight(1f).padding(bottom = 20.dp).height(2.dp).background(palette.accent.copy(.45f)))
        node("Mac")
    }
}

@Composable
internal fun ConnectionOverview(
    binding: PictureBinding, route: PictureRoute, zh: Boolean, path: () -> Unit
) {
    fun t(c: String, e: String) = if (zh) c else e
    val state by binding.connection.collectAsState()
    val live = state as? SessionState.Connected ?: return
    val rtt = live.rttMs
    val network = when (binding.network) {
        "cellular" -> t("蜂窝数据", "Cellular")
        "Wi-Fi" -> "Wi-Fi"
        else -> null
    }
    LinkDiagram(route, zh)
    SettingsGroup(null) {
        SettingsRowText(t("Mac 的屏幕", "Mac Screen"),
            if (binding.mac.framePresented) t("活跃", "Active") else t("正在等待", "Waiting"))
        SettingsDivider()
        SettingsRowText(t("已配对", "Paired"), binding.name.take(24))
        SettingsDivider()
        SettingsRowText(t("往返", "Round Trip"), if (rtt > 0) t("$rtt 毫秒", "$rtt ms") else "—")
        if (network != null && route != PictureRoute.USB) {
            SettingsDivider()
            SettingsRowText(t("网络", "Network"), network)
        }
    }
    SettingsGroup(null) {
        SettingsNavRow(t("查看连接线路", "View Connection Path"), "", onClick = path)
        if (binding.mac.supportsRefresh && binding.checks != null) {
            SettingsDivider()
            RefreshSession(binding, zh)
        }
    }
}

@Composable
private fun RefreshSession(binding: PictureBinding, zh: Boolean) {
    val palette = LocalYoseiPalette.current
    val checks = binding.checks ?: return
    val gen = binding.mac.generation
    val pending = LocalDesktops.current?.waiting != null || !binding.mac.framePresented
    var result by remember(gen, binding.key) { mutableStateOf<RefreshRequest?>(null) }
    LaunchedEffect(result) {
        if (result != null) {
            delay(if (result == RefreshRequest.QUEUED) 3_000 else 1_600)
            result = null
        }
    }
    val label = when (result) {
        RefreshRequest.QUEUED -> if (zh) "已提交刷新请求" else "Refresh Requested"
        RefreshRequest.BUSY -> if (zh) "请稍后再试" else "Try Again Shortly"
        RefreshRequest.UNAVAILABLE, RefreshRequest.UNSUPPORTED -> if (zh) "无法提交刷新请求" else "Refresh Unavailable"
        null -> if (zh) "刷新会话" else "Refresh Session"
    }
    Row(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
        .clickable(enabled = result == null && !pending, role = Role.Button) {
            if (result == null) result = checks.refresh(gen, binding.key)
        }.padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        val color = if (pending) palette.textSecondary else palette.accent
        Icon(Icons.Rounded.Refresh, null, tint = color, modifier = Modifier.size(19.dp))
        AnimatedContent(label, label = "Refresh result") { Text(it, color = color, fontSize = 15.sp) }
    }
}

@Composable
internal fun ConnectionPath(binding: PictureBinding, route: PictureRoute, zh: Boolean) {
    fun t(c: String, e: String) = if (zh) c else e
    LinkDiagram(route, zh)
    val note = when (route) {
        PictureRoute.VPN_WIFI, PictureRoute.VPN_CELL ->
            t("系统 VPN 管理这条线路，无法判断它使用直连还是中继。",
                "The system VPN manages this path. Direct or relayed status is unavailable.")
        PictureRoute.TAIL_RELAY ->
            t("Tailscale 正在中继此连接，同时寻找通往 Mac 的直接路径。",
                "Tailscale is relaying this connection while it looks for a direct path.")
        else -> null
    }
    SettingsGroup(binding.name, note) {
        SettingsRowText(t("线路", "Route"), route.title(zh))
        SettingsDivider()
        SettingsRowText(t("传输", "Transport"), binding.path?.name ?: "—")
    }
}

@Composable
internal fun LiveConnectionCheck(binding: PictureBinding, zh: Boolean) {
    fun t(c: String, e: String) = if (zh) c else e
    val palette = LocalYoseiPalette.current
    val active = LocalMenuActive.current
    val gen = binding.mac.generation
    var attempt by remember(gen) { mutableIntStateOf(0) }
    var result by remember(gen, binding.key, binding.route, attempt) { mutableStateOf<LiveResult?>(null) }
    if (active) LaunchedEffect(gen, binding.key, binding.route, attempt) {
        result = binding.checks?.check(gen, binding.key) ?: LiveResult.Unavailable
    }
    SettingsGroup(binding.name) {
        Column(Modifier.fillMaxWidth().animateContentSize().padding(20.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val response = result
            if (response == null) CircularProgressIndicator(Modifier.size(30.dp), color = palette.accent)
            val title = when (response) {
                null -> t("正在检查连接…", "Checking Connection…")
                is LiveResult.Reply -> t("已连通 Mac", "Mac Reachable")
                LiveResult.Busy -> t("请稍后再试", "Try Again Shortly")
                LiveResult.Timeout -> t("等待 Mac 回复超时", "Mac Response Timed Out")
                LiveResult.Unavailable -> t("连接不可用", "Connection Unavailable")
            }
            Text(title, color = palette.textPrimary, fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            if (response is LiveResult.Reply) {
                val value = response.millis.takeIf { it > 0 }?.toString() ?: "< 1"
                Text(t("往返 $value 毫秒", "Round trip $value ms"), fontSize = 15.sp,
                    color = palette.textSecondary)
            }
        }
        if (result != null) {
            SettingsDivider()
            PictureButton(t("重新检查", "Check Again")) {
                if (result != null) {
                    result = null
                    attempt++
                }
            }
        }
    }
}
