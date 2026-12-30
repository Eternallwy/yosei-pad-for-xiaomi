package app.yosei.pad.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.protocol.MacEndpoint
import app.yosei.pad.protocol.YoseiWire

internal class PrivateVpnActions(
    val canConnect: Boolean,
    val save: (String, MacEndpoint?) -> Boolean,
    val connect: (String, MacEndpoint) -> Unit,
    val testAway: (suspend (String) -> app.yosei.pad.protocol.AwayResult)? = null
)
internal val LocalPrivateVpn = compositionLocalOf<PrivateVpnActions?> { null }

@Composable
internal fun AddressFields(
    host: String, port: String, zh: Boolean, changeHost: (String) -> Unit, changePort: (String) -> Unit
) {
    val palette = LocalYoseiPalette.current
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary, unfocusedTextColor = palette.textPrimary,
        focusedLabelColor = palette.accent, unfocusedLabelColor = palette.textSecondary,
        focusedBorderColor = palette.accent, unfocusedBorderColor = palette.borderSubtle,
        cursorColor = palette.accent
    )
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = host, onValueChange = changeHost, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            label = { Text(if (zh) "设备名或 IP 地址" else "Name or IP address", maxLines = 1) },
            shape = RoundedCornerShape(14.dp), colors = colors, modifier = Modifier.weight(1f)
        )
        OutlinedTextField(
            value = port, onValueChange = changePort, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            label = { Text(if (zh) "端口" else "Port") },
            shape = RoundedCornerShape(14.dp), colors = colors, modifier = Modifier.width(102.dp)
        )
    }
    if (host.isNotBlank() && MacEndpoint.parse(host, port) == null) {
        Text(if (zh) "请填写主机名或 IP 地址，端口为 1–65535。" else "Enter a host name or IP and a port from 1 to 65535.",
            color = palette.danger, fontSize = 13.sp)
    }
}

@Composable
internal fun PrivateVpnDialog(
    mac: PairedMac, zh: Boolean, onDismiss: () -> Unit, onBuiltIn: (() -> Unit)? = null
) {
    val palette = LocalYoseiPalette.current
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(26.dp), color = palette.surfaceElevated,
            border = BorderStroke(1.dp, palette.borderSubtle), modifier = Modifier.width(460.dp)
        ) {
            PrivateVpnEditor(mac, zh, onDismiss, onBuiltIn)
        }
    }
}

@Composable
internal fun PrivateVpnEditor(
    mac: PairedMac, zh: Boolean, onDismiss: () -> Unit, onBuiltIn: (() -> Unit)? = null, inline: Boolean = false
) {
    val actions = LocalPrivateVpn.current ?: return
    fun t(c: String, e: String) = if (zh) c else e
    val palette = LocalYoseiPalette.current
    val key = mac.keyBase64
    val saved = mac.privateVpn
    var host by remember(key, saved) { mutableStateOf(saved?.host.orEmpty()) }
    var port by remember(key, saved) {
        mutableStateOf((saved?.port ?: mac.port.takeIf { it in 1..65535 } ?: YoseiWire.DEFAULT_PORT).toString())
    }
    var remove by remember(key, saved) { mutableStateOf(false) }
    var saveError by remember(key, saved) { mutableStateOf(false) }
    val address = MacEndpoint.parse(host, port)
    fun save(next: MacEndpoint?) {
        saveError = !actions.save(key, next)
        if (!saveError && next == null) onDismiss()
    }

    val layout = if (inline) Modifier.fillMaxWidth().padding(horizontal = 8.dp)
        else Modifier.verticalScroll(rememberScrollState()).padding(22.dp)
    Column(layout, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!inline) Text(t("专用 VPN", "Private VPN"), color = palette.textPrimary, fontSize = 20.sp,
            fontWeight = FontWeight.Bold)
        Text(mac.name, color = palette.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(t("先连接独立 Tailscale 或系统 VPN，再填入这台 Mac 在 VPN 中的地址。保存不会发起连接，也不会更改局域网地址。",
            "Connect standalone Tailscale or your system VPN. Saving this Mac’s VPN address leaves its local address unchanged and does not connect."),
            color = palette.textSecondary, fontSize = 13.sp, lineHeight = 19.sp)
        AddressFields(host, port, zh, { host = it; remove = false }, { port = it; remove = false })
        if (saveError) Text(t("保存失败，请检查这台 Mac 是否仍已配对。", "Unable to save. Check the pairing."),
            color = palette.danger, fontSize = 13.sp)
        val current = address != null && address == saved
        val canDial = current && actions.canConnect && !remove
        if (current) {
            Text(if (actions.canConnect) t("已保存。仅使用系统 VPN，不切换到内置线路。", "Saved. Uses the system VPN only.")
                else t("已保存。请先结束当前会话再连接。", "Saved. End the current session before connecting."),
                color = palette.textSecondary, fontSize = 13.sp)
        }
        if (!current || actions.canConnect) {
            Button(
                onClick = {
                    if (address != null && canDial) {
                        onDismiss()
                        actions.connect(key, address)
                    } else if (address != null && !current) save(address)
                },
                enabled = !remove && (canDial || (address != null && !current)),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
            ) {
                Text(if (current) t("通过专用 VPN 连接", "Connect via Private VPN") else t("保存地址", "Save Address"))
            }
        }
        if (onBuiltIn != null && !remove) {
            SettingsGroup("") {
                SettingsNavRow(t("设置内置 Tailscale", "Set Up Built-in Tailscale"), "") {
                    onDismiss()
                    onBuiltIn()
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            if (saved != null) {
                TextButton(onClick = { if (remove) save(null) else remove = true }) {
                    Text(if (remove) t("确认移除地址", "Confirm Removal") else t("移除地址", "Remove Address"),
                        color = palette.danger)
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { if (remove) remove = false else onDismiss() }) {
                Text(if (remove || address != saved) t("取消", "Cancel") else t("完成", "Done"),
                    color = palette.accent)
            }
        }
    }
}

@Composable
internal fun PrivateVpnList(paired: List<PairedMac>, zh: Boolean, select: (String) -> Unit) {
    fun t(c: String, e: String) = if (zh) c else e
    SettingsGroup(t("选择已配对的 Mac", "Choose a Paired Mac"),
        t("使用已能连接到你的 Mac 的 VPN。Yosei 会为每台 Mac 单独保存地址。",
            "Use a VPN that can already reach your Mac. Yosei saves a separate address for each Mac.")) {
        if (paired.isEmpty()) SettingsRowText(t("请先配对 Mac", "Pair a Mac First"), "")
        paired.forEachIndexed { i, mac ->
            if (i > 0) SettingsDivider()
            SettingsNavRow(mac.name, if (mac.privateVpn == null) t("设置", "Set Up") else t("已保存", "Saved")) {
                select(mac.keyBase64)
            }
        }
    }
}
