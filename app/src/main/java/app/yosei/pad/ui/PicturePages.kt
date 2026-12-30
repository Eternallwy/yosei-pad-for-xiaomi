package app.yosei.pad.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.yosei.pad.protocol.PictureColor
import app.yosei.pad.protocol.PictureMode
import app.yosei.pad.protocol.PictureProfile
import app.yosei.pad.protocol.PictureRoute
import app.yosei.pad.protocol.RasterPolicy
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role

private enum class PicturePage(val zh: String, val en: String) {
    BITRATE("比特率", "Bit Rate"), FPS("帧速率", "Frame Rate"),
    RASTER("分辨率", "Resolution"), COLOR("颜色", "Color"),
    PATH("查看连接线路", "Connection Path"),
    CHECK("检查连接", "Check Connection"), HELP("画质的工作方式", "How Picture Quality Works"),
    RESET("全部还原为自动", "Reset All to Automatic");

    fun title(isZh: Boolean) = if (isZh) zh else en
}

internal fun PictureProfile.summary(zh: Boolean) = when (mode) {
    PictureMode.AUTO -> if (zh) "自动" else "Automatic"
    PictureMode.LOW -> if (zh) "低数据" else "Low Data"
    PictureMode.MANUAL -> if (zh) "$mbps Mbit/s，$fps fps" else "$mbps Mbit/s, $fps fps"
}

internal fun RasterPolicy.title(zh: Boolean) = when (this) {
    RasterPolicy.FULL -> if (zh) "完整" else "Full"
    RasterPolicy.MOVING -> if (zh) "移动时一半" else "Half When Moving"
    RasterPolicy.HALF -> if (zh) "一半" else "Half"
}

private fun PictureColor.title(zh: Boolean) = when (this) {
    PictureColor.STANDARD -> if (zh) "标准" else "Standard"
    PictureColor.MAIN10 -> if (zh) "10 位" else "10-bit"
}

internal fun PictureRoute.title(zh: Boolean) = when (this) {
    PictureRoute.LAN -> if (zh) "本地网络" else "Local Network"
    PictureRoute.USB -> if (zh) "USB 线缆" else "USB Cable"
    PictureRoute.TAIL_WIFI -> if (zh) "通过 Wi-Fi 的 Tailscale" else "Tailscale over Wi-Fi"
    PictureRoute.TAIL_CELL -> if (zh) "通过蜂窝数据的 Tailscale" else "Tailscale over Cellular"
    PictureRoute.TAIL_RELAY -> if (zh) "Tailscale 中继" else "Tailscale Relay"
    PictureRoute.VPN_WIFI -> if (zh) "通过 Wi-Fi 的专用 VPN" else "Private VPN over Wi-Fi"
    PictureRoute.VPN_CELL -> if (zh) "通过蜂窝数据的专用 VPN" else "Private VPN over Cellular"
    PictureRoute.IP_WIFI -> if (zh) "通过 Wi-Fi 直连 IP" else "Direct IP over Wi-Fi"
    PictureRoute.IP_CELL -> if (zh) "通过蜂窝数据直连 IP" else "Direct IP over Cellular"
    PictureRoute.OTHER -> if (zh) "其他连接" else "Other Connections"
}

internal fun PictureRoute.shortName(zh: Boolean): String = when (this) {
    PictureRoute.TAIL_WIFI, PictureRoute.TAIL_CELL -> "Tailscale"
    PictureRoute.VPN_WIFI, PictureRoute.VPN_CELL -> if (zh) "专用 VPN" else "Private VPN"
    PictureRoute.IP_WIFI, PictureRoute.IP_CELL -> if (zh) "直连 IP" else "Direct IP"
    else -> title(zh)
}

private data class PicturePlace(val route: PictureRoute?, val sub: PicturePage?) {
    val depth: Int get() = (if (route != null) 1 else 0) + (if (sub != null) 1 else 0)
}

/** Hosted by the existing Settings or Session glass sheet. No nested dialogs or input layers. */
@Composable
internal fun PicturePages(
    key: String,
    name: String,
    preferences: PadPreferences,
    backdrop: LiveBackdropSnapshot?,
    onBack: () -> Unit,
    onDone: () -> Unit,
    inSession: Boolean = false
) {
    val binding = LocalPictures.current ?: return
    val zh = preferences.language == AppLanguage.ZH
    fun t(c: String, e: String) = if (zh) c else e
    val book = preferences.pictureBook
    val legacy = preferences.qualityMode
    val current = binding.route.takeIf { key == binding.key }
    var chosen by remember(key) { mutableStateOf<PictureRoute?>(null) }
    val selectedRoute = if (inSession) current else chosen
    var subpage by remember(key, selectedRoute) { mutableStateOf<PicturePage?>(null) }
    val place = PicturePlace(selectedRoute, subpage)
    val saved = rememberSaveableStateHolder()
    fun back() {
        when {
            subpage != null -> subpage = null
            !inSession && chosen != null -> chosen = null
            else -> onBack()
        }
    }
    BackHandler(enabled = LocalMenuActive.current) { back() }
    MenuPages(place, { it.depth }) { screen ->
        val route = screen.route
        val sub = screen.sub
        val title = sub?.title(zh) ?: when {
            inSession -> t("连接", "Connection")
            route != null -> route.title(zh)
            else -> t("画质", "Picture Quality")
        }
        saved.SaveableStateProvider("${screen.route}:${screen.sub}") {
            Column(Modifier.fillMaxSize()) {
                SettingsDetailHeader(title, zh, backdrop, { back() }, onDone,
                    if (inSession && sub == null) t("会话", "Session") else null)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                    .padding(start = 18.dp, end = 18.dp, top = 6.dp, bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    if (sub == PicturePage.RESET) {
                        SettingsGroup(name, t("这会将这台 Mac 的所有连接还原为自动，并清除自定画质。",
                            "This clears all manual limits for this Mac, including paused limits.")) {
                            PictureButton(sub.title(zh)) {
                                binding.update(book.reset(key, legacy))
                                subpage = null
                            }
                            SettingsDivider()
                            PictureButton(t("取消", "Cancel")) { subpage = null }
                        }
                    } else if (route == null && !inSession) {
                        SettingsGroup(t("按连接", "By Connection")) {
                            // iPhone lists nine named routes. Keep Android's fallback accessible when in use.
                            val routes = PictureRoute.entries.filter { kind ->
                                kind != PictureRoute.OTHER || current == kind ||
                                    book.hosts[key]?.get(kind)?.mode?.let { it != PictureMode.AUTO } == true
                            }
                            routes.forEachIndexed { i, kind ->
                                if (i > 0) SettingsDivider()
                                PictureRouteRow(kind.title(zh), book.read(key, kind, legacy).summary(zh), current == kind, zh) {
                                    chosen = kind
                                }
                            }
                        }
                        SettingsGroup(null) {
                            PictureButton(PicturePage.RESET.title(zh)) { subpage = PicturePage.RESET }
                        }
                    } else if (route == null) {
                        SettingsGroup(null) { SettingsRowText(t("正在识别连接…", "Checking connection…"), "") }
                    } else {
                        val value = book.read(key, route, legacy)
                        val isLive = route == current
                        val tenBit = route.localColor && binding.support.main10
                        fun edit(v: PictureProfile) {
                            if (screen == place && (!inSession || isLive)) {
                                if (value != v) binding.update(book.put(key, route, v))
                                subpage = null
                            }
                        }
                        when (sub) {
                            PicturePage.BITRATE -> Choices(PictureProfile.BITRATES, value.mbps, { "$it Mbit/s" }) {
                                edit(value.copy(mbps = it))
                            }
                            PicturePage.FPS -> Choices(PictureProfile.RATES, value.fps, { "$it fps" },
                                t("仅限制视频帧速率。虚拟显示器的刷新率保持不变。", "Limits video only. The virtual display keeps its refresh rate.")) {
                                edit(value.copy(fps = it))
                            }
                            PicturePage.RASTER -> Choices(RasterPolicy.entries, value.raster, { it.title(zh) },
                                t("仅调整视频清晰度，桌面上的文字和窗口大小保持不变。", "Changes the video resolution without resizing the desktop.")) {
                                edit(value.copy(raster = it))
                            }
                            PicturePage.COLOR -> Choices(PictureColor.entries.filter { it == PictureColor.STANDARD || tenBit },
                                value.color, { it.title(zh) }) { edit(value.copy(color = it)) }
                            PicturePage.PATH -> if (isLive) ConnectionPath(binding, route, zh) else
                                SettingsRowText(t("当前连接已改变", "Connection changed"), "")
                            PicturePage.CHECK -> if (isLive) LiveConnectionCheck(binding, zh) else
                                SettingsRowText(t("当前连接已改变", "Connection changed"), "")
                            PicturePage.HELP -> PictureHelp(zh)
                            PicturePage.RESET -> Unit
                            null -> {
                                if (isLive && inSession) {
                                    ConnectionOverview(binding, route, zh) { subpage = PicturePage.PATH }
                                }
                                val note = when {
                                    isLive && binding.mac.supportsPicture == false ->
                                        t("这台 Mac 支持自动和低数据模式。", "This Mac supports Automatic and Low Data.")
                                    value.mode == PictureMode.MANUAL ->
                                        t("已保存${route.title(zh)}的限制。连接变慢时，Yosei 可降低用量。",
                                            "Limits saved for ${route.title(zh)}. Yosei can use less on a slower connection.")
                                    else -> null
                                }
                                SettingsGroup(if (inSession) t("画面", "Picture") else null, note) {
                                    if (isLive && inSession && binding.checks != null) {
                                        SettingsNavRow(PicturePage.CHECK.title(zh), "") { subpage = PicturePage.CHECK }
                                        SettingsDivider()
                                    }
                                    SettingsToggleRow(t("自动", "Automatic"), value.mode != PictureMode.MANUAL) {
                                        edit(value.copy(mode = if (it) PictureMode.AUTO else PictureMode.MANUAL))
                                    }
                                    AnimatedVisibility(value.mode == PictureMode.MANUAL) {
                                        Column(Modifier.menuInput(value.mode == PictureMode.MANUAL)) {
                                            SettingsDivider()
                                            SettingsNavRow(PicturePage.BITRATE.title(zh), "${value.mbps} Mbit/s") { subpage = PicturePage.BITRATE }
                                            SettingsDivider()
                                            SettingsNavRow(PicturePage.FPS.title(zh), "${value.fps} fps") { subpage = PicturePage.FPS }
                                            SettingsDivider()
                                            SettingsNavRow(PicturePage.RASTER.title(zh), value.raster.title(zh)) { subpage = PicturePage.RASTER }
                                            SettingsDivider()
                                            if (tenBit) {
                                                SettingsNavRow(PicturePage.COLOR.title(zh), value.color.title(zh)) { subpage = PicturePage.COLOR }
                                            } else {
                                                SettingsRowText(PicturePage.COLOR.title(zh), PictureColor.STANDARD.title(zh))
                                            }
                                        }
                                    }
                                    AnimatedVisibility(value.mode != PictureMode.MANUAL) {
                                        Column(Modifier.menuInput(value.mode != PictureMode.MANUAL)) {
                                            SettingsDivider()
                                            SettingsToggleRow(t("低数据模式", "Low Data Mode"), value.mode == PictureMode.LOW) {
                                                edit(value.copy(mode = if (it) PictureMode.LOW else PictureMode.AUTO))
                                            }
                                        }
                                    }
                                    if (isLive && inSession) {
                                        binding.mac.display?.let {
                                            SettingsDivider()
                                            SettingsRowText(t("显示器", "Display"), "${it.width} × ${it.height}")
                                        }
                                        SettingsDivider()
                                        SettingsRowText(t("传输", "Transport"), binding.path?.name ?: "—")
                                    }
                                    SettingsDivider()
                                    SettingsNavRow(PicturePage.HELP.title(zh), "") { subpage = PicturePage.HELP }
                                }
                                if (isLive && inSession) {
                                    ConnectionMacActions(binding, preferences, onDone)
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
private fun PictureRouteRow(title: String, value: String, active: Boolean, zh: Boolean, click: () -> Unit) {
    val p = LocalYoseiPalette.current
    val status = if (zh) "当前连接" else "Current connection"
    Row(Modifier.fillMaxWidth().clickable(onClick = click).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(title, color = p.textPrimary, fontSize = 15.sp, modifier = Modifier.weight(1f, fill = false))
            if (active) Box(Modifier.padding(start = 7.dp).size(7.dp).background(p.success, CircleShape)
                .semantics { stateDescription = status })
        }
        Text(value, color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.padding(start = 6.dp))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = p.textSecondary, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun <T> Choices(items: List<T>, selected: T, label: (T) -> String, footer: String? = null, onSelect: (T) -> Unit) {
    val palette = LocalYoseiPalette.current
    SettingsGroup(null, footer) {
        items.forEachIndexed { i, item ->
            if (i != 0) SettingsDivider()
            Row(Modifier.fillMaxWidth().selectable(item == selected, role = Role.RadioButton) { onSelect(item) }.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label(item), fontSize = 15.sp, color = palette.textPrimary, modifier = Modifier.weight(1f))
                if (item == selected) Icon(Icons.Rounded.Check, null, tint = palette.accent, modifier = Modifier.size(19.dp))
            }
        }
    }
}

@Composable
internal fun PictureButton(label: String, action: () -> Unit) {
    Text(label, color = LocalYoseiPalette.current.accent, fontSize = 15.sp,
        modifier = Modifier.fillMaxWidth().clickable(onClick = action).padding(horizontal = 16.dp, vertical = 14.dp))
}

@Composable
private fun PictureHelp(zh: Boolean) {
    val palette = LocalYoseiPalette.current
    fun t(c: String, e: String) = if (zh) c else e
    val sections = listOf(
        t("自动", "Automatic") to t("Yosei 根据连接状况调整画质。关闭自动后，可以为每种连接单独设置比特率、帧速率和分辨率。",
            "Yosei adapts to your connection. Turn off Automatic to set a bit rate, frame rate and resolution per connection."),
        t("比特率和帧速率", "Bit Rate and Frame Rate") to
            t("连接变慢时，Mac 可以降低用量。静止画面通常用得更少。视频帧速率和显示器刷新率可以不同。",
                "Your Mac can use less when the connection slows or the image is still. Video frame rate can differ from display refresh rate."),
        t("分辨率", "Resolution") to
            t("「移动时一半」可在画面变化时降低分辨率。要调整文字和窗口的大小，请使用「显示大小」。",
                "Half When Moving can lower resolution during motion. Use Display Size to change the size of text and windows.")
    )
    sections.forEach { (title, text) ->
        SettingsGroup(title) {
            Text(text, color = palette.textPrimary, fontSize = 15.sp, lineHeight = 22.sp,
                modifier = Modifier.fillMaxWidth().padding(16.dp))
        }
    }
}

@Composable
internal fun SettingsDetailHeader(
    title: String, zh: Boolean, backdrop: LiveBackdropSnapshot?, back: () -> Unit, onDone: () -> Unit,
    backLabel: String? = null
) {
    val palette = LocalYoseiPalette.current
    fun t(c: String, e: String) = if (zh) c else e
    Box(Modifier.fillMaxWidth().height(68.dp).padding(horizontal = 16.dp)) {
        LiquidGlassSurface(
            isCircle = backLabel == null, cornerRadius = 19.dp, backdrop = backdrop, blurRadius = 10.dp,
            shadowElevation = 8.dp, onClick = back, modifier = Modifier.height(40.dp).align(Alignment.CenterStart)
        ) {
            Row(Modifier.fillMaxHeight().widthIn(min = 40.dp, max = 88.dp)
                .padding(horizontal = if (backLabel == null) 10.dp else 8.dp),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, t("返回", "Back"), tint = palette.textPrimary,
                    modifier = Modifier.size(18.dp))
                if (backLabel != null) Text(backLabel, color = palette.textPrimary, fontSize = 14.sp,
                    modifier = Modifier.padding(start = 4.dp), maxLines = 1)
            }
        }
        Text(title, color = palette.textPrimary, fontWeight = FontWeight.SemiBold,
            fontSize = 17.sp, maxLines = 2, lineHeight = 20.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.padding(horizontal = 76.dp).align(Alignment.Center))
        LiquidGlassSurface(
            cornerRadius = 19.dp, backdrop = backdrop, blurRadius = 12.dp, shadowElevation = 8.dp,
            onClick = onDone, modifier = Modifier.align(Alignment.CenterEnd).height(38.dp)
        ) {
            Box(Modifier.fillMaxHeight().padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
                Text(t("完成", "Done"), color = palette.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
