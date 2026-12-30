package app.yosei.pad.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.yosei.pad.input.CustomKeyItem
import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.ShortcutDraft
import app.yosei.pad.input.ShortcutKey
import app.yosei.pad.protocol.MacAppItem

private enum class EditorPage { MAIN, KEY, APP }

/** Both entry points use the same validated draft. A changing foreground app cannot retarget it. */
@Composable
internal fun ShortcutEditor(
    zh: Boolean, apps: List<MacAppItem>, initialBundle: String? = null,
    onSave: (CustomKeyItem) -> Unit, onDismiss: () -> Unit
) {
    fun t(c: String, e: String) = if (zh) c else e
    val palette = LocalYoseiPalette.current
    var draft by remember { mutableStateOf(ShortcutDraft(bundleId = initialBundle?.takeIf { it.isNotBlank() })) }
    var page by remember { mutableStateOf(EditorPage.MAIN) }
    val targets = remember(apps) { apps.filter { it.bundleId.isNotBlank() }.distinctBy { it.bundleId }
        .sortedBy { it.name.lowercase() } }
    val allApps = t("所有 App", "All Apps")
    val name = draft.bundleId?.let { bundle ->
        targets.firstOrNull { it.bundleId == bundle }?.name?.takeIf { it.isNotBlank() } ?: bundle
    } ?: allApps
    val draftScroll = rememberScrollState()
    fun back() {
        if (page == EditorPage.MAIN) onDismiss() else page = EditorPage.MAIN
    }
    Dialog(onDismissRequest = { back() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().imePadding().padding(horizontal = 14.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 464.dp).fillMaxWidth().heightIn(max = 580.dp)
                .clip(RoundedCornerShape(26.dp)).background(palette.bgBase)) {
                val main = page == EditorPage.MAIN
                Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(if (main) t("取消", "Cancel") else t("返回", "Back"), color = palette.accent, fontSize = 15.sp,
                        modifier = Modifier.widthIn(min = 72.dp).clickable { back() }.padding(12.dp))
                    val title = when (page) {
                        EditorPage.MAIN -> t("新建快捷键", "New Shortcut")
                        EditorPage.KEY -> t("按键", "Key")
                        EditorPage.APP -> t("适用 App", "Applies To")
                    }
                    Text(title, color = palette.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                        textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                    if (main) {
                        val valid = draft.key != null
                        Text(t("添加", "Add"), color = if (valid) palette.accent else palette.textSecondary.copy(alpha = .5f),
                            fontSize = 15.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.End,
                            modifier = Modifier.widthIn(min = 72.dp).clickable(enabled = valid, role = Role.Button) {
                                draft.build("ck_${java.util.UUID.randomUUID()}")?.let(onSave)
                            }.padding(12.dp))
                    } else Spacer(Modifier.width(72.dp))
                }
                MenuPages(page, { if (it == EditorPage.MAIN) 0 else 1 }) { section ->
                    when (section) {
                        EditorPage.KEY -> MainKeyList(zh, draft.usage) {
                            draft = draft.copy(usage = it)
                            page = EditorPage.MAIN
                        }
                        EditorPage.APP -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
                            SettingsGroup(t("适用 App", "Applies To"), if (targets.isEmpty())
                                t("连接到 Mac 后，可以选择正在运行的 App。", "Connect to a Mac to choose a running app.") else null) {
                                ShortcutOption(allApps, "", draft.bundleId == null) {
                                    draft = draft.copy(bundleId = null)
                                    page = EditorPage.MAIN
                                }
                                for (app in targets) {
                                    SettingsDivider()
                                    ShortcutOption(app.name.ifBlank { app.bundleId }, "", draft.bundleId == app.bundleId) {
                                        draft = draft.copy(bundleId = app.bundleId)
                                        page = EditorPage.MAIN
                                    }
                                }
                            }
                        }
                        EditorPage.MAIN -> Column(Modifier.fillMaxWidth().verticalScroll(draftScroll)
                            .padding(start = 16.dp, end = 16.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(draft.badge.ifEmpty { t("请选择按键", "Choose a Key") },
                                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                color = if (draft.key != null) palette.accent else palette.textSecondary,
                                fontSize = if (draft.key != null) 28.sp else 17.sp,
                                textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
                            SettingsGroup(null) {
                                SettingsNavRow(t("按键", "Key"), draft.key?.title(zh) ?: t("选择", "Choose")) { page = EditorPage.KEY }
                                SettingsDivider()
                                Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    listOf(
                                        Triple(YoseiIcons.KeyControl, "Control", MacKeyMap.MOD_CONTROL),
                                        Triple(YoseiIcons.KeyOption, "Option", MacKeyMap.MOD_OPTION),
                                        Triple(YoseiIcons.KeyShift, "Shift", MacKeyMap.MOD_SHIFT),
                                        Triple(YoseiIcons.KeyCommand, "Command", MacKeyMap.MOD_COMMAND)
                                    ).forEach { (icon, label, mask) ->
                                        val active = draft.mods and mask != 0L
                                        BronzeIconSegmentChip(icon, label, active, { draft = draft.copy(mods = draft.mods xor mask) },
                                            Modifier.weight(1f).height(42.dp).semantics { selected = active })
                                    }
                                }
                            }
                            SettingsGroup(null) {
                                SettingsNavRow(t("适用 App", "Applies To"), name) { page = EditorPage.APP }
                            }
                            OutlinedTextField(value = draft.label, onValueChange = { draft = draft.copy(label = it) },
                                modifier = Modifier.fillMaxWidth(), singleLine = true,
                                label = { Text(t("名称（可选）", "Name (optional)")) }, shape = RoundedCornerShape(16.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MainKeyList(zh: Boolean, current: Int?, choose: (Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    val groups = remember(query) { ShortcutKey.search(query).groupBy { it.group } }
    val palette = LocalYoseiPalette.current
    OutlinedTextField(value = query, onValueChange = { query = it }, singleLine = true, shape = RoundedCornerShape(16.dp),
        label = { Text(if (zh) "搜索按键" else "Search keys") }, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
    if (groups.isEmpty()) {
        Text(if (zh) "未找到按键" else "No keys found", color = palette.textSecondary, modifier = Modifier.padding(20.dp))
    }
    key(query) {
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            for ((group, entries) in groups) {
                item {
                    Text(if (zh) group.zh else group.en, color = palette.textSecondary, fontSize = 13.sp,
                        modifier = Modifier.padding(start = 14.dp, top = 12.dp, bottom = 6.dp))
                }
                items(entries, key = { it.usage }) { option ->
                    val title = option.title(zh)
                    ShortcutOption(title, option.symbol.takeUnless { it == title }.orEmpty(), option.usage == current) {
                        choose(option.usage)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShortcutOption(title: String, symbol: String, active: Boolean, choose: () -> Unit) {
    val palette = LocalYoseiPalette.current
    Row(Modifier.fillMaxWidth().background(palette.cardSurface)
        .selectable(active, role = Role.RadioButton, onClick = choose)
        .padding(horizontal = 16.dp, vertical = 12.dp).heightIn(min = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis, color = palette.textPrimary,
            modifier = Modifier.weight(1f), fontSize = 15.sp)
        if (symbol.isNotEmpty()) Text(symbol, color = palette.textSecondary, fontSize = 15.sp)
        if (active) Icon(Icons.Rounded.Check, null, tint = palette.accent, modifier = Modifier.padding(start = 8.dp).size(18.dp))
    }
}
