package app.yosei.pad.ui

import app.yosei.pad.input.*
import org.junit.Assert.*
import org.junit.Test

class ShortcutKeysTest {
    @Test fun observedSeventyThreeKeysHaveDistinctPageSevenUsages() {
        val keys = ShortcutKey.all
        assertEquals(73, keys.size)
        assertEquals(listOf(26, 10, 11, 14, 12), keys.groupingBy { it.group }.eachCount().values.toList())
        assertEquals(73, keys.distinctBy { it.usage }.size)
        val usages = (4..39).toList() + listOf(45,46,47,48,49,51,52,53,54,55,56) +
            listOf(40,41,43,44,42,76,80,79,82,81,74,77,75,78) + (58..69)
        assertEquals(usages, keys.map { it.usage })
        for (key in keys) {
            assertEquals(key, ShortcutKey.search(key.zh).single())
            assertEquals(key, ShortcutKey.search(key.en).single())
            assertEquals(key.usage, ShortcutDraft(key.usage).build("id")?.macVk)
        }
    }

    @Test fun searchDoesNotCollapseFunctionKeysOrSpecialKeysIntoLetters() {
        assertEquals(0x09, ShortcutKey.search("F").single().usage)
        assertEquals(0x3A, ShortcutKey.search(" f1 ").single().usage)
        assertEquals(0x45, ShortcutKey.search("F12").single().usage)
        assertEquals(0x29, ShortcutKey.search("ESC").single().usage)
        assertEquals(0x2A, ShortcutKey.search("删除").single().usage)
        assertEquals(0x4C, ShortcutKey.search("⌦").single().usage)
        assertEquals(0x33, ShortcutKey.search(";").single().usage)
        assertEquals(12, ShortcutKey.search("功能键").size)
        assertTrue(ShortcutKey.search("F13").isEmpty())
        assertEquals("⌘⇞", ShortcutDraft(MacKeyMap.KVK_PAGE_UP, 8).badge)
    }

    @Test fun emptyAndMalformedDraftsCannotSave() {
        assertNull(ShortcutDraft().build("test"))
        assertNull(ShortcutDraft(null, 15, "Name").build("test"))
        assertNull(ShortcutDraft(0x32).build("test"))
        assertNull(ShortcutDraft(0x04, 16).build("test"))
        assertNull(ShortcutDraft(0x04, 8).build(" "))
        val all = ShortcutDraft(MacKeyMap.KVK_F1, 15, "  ").build("test")!!
        assertEquals("⌃⌥⇧⌘F1", all.label)
        assertEquals(15L, all.mods)
        assertNull(all.bundleId)
    }

    @Test fun frontAppScopeMatchesInBothMenus() {
        val a = ShortcutDraft(MacKeyMap.KVK_F1, 8, "  Help  ", "a").build("1")!!
        val b = ShortcutDraft(MacKeyMap.KVK_F2, 8, bundleId = "b").build("2")!!
        val global = ShortcutDraft(MacKeyMap.KVK_F3, 8).build("3")!!
        val saved = listOf(a,b,global)
        assertEquals("Help", a.label)
        assertEquals(listOf(a,global), saved.forFrontApp("a"))
        assertEquals(listOf(b,global), saved.forFrontApp("b"))
        assertEquals(listOf(global), saved.forFrontApp(null))
        assertEquals(listOf(global), saved.forFrontApp("different"))
    }
}
