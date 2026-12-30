package app.yosei.pad.ui

import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchMode
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.MacDisplayMode
import app.yosei.pad.protocol.QualityMode
import org.json.JSONObject
import java.text.BreakIterator
import kotlin.math.roundToInt

/**
 * Pure JVM-testable UI geometry, IME bridge, and preference serialization logic.
 * Extracted from Activity/Composable layers so regressions are caught immediately by unit tests.
 */
object PadUiLogic {
    const val IME_SENTINEL = " "
    const val IME_MAX_CONTEXT_CHARS = 96
    const val IME_TRIM_TARGET_CHARS = 48

    /**
     * Computes even logical Mac virtual display point dimensions preserving portrait/landscape aspect ratio.
     */
    fun computeLogicalDisplaySize(
        pxWidth: Int,
        pxHeight: Int,
        scaleFactor: Double,
        refreshHz: Int = 60
    ): Pair<Int, Int> {
        val safeScale = scaleFactor.coerceAtLeast(1.0)
        val isPortrait = pxHeight > pxWidth
        val maxW = if (isPortrait) 1600 else 2560
        val maxH = if (isPortrait) 2560 else 1600
        val minW = if (isPortrait) 480 else 640
        val minH = if (isPortrait) 640 else 480

        val w = ((pxWidth / safeScale).roundToInt() and 1.inv()).coerceIn(minW, maxW)
        val h = ((pxHeight / safeScale).roundToInt() and 1.inv()).coerceIn(minH, maxH)
        return MacDisplayMode.fitRetina(w, h, pxWidth, pxHeight, refreshHz)
    }

    /** Fit the complete decoded desktop in the area left by the controls and IME. */
    fun fitDesktop(width: Int, height: Int, frameWidth: Int, frameHeight: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        if (frameWidth <= 0 || frameHeight <= 0) return width to height
        val scale = minOf(width.toDouble() / frameWidth, height.toDouble() / frameHeight)
        return (frameWidth * scale).roundToInt().coerceIn(1, width) to
            (frameHeight * scale).roundToInt().coerceIn(1, height)
    }

    data class HomeCardLayoutMetrics(
        val useGrid: Boolean,
        val columns: Int,
        val cardWidthDp: Float,
        val previewHeightDp: Float,
        val compactHeader: Boolean
    )

    /**
     * Computes responsive Home screen card layout so cards never clip their bottom action row
     * on landscape tablets (e.g. 840x560dp) and cleanly switch to a multi-column vertical grid
     * when 3+ devices are present (or 2 devices on narrow/portrait screens).
     */
    fun computeHomeCardLayout(
        availableWidthDp: Float,
        availableHeightDp: Float,
        cardCount: Int,
        isConnecting: Boolean = false
    ): HomeCardLayoutMetrics {
        val safeW = availableWidthDp.coerceAtLeast(280f)
        val safeH = availableHeightDp.coerceAtLeast(240f)
        val count = cardCount.coerceAtLeast(1)
        val compactHeader = safeH < 620f
        val useGrid = count >= 3 || (count == 2 && safeW < 640f)

        if (useGrid) {
            val maxCols = when {
                safeW >= 1040f -> 4
                safeW >= 700f -> 3
                safeW >= 440f -> 2
                else -> 1
            }
            val columns = minOf(maxCols, count).coerceAtLeast(1)
            val gap = 18f
            val cardW = ((safeW - gap * (columns - 1)) / columns).coerceIn(210f, 360f)
            val maxPreview = if (safeH < 360f) 116f else 148f
            val previewH = (cardW * 0.54f).coerceIn(96f, maxPreview)
            return HomeCardLayoutMetrics(
                useGrid = true,
                columns = columns,
                cardWidthDp = cardW,
                previewHeightDp = previewH,
                compactHeader = compactHeader
            )
        }

        val columns = count.coerceIn(1, 2)
        val cardW = if (columns == 1) {
            safeW.coerceIn(300f, 420f)
        } else {
            ((safeW - 24f) / 2f).coerceIn(280f, 390f)
        }
        val overhead = if (isConnecting) 304f else 192f
        val maxPreview = (safeH - overhead).coerceIn(92f, 220f)
        val idealPreview = (cardW * 0.56f).coerceIn(110f, 220f)
        return HomeCardLayoutMetrics(
            useGrid = false,
            columns = columns,
            cardWidthDp = cardW,
            previewHeightDp = minOf(idealPreview, maxPreview),
            compactHeader = compactHeader
        )
    }

    /**
     * Safely clamps a floating menu position inside window bounds without ever throwing
     * IllegalArgumentException when window height/width is smaller than menu size (e.g. split-screen / high DPI).
     */
    fun clampPopoverOffset(
        anchorRight: Float,
        anchorTop: Float,
        menuW: Float,
        menuH: Float,
        screenW: Float,
        screenH: Float,
        gapPx: Float,
        marginX: Float = 24f,
        marginTop: Float = 48f,
        marginBottom: Float = 24f
    ): Pair<Float, Float> {
        val safeW = screenW.coerceAtLeast(menuW + marginX * 2f)
        val safeH = screenH.coerceAtLeast(menuH + marginTop + marginBottom)
        val maxLeft = (safeW - menuW - marginX).coerceAtLeast(marginX)
        val maxTop = (safeH - menuH - marginBottom).coerceAtLeast(marginTop)
        val left = (anchorRight - menuW).coerceIn(marginX, maxLeft)
        val top = (anchorTop - menuH - gapPx).coerceIn(marginTop, maxTop)
        return left to top
    }

    /**
     * Maps normalized Mac cursor coordinates (0..1) into view pixels matching
     * Compose's centered `graphicsLayer(scaleX = zoom, scaleY = zoom)`.
     */
    fun computeZoomedCursorPx(
        normX: Float,
        normY: Float,
        viewW: Int,
        viewH: Int,
        zoom: Float
    ): Pair<Float, Float> {
        val cx = viewW * 0.5f + (normX - 0.5f) * viewW * zoom
        val cy = viewH * 0.5f + (normY - 0.5f) * viewH * zoom
        return cx to cy
    }

    sealed class ImeBridgeAction {
        /** Keep composing text untouched inside the text field while IME composition is active. */
        data object KeepComposing : ImeBridgeAction()
        /** User pressed Backspace (deleted the sentinel). */
        data object SendBackspace : ImeBridgeAction()
        /** User pressed Enter / newline (optionally preceded by committed text). */
        data class SendTextAndReturn(val textBeforeReturn: String) : ImeBridgeAction()
        /** User typed a single character while sticky Mac modifier(s) were active. */
        data class SendShortcutKey(val macVk: Int, val mods: Long) : ImeBridgeAction()
        /** User committed regular text (ASCII, CJK, emoji, paste, etc.). */
        data class SendText(val text: String) : ImeBridgeAction()
        /** Nothing actionable changed (e.g. sentinel unchanged). */
        data object NoOp : ImeBridgeAction()
    }

    /**
     * Context-preserving diff result for the invisible soft-keyboard IME bridge.
     *
     * Keeping committed text inside the Android TextField (instead of resetting to a sentinel space
     * after every commit) preserves full preceding context for CJK associative prediction (联想) and
     * prevents IMEs such as WeType (微信输入法) from losing candidate suggestions or showing
     * space-triggered emoji prompts (e.g. 🤣).
     */
    data class ImeBridgeDiff(
        val backspaces: Int = 0,
        val textToSend: String = "",
        val sendReturn: Boolean = false,
        val shortcutVk: Int? = null,
        val shortcutMods: Long = 0L,
        val keepUpdatedField: Boolean = true,
        val nextCommittedText: String = ""
    )

    /**
     * Processes an update from the invisible soft-keyboard bridge by diffing [updatedText] against
     * [previousCommittedText] while keeping the Android IME's text buffer intact for CJK composition
     * and next-word associative prediction (联想).
     */
    fun processImeBridgeUpdate(
        previousCommittedText: String,
        updatedText: String,
        hasComposition: Boolean,
        stickyMods: Long
    ): ImeBridgeDiff {
        if (hasComposition) {
            return ImeBridgeDiff(
                keepUpdatedField = true,
                nextCommittedText = previousCommittedText
            )
        }
        if (updatedText == previousCommittedText) {
            return ImeBridgeDiff(
                keepUpdatedField = true,
                nextCommittedText = previousCommittedText
            )
        }

        // Longest common prefix without splitting UTF-16 surrogate pairs
        val minLen = minOf(previousCommittedText.length, updatedText.length)
        var prefixLen = 0
        while (prefixLen < minLen && previousCommittedText[prefixLen] == updatedText[prefixLen]) {
            prefixLen++
        }
        if (prefixLen > 0 && Character.isHighSurrogate(previousCommittedText[prefixLen - 1])) {
            prefixLen--
        }

        val removed = previousCommittedText.substring(prefixLen)
        val added = updatedText.substring(prefixLen)
        val backspaces = countGraphemeClusters(removed)

        // Sticky Mac modifier + single key (e.g. Cmd+C): send shortcut and restore prior context buffer
        if (stickyMods != 0L && backspaces == 0 && added.length == 1) {
            val vk = charToMacVk(added[0])
            if (vk != null) {
                return ImeBridgeDiff(
                    shortcutVk = vk,
                    shortcutMods = stickyMods,
                    keepUpdatedField = false,
                    nextCommittedText = previousCommittedText
                )
            }
        }

        // Enter / newline commit: forward text + Return and start a clean line buffer
        if (added.contains("\n")) {
            val singleTrailingReturn = added.endsWith("\n") && added.indexOf('\n') == added.length - 1
            return if (singleTrailingReturn) {
                ImeBridgeDiff(
                    backspaces = backspaces,
                    textToSend = added.dropLast(1),
                    sendReturn = true,
                    keepUpdatedField = false,
                    nextCommittedText = ""
                )
            } else {
                ImeBridgeDiff(
                    backspaces = backspaces,
                    textToSend = added,
                    sendReturn = false,
                    keepUpdatedField = false,
                    nextCommittedText = ""
                )
            }
        }

        // Keep updated field verbatim so Android IME never loses associative context (联想);
        // only trim oldest prefix occasionally once buffer exceeds IME_MAX_CONTEXT_CHARS.
        if (updatedText.length > IME_MAX_CONTEXT_CHARS) {
            val trimmed = trimContextTail(updatedText, IME_TRIM_TARGET_CHARS)
            return ImeBridgeDiff(
                backspaces = backspaces,
                textToSend = added,
                keepUpdatedField = false,
                nextCommittedText = trimmed
            )
        }

        return ImeBridgeDiff(
            backspaces = backspaces,
            textToSend = added,
            keepUpdatedField = true,
            nextCommittedText = updatedText
        )
    }

    private fun countGraphemeClusters(text: String): Int {
        if (text.isEmpty()) return 0
        val it = BreakIterator.getCharacterInstance()
        it.setText(text)
        var count = 0
        var boundary = it.first()
        while (boundary != BreakIterator.DONE) {
            val next = it.next()
            if (next != BreakIterator.DONE) count++
            boundary = next
        }
        return count
    }

    private fun trimContextTail(text: String, targetChars: Int): String {
        if (text.length <= targetChars) return text
        var start = text.length - targetChars
        if (start < text.length && Character.isLowSurrogate(text[start])) {
            start++
        }
        return text.substring(start)
    }

    /**
     * Legacy sentinel-based overload kept for compatibility with existing callers/tests.
     */
    fun processImeBridgeUpdate(
        updatedText: String,
        hasComposition: Boolean,
        stickyMods: Long
    ): ImeBridgeAction {
        if (hasComposition) {
            return ImeBridgeAction.KeepComposing
        }
        if (updatedText.isEmpty()) {
            return ImeBridgeAction.SendBackspace
        }
        if (updatedText == IME_SENTINEL) {
            return ImeBridgeAction.NoOp
        }
        val committed = when {
            updatedText.startsWith(IME_SENTINEL) -> updatedText.removePrefix(IME_SENTINEL)
            updatedText.endsWith(IME_SENTINEL) -> updatedText.removeSuffix(IME_SENTINEL)
            else -> updatedText
        }
        if (committed.isEmpty()) return ImeBridgeAction.NoOp
        if (committed.contains("\n")) {
            return ImeBridgeAction.SendTextAndReturn(committed.replace("\n", ""))
        }
        if (stickyMods != 0L && committed.length == 1) {
            val vk = charToMacVk(committed[0])
            if (vk != null) return ImeBridgeAction.SendShortcutKey(vk, stickyMods)
        }
        return ImeBridgeAction.SendText(committed)
    }

    /**
     * Complete JSON serialization for all persistent PadPreferences fields.
     * Single source of truth so no preference toggle is silently lost on restart.
     */
    fun serializePreferences(p: PadPreferences): JSONObject = JSONObject().apply {
        put("lang", p.language.name)
        put("theme", p.themeStyle.name)
        put("dark", p.darkMode)
        put("connectOnLaunch", p.connectOnLaunch)
        put("keepCellularReady", p.keepCellularReady)
        put("desktops", p.desktopSizes.json())
        put("hz", p.refreshHz)
        put("quality", p.qualityMode.name)
        put("pictures", p.pictureBook.json())
        put("beside", p.besideMode)
        put("fillWindows", p.fillWindows)
        put("showPreview", p.showMacPreview)
        put("keepSessionSec", p.keepSessionSeconds)
        put("touch", p.touchMode.name)
        put("directTouchWithMouse", p.directTouchWhenMouseConnected)
        put("holdSecondary", p.holdForSecondaryClick)
        put("trackpadSpeed", p.trackpadSpeed.toDouble())
        put("scrollSpeed", p.scrollSpeed.toDouble())
        put("naturalScroll", p.naturalScrolling)
        put("pinch", p.pinchTarget.name)
        put("showKbOnText", p.showKeyboardOnTextField)
        put("showEscPhysicalKb", p.showEscWithPhysicalKeyboard)
        put("controlStripVolume", p.controlStripVolume)
        put("controlStripSiri", p.controlStripSiri)
        put("clipboardSync", p.clipboardSync)
        put("sendTabletClipboardToMac", p.sendTabletClipboardToMac)
        put("audioDestination", p.audioDestination.name)
        put("padRumble", p.controllerRumble)
        put("padSkin", p.controllerSkin.name)
        put("controllerPlacement", p.controllerPlacement.name)
        put("gamepadEnabled", p.gamepadEnabled)
        put("appHaptics", p.appHaptics)
        put("keyHaptics", p.customKeyboardHaptics)
        put("udp", p.udpEnabled)
        put("autoUnlockOnLockScreen", p.autoUnlockOnLockScreen)
    }

    fun deserializePreferences(json: JSONObject, defaults: PadPreferences = PadPreferences()): PadPreferences {
        return PadPreferences(
            language = enumOrDefault(json.optString("lang", defaults.language.name), defaults.language),
            themeStyle = enumOrDefault(json.optString("theme", defaults.themeStyle.name), defaults.themeStyle),
            darkMode = json.optBoolean("dark", defaults.darkMode),
            connectOnLaunch = json.optBoolean("connectOnLaunch", defaults.connectOnLaunch),
            keepCellularReady = json.optBoolean("keepCellularReady", defaults.keepCellularReady),
            desktopSizes = DesktopSizes.parse(
                json.optJSONObject("desktops"),
                if (json.has("scale")) DesktopStep.legacy(json.optString("scale"), json.optInt("hz", defaults.refreshHz))
                else defaults.desktopSizes.general
            ),
            refreshHz = json.optInt("hz", defaults.refreshHz),
            qualityMode = enumOrDefault(json.optString("quality", defaults.qualityMode.name), defaults.qualityMode),
            pictureBook = app.yosei.pad.protocol.PictureBook.parse(json.optJSONObject("pictures")),
            besideMode = json.optBoolean("beside", defaults.besideMode),
            fillWindows = json.optBoolean("fillWindows", defaults.fillWindows),
            showMacPreview = json.optBoolean("showPreview", defaults.showMacPreview),
            keepSessionSeconds = json.optInt("keepSessionSec", defaults.keepSessionSeconds),
            touchMode = enumOrDefault(json.optString("touch", defaults.touchMode.name), defaults.touchMode),
            directTouchWhenMouseConnected = json.optBoolean("directTouchWithMouse", defaults.directTouchWhenMouseConnected),
            holdForSecondaryClick = json.optBoolean("holdSecondary", defaults.holdForSecondaryClick),
            trackpadSpeed = json.optDouble("trackpadSpeed", defaults.trackpadSpeed.toDouble()).toFloat(),
            scrollSpeed = json.optDouble("scrollSpeed", defaults.scrollSpeed.toDouble()).toFloat(),
            naturalScrolling = json.optBoolean("naturalScroll", defaults.naturalScrolling),
            pinchTarget = enumOrDefault(json.optString("pinch", defaults.pinchTarget.name), defaults.pinchTarget),
            showKeyboardOnTextField = json.optBoolean("showKbOnText", defaults.showKeyboardOnTextField),
            showEscWithPhysicalKeyboard = json.optBoolean("showEscPhysicalKb", defaults.showEscWithPhysicalKeyboard),
            controlStripVolume = json.optBoolean("controlStripVolume", defaults.controlStripVolume),
            controlStripSiri = json.optBoolean("controlStripSiri", defaults.controlStripSiri),
            clipboardSync = json.optBoolean("clipboardSync", defaults.clipboardSync),
            sendTabletClipboardToMac = json.optBoolean("sendTabletClipboardToMac", defaults.sendTabletClipboardToMac),
            audioDestination = enumOrDefault(json.optString("audioDestination", defaults.audioDestination.name), defaults.audioDestination),
            controllerRumble = json.optBoolean("padRumble", defaults.controllerRumble),
            controllerSkin = enumOrDefault(json.optString("padSkin", defaults.controllerSkin.name), defaults.controllerSkin),
            controllerPlacement = enumOrDefault(json.optString("controllerPlacement", defaults.controllerPlacement.name), defaults.controllerPlacement),
            gamepadEnabled = json.optBoolean("gamepadEnabled", defaults.gamepadEnabled),
            appHaptics = json.optBoolean("appHaptics", defaults.appHaptics),
            customKeyboardHaptics = json.optBoolean("keyHaptics", defaults.customKeyboardHaptics),
            udpEnabled = json.optBoolean("udp", defaults.udpEnabled),
            autoUnlockOnLockScreen = json.optBoolean("autoUnlockOnLockScreen", defaults.autoUnlockOnLockScreen)
        )
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(raw: String, fallback: T): T =
        runCatching { enumValueOf<T>(raw) }.getOrDefault(fallback)
}
