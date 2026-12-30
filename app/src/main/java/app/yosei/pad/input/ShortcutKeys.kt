package app.yosei.pad.input

/** A main key is identified by USB HID Usage Page 7, independently of its translated label. */
internal enum class ShortcutGroup(val zh: String, val en: String) {
    LETTER("字母", "Letters"), DIGIT("数字", "Numbers"), SYMBOL("符号", "Symbols"),
    SPECIAL("特殊按键", "Special Keys"), FUNCTION("功能键", "Function Keys")
}

internal data class ShortcutKey(
    val usage: Int,
    val group: ShortcutGroup,
    val zh: String = MacKeyMap.hidUsageDisplayName(usage),
    val en: String = zh,
    val symbol: String = MacKeyMap.hidUsageDisplayName(usage)
) {
    fun title(chinese: Boolean) = if (chinese) zh else en

    companion object {
        val all: List<ShortcutKey> = buildList {
            with(MacKeyMap) {
                for (id in KVK_A..KVK_Z) add(ShortcutKey(id, ShortcutGroup.LETTER))
                for (id in KVK_1..KVK_0) add(ShortcutKey(id, ShortcutGroup.DIGIT))
                fun symbol(id: Int, zh: String, en: String) { add(ShortcutKey(id, ShortcutGroup.SYMBOL, zh, en)) }
                symbol(KVK_MINUS, "减号", "Minus")
                symbol(KVK_EQUALS, "等号", "Equal Sign")
                symbol(KVK_LEFT_BRACKET, "左方括号", "Left Bracket")
                symbol(KVK_RIGHT_BRACKET, "右方括号", "Right Bracket")
                symbol(KVK_BACKSLASH, "反斜杠", "Backslash")
                symbol(KVK_SEMICOLON, "分号", "Semicolon")
                symbol(KVK_APOSTROPHE, "撇号", "Apostrophe")
                symbol(KVK_GRAVE, "重音符", "Grave Accent")
                symbol(KVK_COMMA, "逗号", "Comma")
                symbol(KVK_PERIOD, "句号", "Period")
                symbol(KVK_SLASH, "斜杠", "Slash")
                fun special(id: Int, zh: String, en: String, mark: String = hidUsageDisplayName(id)) {
                    add(ShortcutKey(id, ShortcutGroup.SPECIAL, zh, en, mark))
                }
                special(KVK_RETURN, "Return", "Return", "↩")
                special(KVK_ESCAPE, "Esc", "Esc")
                special(KVK_TAB, "Tab", "Tab")
                special(KVK_SPACE, "空格", "Space")
                special(KVK_DELETE, "删除", "Backspace")
                special(KVK_FORWARD_DELETE, "向前删除", "Forward Delete")
                special(KVK_LEFT_ARROW, "左箭头", "Left Arrow")
                special(KVK_RIGHT_ARROW, "右箭头", "Right Arrow")
                special(KVK_UP_ARROW, "上箭头", "Up Arrow")
                special(KVK_DOWN_ARROW, "下箭头", "Down Arrow")
                special(KVK_HOME, "Home", "Home", "↖")
                special(KVK_END, "End", "End", "↘")
                special(KVK_PAGE_UP, "Page Up", "Page Up", "⇞")
                special(KVK_PAGE_DOWN, "Page Down", "Page Down", "⇟")
                for (id in KVK_F1..KVK_F12) add(ShortcutKey(id, ShortcutGroup.FUNCTION))
            }
        }

        fun search(query: String): List<ShortcutKey> {
            val q = query.trim()
            if (q.isEmpty()) return all
            val exact = all.filter { it.zh.equals(q, true) || it.en.equals(q, true) || it.symbol.equals(q, true) }
            return exact.ifEmpty {
                all.filter { it.zh.contains(q, true) || it.en.contains(q, true) ||
                    it.group.zh.contains(q) || it.group.en.contains(q, true) }
            }
        }
    }
}

internal data class ShortcutDraft(
    val usage: Int? = null, val mods: Long = 0L, val label: String = "", val bundleId: String? = null
) {
    val key: ShortcutKey? get() = ShortcutKey.all.firstOrNull { it.usage == usage }
    val badge: String get() = key?.let { CustomKeyStore.formatShortcutBadge(it.usage, mods) }.orEmpty()

    fun build(id: String): CustomKeyItem? {
        val main = key ?: return null
        if (mods !in 0L..15L || id.isBlank()) return null
        return CustomKeyItem(id, label.trim().ifEmpty { badge }, main.usage, mods, bundleId?.takeIf { it.isNotBlank() })
    }
}

internal fun List<CustomKeyItem>.forFrontApp(bundle: String?) =
    filter { it.bundleId == null || it.bundleId == bundle }
