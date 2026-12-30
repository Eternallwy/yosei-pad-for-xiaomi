package app.yosei.pad.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.protocol.PictureMode
import app.yosei.pad.protocol.PictureRoute

@Composable
internal fun MacPreferencesPage(
    mac: PairedMac, preferences: PadPreferences, grid: DesktopGrid, backdrop: LiveBackdropSnapshot?,
    update: (PadPreferences) -> Unit, onBack: () -> Unit, onDone: () -> Unit
) {
    val zh = preferences.language == AppLanguage.ZH
    fun t(c: String, e: String) = if (zh) c else e
    val key = mac.keyBase64
    val book = preferences.pictureBook
    val custom = PictureRoute.entries.count { book.read(key, it, preferences.qualityMode).mode != PictureMode.AUTO }
    var picture by remember(key) { mutableStateOf(false) }
    var vpn by remember(key) { mutableStateOf(false) }
    if (vpn) PrivateVpnDialog(mac, zh, onDismiss = { vpn = false })
    val scroll = rememberScrollState()
    BackHandler(enabled = !picture && LocalMenuActive.current, onBack = onBack)
    MenuPages(picture, { if (it) 1 else 0 }) { showingPicture ->
        if (showingPicture) {
            PicturePages(key, mac.name, preferences, backdrop, { picture = false }, onDone)
            return@MenuPages
        }
        Column(Modifier.fillMaxSize()) {
            SettingsDetailHeader(mac.name, zh, backdrop, onBack, onDone)
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(18.dp, 6.dp, 18.dp, 28.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)) {
                if (preferences.showMacPreview) MacCover(key, zh)
                SettingsGroup(null) {
                    SettingsNavRow(t("画质", "Picture Quality"), if (custom == 0) t("自动", "Automatic")
                        else t("$custom 个自定", "$custom custom")) { picture = true }
                }
                DesktopSizeSettings(key, preferences, grid, update)
                SettingsGroup(t("连接地址", "Connection addresses"),
                    t("使用独立 Tailscale 时，先在系统中连接 VPN。画质按「专用 VPN」保存。内置 Tailscale 单独保存直连和中继设置。",
                        "Connect a standalone Tailscale VPN first. It uses Private VPN settings. Built-in Tailscale has separate direct and relay profiles.")) {
                    AddressLine(t("已保存的地址", "Saved address"), mac.host, mac.port)
                    val tail = mac.preferredTailscaleAddress
                    if (tail.isNotBlank() && tail != mac.host) {
                        SettingsDivider()
                        AddressLine("Tailscale", tail, mac.port)
                    }
                    SettingsDivider()
                    SettingsNavRow(t("专用 VPN", "Private VPN"),
                        if (mac.privateVpn == null) t("未设置", "Not Set") else t("已保存", "Saved")) { vpn = true }
                }
            }
        }
    }
}

@Composable
private fun AddressLine(label: String, host: String, port: Int) {
    val palette = LocalYoseiPalette.current
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp)) {
        Text(label, color = palette.textSecondary, fontSize = 12.sp)
        val address = if (':' in host && !host.startsWith("[")) "[$host]" else host
        Text("$address:$port", color = palette.textPrimary, fontSize = 15.sp)
    }
}

@Composable
internal fun DesktopSizeSettings(
    host: String?, preferences: PadPreferences, grid: DesktopGrid, update: (PadPreferences) -> Unit
) {
    val zh = preferences.language == AppLanguage.ZH
    fun t(c: String, e: String) = if (zh) c else e
    val palette = LocalYoseiPalette.current
    val sizes = preferences.desktopSizes
    val controls = LocalDesktops.current
    val editable = controls?.enabled(host, sizes) ?: true
    val saved = if (host == null) sizes.general else sizes.read(host)
    val selected = grid.resolve(saved)
    val inherited = host != null && host !in sizes.hosts
    val live = host != null && host == controls?.activeKey
    val pending = controls?.waiting?.takeIf { it.edit.key == host }
    fun choose(step: DesktopStep?) {
        if (!editable) return
        if (controls != null) controls.choose(DesktopEdit(host, step))
        else update(preferences.copy(desktopSizes = sizes.choose(host, step)))
    }
    val note = when {
        host == null -> t("通用大小适用于未单独设置的 Mac。改变桌面大小会重新排列窗口。视频清晰度可在「画质」中调整。",
            "Applies to Macs without an override. Resizing rearranges windows. Adjust stream resolution in Picture Quality.")
        inherited -> t("当前跟随通用设置。选取任一尺寸即可单独为这台 Mac 保存。", "Using the general setting. Select a size to pin it to this Mac.")
        else -> t("只为这台 Mac 保存，旋转平板时会重新计算宽高。", "Saved for this Mac. The dimensions follow the tablet’s orientation.")
    }
    SettingsGroup(t("显示大小", "Display Size"), note) {
        if (host != null) {
            Row(Modifier.fillMaxWidth().clickable(enabled = editable && !inherited) { choose(null) }
                .padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(t("跟随通用设置", "Use General Setting"), color = if (inherited) palette.textPrimary else palette.accent,
                    fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text(grid.resolve(sizes.general).sizeText, color = palette.textSecondary, fontSize = 13.sp)
                if (inherited) Icon(Icons.Rounded.Check, t("已选", "Selected"), tint = palette.accent,
                    modifier = Modifier.padding(start = 6.dp).size(18.dp))
            }
            SettingsDivider()
        }
        AnimatedContent(sizes.showAll, label = "Desktop resolution list") { expanded ->
            Column(Modifier.fillMaxWidth().menuInput(expanded == sizes.showAll)) {
                if (!expanded) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (option in grid.quick) {
                            val caption = when (option.step) {
                                DesktopStep.LARGE -> t("较大文字", "Larger Text")
                                DesktopStep.DEFAULT -> t("默认", "Default")
                                DesktopStep.SPACE -> t("更多空间", "More Space")
                                else -> ""
                            }
                            val active = option == selected
                            DisplaySizeThumb(caption, DesktopStep.quick.indexOf(option.step), editable, active,
                                { choose(option.step) }, Modifier.weight(1f).semantics(mergeDescendants = true) {
                                    contentDescription = "$caption ${option.sizeText}".trim()
                                    this.selected = active
                                })
                        }
                    }
                } else {
                    for (option in grid.all) {
                        val allowed = option in grid.available
                        val active = option == selected
                        val hint = when {
                            !allowed -> t("仅限 60 Hz", "60 Hz only")
                            option.step == DesktopStep.DEFAULT -> t("默认", "Default")
                            option.step == DesktopStep.LARGE -> t("较大文字", "Larger Text")
                            option.step == DesktopStep.SPACE -> t("更多空间", "More Space")
                            else -> ""
                        }
                        Row(Modifier.fillMaxWidth().selectable(active, editable && allowed, Role.RadioButton) { choose(option.step) }
                            .padding(horizontal = 16.dp).heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(option.sizeText, color = if (allowed) palette.textPrimary else palette.textSecondary, fontSize = 15.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, modifier = Modifier.weight(1f))
                            Text(hint, color = palette.textSecondary, fontSize = 13.sp)
                            Spacer(Modifier.width(8.dp))
                            if (active) Icon(Icons.Rounded.Check, t("已选", "Selected"), tint = palette.accent, modifier = Modifier.size(18.dp))
                            else Spacer(Modifier.width(18.dp))
                        }
                        SettingsDivider()
                    }
                }
            }
        }
        val actual = controls?.actual?.takeIf { live }
        val text = when {
            pending != null -> t("等待 Mac 确认", "Waiting for Mac") + "  ${pending.target.width} × ${pending.target.height}"
            actual != null && actual != selected.points ->
                t("Mac 当前", "Mac now") + "  ${actual.width} × ${actual.height}  ·  " + t("已存", "Saved") + "  ${selected.sizeText}"
            else -> {
                val label = if (!sizes.showAll && selected !in grid.quick) t("自定", "Custom") else t("看起来像", "Looks like")
                "$label  ${selected.sizeText}  ·  " + t("目标", "Target") + " ${grid.hz} Hz"
            }
        }
        Text(text, color = if (pending != null) palette.accent else palette.textSecondary, fontSize = 13.sp,
            textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 12.dp))
        if (saved != selected.step) {
            Text(t("所存档位超出当前窗口或刷新率范围，暂用最接近的可用尺寸。",
                "Using the closest size for this window and refresh rate. The saved choice is unchanged."),
                color = palette.textSecondary, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 10.dp))
        }
        SettingsDivider()
        SettingsToggleRow(t("显示所有分辨率", "Show All Resolutions"), sizes.showAll) {
            update(preferences.copy(desktopSizes = sizes.copy(showAll = it)))
        }
        if (host == null) {
            SettingsDivider()
            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (hz in listOf(60, 120)) BronzeSegmentChip(text = "$hz Hz", selected = grid.hz == hz,
                    onClick = { update(preferences.copy(refreshHz = hz)) }, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun SessionDesktopStepper(zh: Boolean) {
    val controls = LocalDesktops.current ?: return
    val palette = LocalYoseiPalette.current
    val actual = controls.actual
    val pending = controls.waiting
    Text(if (zh) "显示大小" else "Display Size", color = palette.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        @Composable
        fun button(larger: Boolean) {
            val next = actual?.let { controls.grid.adjacent(it, larger) }
            val enabled = controls.ready && controls.activeKey.isNotBlank() && pending == null && next != null
            val label = if (larger) (if (zh) "增加文字大小" else "Increase Text Size")
                else (if (zh) "缩小文字大小" else "Decrease Text Size")
            Box(Modifier.size(52.dp).clip(CircleShape).background(palette.textPrimary.copy(alpha = .07f))
                .semantics { contentDescription = label }.clickable(enabled, role = Role.Button) {
                    if (next != null) controls.choose(DesktopEdit(controls.activeKey, next.step))
                }, contentAlignment = Alignment.Center) {
                Text("A", color = palette.textPrimary.copy(alpha = if (enabled) .92f else .3f),
                    fontSize = if (larger) 25.sp else 16.sp, fontWeight = FontWeight.Medium)
            }
        }
        button(true)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Crossfade(actual, label = "Confirmed desktop size") { size ->
                Text(if (size != null) "${size.width} × ${size.height}" else "—", color = palette.textPrimary,
                    fontSize = 16.sp, fontWeight = FontWeight.Medium)
            }
            if (pending != null) CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterEnd)
                .padding(end = 8.dp).size(14.dp), color = palette.accent, strokeWidth = 1.5.dp)
        }
        button(false)
    }
}
