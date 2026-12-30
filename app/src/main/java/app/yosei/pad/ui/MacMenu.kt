package app.yosei.pad.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import app.yosei.pad.crypto.PairedMac
import app.yosei.pad.protocol.MacPreviewSnapshot
import kotlinx.coroutines.delay

internal class MacMenu(
    val paired: List<PairedMac>,
    val previews: Map<String, MacPreviewSnapshot>,
    val settings: (String) -> Unit,
    val away: () -> Unit,
    val report: () -> Unit,
    val capture: (String, Long, (Boolean) -> Unit) -> Unit,
    val revert: (String) -> Unit
)

internal val LocalMacMenu = compositionLocalOf<MacMenu?> { null }

@Composable
internal fun ConnectionMacActions(binding: PictureBinding, preferences: PadPreferences, close: () -> Unit) {
    val menu = LocalMacMenu.current ?: return
    val zh = preferences.language == AppLanguage.ZH
    fun t(c: String, e: String) = if (zh) c else e
    val key = binding.key
    val mac = menu.paired.singleOrNull { it.keyBase64 == key } ?: return
    val gen = binding.mac.generation
    var vpn by remember(key, gen) { mutableStateOf(false) }
    var report by remember(key, gen) { mutableStateOf(false) }
    var saving by remember(key, gen) { mutableStateOf(false) }
    var saved by remember(key, gen) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(saved) { if (saved != null) { delay(2_200); saved = null } }
    val active = LocalMenuActive.current
    if (active && vpn) PrivateVpnDialog(mac, zh, onDismiss = { vpn = false }, onBuiltIn = {
        close()
        menu.away()
    })
    if (active && report) {
        AlertDialog(onDismissRequest = { report = false },
            title = { Text(t("发送报告", "Send Report")) },
            text = { Text(t("将在系统分享菜单中打开诊断摘要。切换应用可能暂停当前会话。",
                "Opens a diagnostic summary in the share sheet. Switching apps may pause this session.")) },
            confirmButton = { TextButton(onClick = { report = false; menu.report() }) {
                Text(t("分享…", "Share…"))
            } },
            dismissButton = { TextButton(onClick = { report = false }) { Text(t("取消", "Cancel")) } })
    }
    SettingsGroup("Mac") {
        SettingsNavRow(t("外出时", "When Away"), t("设置", "Set Up")) { vpn = true }
        SettingsDivider()
        SettingsNavRow(t("Mac 设置", "Mac Settings"), "") {
            close()
            menu.settings(key)
        }
        SettingsDivider()
        PictureButton(t("发送报告", "Send Report")) { report = true }
        if (preferences.showMacPreview && binding.mac.framePresented) {
            SettingsDivider()
            val caption = when {
                saving -> t("正在保存…", "Saving…")
                saved == true -> t("已保存封面", "Cover Saved")
                saved == false -> t("未能保存，请重试", "Couldn’t Save. Try Again")
                else -> t("将当前画面用作封面", "Use Current Screen as Cover")
            }
            PictureButton(caption) {
                if (!saving && saved != true) {
                    saving = true
                    menu.capture(key, gen) { ok -> saving = false; saved = ok }
                }
            }
        }
    }
}

@Composable
internal fun MacCover(key: String, zh: Boolean) {
    val menu = LocalMacMenu.current ?: return
    val image = menu.previews[key] ?: return
    SettingsGroup(if (zh) "电脑封面" else "Computer Cover") {
        Image(image.bitmap.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit,
            modifier = Modifier.padding(12.dp).fillMaxWidth().heightIn(max = 132.dp).clip(RoundedCornerShape(12.dp)))
        if (image.pinned) {
            SettingsDivider()
            PictureButton(if (zh) "恢复自动封面" else "Use Automatic Cover") { menu.revert(key) }
        }
    }
}
