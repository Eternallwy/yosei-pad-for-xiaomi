package app.yosei.pad.ui

import app.yosei.pad.input.MacKeyMap
import app.yosei.pad.input.PinchTarget
import app.yosei.pad.input.TouchInputController
import app.yosei.pad.input.TouchMode
import app.yosei.pad.media.OpusAudioPlayer
import app.yosei.pad.media.OpusMicStreamer
import app.yosei.pad.protocol.AudioDestination
import app.yosei.pad.protocol.QualityMode
import app.yosei.pad.protocol.YoseiWire
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputAndUiLogicTest {
    @Test
    fun desktopFit_preservesFullFrameInLandscapePortraitAndIme() {
        assertEquals(2880 to 1800, PadUiLogic.fitDesktop(2880, 1800, 1440, 900))
        assertEquals(2416 to 1510, PadUiLogic.fitDesktop(2880, 1510, 2880, 1800))
        assertEquals(2512 to 1570, PadUiLogic.fitDesktop(2880, 1570, 2880, 1800))
        assertEquals(1800 to 1125, PadUiLogic.fitDesktop(1800, 2880, 2880, 1800))
        assertEquals(1800 to 2880, PadUiLogic.fitDesktop(1800, 2880, 900, 1440))
        assertEquals(1440 to 900, PadUiLogic.fitDesktop(2880, 900, 2880, 1800))
        assertEquals(2880 to 1620, PadUiLogic.fitDesktop(2880, 1800, 1920, 1080))
        assertEquals(0 to 0, PadUiLogic.fitDesktop(2880, 0, 2880, 1800))
        assertEquals(100 to 80, PadUiLogic.fitDesktop(100, 80, 0, 0))
    }


    @Test
    fun trackpadMode_isNotBroken_whenDirectTouchWithMouseEnabled_andNoMouseConnected() {
        var mousePresent = false
        val controller = TouchInputController(
            sendControl = {},
            getStickyMods = { 0L },
            isMouseConnected = { mousePresent }
        )
        controller.mode = TouchMode.TRACKPAD
        controller.directTouchWhenMouseConnected = true

        // Regression test: without a mouse connected, Trackpad mode MUST stay Trackpad (effectiveDirect == false)
        assertFalse(controller.isEffectiveDirectTouch(forceTrackpad = false))

        // Once a physical mouse is connected, directTouchWhenMouseConnected activates Direct Touch
        mousePresent = true
        assertTrue(controller.isEffectiveDirectTouch(forceTrackpad = false))

        // Dedicated glass trackpad surface ALWAYS forces trackpad mode
        assertFalse(controller.isEffectiveDirectTouch(forceTrackpad = true))

        // Direct mode is always direct unless forceTrackpad=true
        mousePresent = false
        controller.mode = TouchMode.DIRECT
        assertTrue(controller.isEffectiveDirectTouch(forceTrackpad = false))
        assertFalse(controller.isEffectiveDirectTouch(forceTrackpad = true))
    }

    @Test
    fun imeBridge_preserves_cjk_composition_and_handles_sentinel_cleanly() {
        // Active Pinyin composition must NOT send raw ASCII letters prematurely
        assertEquals(
            PadUiLogic.ImeBridgeAction.KeepComposing,
            PadUiLogic.processImeBridgeUpdate(" nihao", hasComposition = true, stickyMods = 0L)
        )

        // Committed Chinese text strips sentinel prefix cleanly
        assertEquals(
            PadUiLogic.ImeBridgeAction.SendText("你好"),
            PadUiLogic.processImeBridgeUpdate(" 你好", hasComposition = false, stickyMods = 0L)
        )

        // Typing before sentinel (cursor at index 0) strips trailing sentinel cleanly
        assertEquals(
            PadUiLogic.ImeBridgeAction.SendText("a"),
            PadUiLogic.processImeBridgeUpdate("a ", hasComposition = false, stickyMods = 0L)
        )

        // Deleting sentinel triggers Backspace
        assertEquals(
            PadUiLogic.ImeBridgeAction.SendBackspace,
            PadUiLogic.processImeBridgeUpdate("", hasComposition = false, stickyMods = 0L)
        )

        // Return / newline splits committed text + Enter
        assertEquals(
            PadUiLogic.ImeBridgeAction.SendTextAndReturn("hello"),
            PadUiLogic.processImeBridgeUpdate(" hello\n", hasComposition = false, stickyMods = 0L)
        )

        // Sticky Cmd + 'c' sends Mac shortcut key instead of raw text
        assertEquals(
            PadUiLogic.ImeBridgeAction.SendShortcutKey(MacKeyMap.KVK_C, MacKeyMap.MOD_COMMAND),
            PadUiLogic.processImeBridgeUpdate(" c", hasComposition = false, stickyMods = MacKeyMap.MOD_COMMAND)
        )
    }

    @Test
    fun imeBridge_contextPreservingDiff_supports_cjk_association_autocorrect_and_emoji_backspace() {
        // 1. Active composition leaves buffer untouched and sends nothing
        val comp = PadUiLogic.processImeBridgeUpdate("", "nihao", hasComposition = true, stickyMods = 0L)
        assertTrue(comp.keepUpdatedField)
        assertEquals("", comp.textToSend)
        assertEquals(0, comp.backspaces)
        assertEquals("", comp.nextCommittedText)

        // 2. Committing "你好" keeps "你好" in the field (no sentinel reset!) so IME shows 联想 candidates
        val first = PadUiLogic.processImeBridgeUpdate("", "你好", hasComposition = false, stickyMods = 0L)
        assertTrue("Must keep TextField untouched so IME preserves associative context", first.keepUpdatedField)
        assertEquals("你好", first.textToSend)
        assertEquals(0, first.backspaces)
        assertEquals("你好", first.nextCommittedText)

        // 3. Selecting associative candidate "世界" sends ONLY delta "世界" and keeps "你好世界"
        val assoc = PadUiLogic.processImeBridgeUpdate("你好", "你好世界", hasComposition = false, stickyMods = 0L)
        assertTrue(assoc.keepUpdatedField)
        assertEquals("世界", assoc.textToSend)
        assertEquals(0, assoc.backspaces)
        assertEquals("你好世界", assoc.nextCommittedText)

        // 4. Backspace deletes 1 CJK char and keeps remaining context "你好世"
        val bsCjk = PadUiLogic.processImeBridgeUpdate("你好世界", "你好世", hasComposition = false, stickyMods = 0L)
        assertTrue(bsCjk.keepUpdatedField)
        assertEquals(1, bsCjk.backspaces)
        assertEquals("", bsCjk.textToSend)
        assertEquals("你好世", bsCjk.nextCommittedText)

        // 5. Emoji replacement / Backspace counts 1 grapheme cluster (NOT 2 UTF-16 code units)
        val bsEmoji = PadUiLogic.processImeBridgeUpdate("你好😀", "你好", hasComposition = false, stickyMods = 0L)
        assertEquals(1, bsEmoji.backspaces)
        assertEquals("", bsEmoji.textToSend)
        val swapEmoji = PadUiLogic.processImeBridgeUpdate("a😀", "a😁", hasComposition = false, stickyMods = 0L)
        assertEquals(1, swapEmoji.backspaces)
        assertEquals("😁", swapEmoji.textToSend)

        // 6. Auto-correct "teh" -> "the " sends 2 backspaces + "he "
        val ac = PadUiLogic.processImeBridgeUpdate("teh", "the ", hasComposition = false, stickyMods = 0L)
        assertTrue(ac.keepUpdatedField)
        assertEquals(2, ac.backspaces)
        assertEquals("he ", ac.textToSend)
        assertEquals("the ", ac.nextCommittedText)

        // 7. Sticky Cmd+C sends shortcut and restores previous context without polluting buffer
        val cmdC = PadUiLogic.processImeBridgeUpdate("你好", "你好c", hasComposition = false, stickyMods = MacKeyMap.MOD_COMMAND)
        assertEquals(MacKeyMap.KVK_C, cmdC.shortcutVk)
        assertEquals(MacKeyMap.MOD_COMMAND, cmdC.shortcutMods)
        assertFalse(cmdC.keepUpdatedField)
        assertEquals("你好", cmdC.nextCommittedText)

        // 8. Return sends trailing text + Return and starts a clean line
        val ret = PadUiLogic.processImeBridgeUpdate("你好", "你好吗\n", hasComposition = false, stickyMods = 0L)
        assertEquals("吗", ret.textToSend)
        assertTrue(ret.sendReturn)
        assertFalse(ret.keepUpdatedField)
        assertEquals("", ret.nextCommittedText)

        // 9. Rolling context trim caps long buffers without splitting surrogate pairs
        val longPrev = "a".repeat(PadUiLogic.IME_MAX_CONTEXT_CHARS)
        val trimmed = PadUiLogic.processImeBridgeUpdate(longPrev, longPrev + "😀", hasComposition = false, stickyMods = 0L)
        assertEquals("😀", trimmed.textToSend)
        assertFalse(trimmed.keepUpdatedField)
        assertTrue(trimmed.nextCommittedText.length <= PadUiLogic.IME_TRIM_TARGET_CHARS)
        assertFalse(Character.isLowSurrogate(trimmed.nextCommittedText.first()))
    }

    @Test
    fun logicalDisplaySize_preserves_portrait_aspect_ratio_and_even_dimensions() {
        // Landscape 2560x1600 @ 2.0 -> 1280x800
        assertEquals(1280 to 800, PadUiLogic.computeLogicalDisplaySize(2560, 1600, 2.0))

        // Portrait 1600x2560 @ 1.5 -> 1066x1706 (previously squashed height to 1600!)
        val (pw, ph) = PadUiLogic.computeLogicalDisplaySize(1600, 2560, 1.5)
        assertEquals(1066, pw)
        assertEquals(1706, ph)
        assertEquals(0, pw and 1)
        assertEquals(0, ph and 1)
    }

    @Test
    fun popoverClamp_never_throws_on_small_or_high_dpi_split_screen_windows() {
        // Previously crashed with IllegalArgumentException when screenH - menuH - 24 < 48
        val (left, top) = PadUiLogic.clampPopoverOffset(
            anchorRight = 300f,
            anchorTop = 100f,
            menuW = 732f,
            menuH = 768f,
            screenW = 600f,
            screenH = 500f,
            gapPx = 36f
        )
        assertTrue(left >= 24f)
        assertTrue(top >= 48f)
    }

    @Test
    fun zoomedCursor_scales_around_center_consistently() {
        assertEquals(250f to 150f, PadUiLogic.computeZoomedCursorPx(0.25f, 0.25f, 1000, 600, 1f))
        // At 2x zoom, center (0.5, 0.5) stays at (500, 300), and (0.75, 0.75) moves to (1000, 600)
        assertEquals(500f to 300f, PadUiLogic.computeZoomedCursorPx(0.5f, 0.5f, 1000, 600, 2f))
        assertEquals(1000f to 600f, PadUiLogic.computeZoomedCursorPx(0.75f, 0.75f, 1000, 600, 2f))
    }

    @Test
    fun preferences_roundTrip_persists_every_non_ephemeral_field() {
        val custom = PadPreferences(
            language = AppLanguage.EN,
            themeStyle = YoseiThemeStyle.SAGE,
            darkMode = true,
            connectOnLaunch = true,
            keepCellularReady = true,
            desktopSizes = DesktopSizes(DesktopStep.SPACE, mapOf("paired-key" to DesktopStep.ROOM), showAll = true),
            refreshHz = 120,
            qualityMode = QualityMode.LOW_DATA,
            pictureBook = app.yosei.pad.protocol.PictureBook().put(
                "paired-key", app.yosei.pad.protocol.PictureRoute.VPN_WIFI,
                app.yosei.pad.protocol.PictureProfile(app.yosei.pad.protocol.PictureMode.MANUAL, 25, 60)
            ),
            besideMode = false,
            fillWindows = false,
            showMacPreview = false,
            keepSessionSeconds = 45,
            touchMode = TouchMode.DIRECT,
            directTouchWhenMouseConnected = true,
            holdForSecondaryClick = false,
            trackpadSpeed = 0.85f,
            scrollSpeed = 0.25f,
            naturalScrolling = false,
            pinchTarget = PinchTarget.VIEWPORT,
            showKeyboardOnTextField = true,
            showEscWithPhysicalKeyboard = false,
            controlStripVolume = true,
            controlStripSiri = true,
            clipboardSync = false,
            sendTabletClipboardToMac = false,
            audioDestination = AudioDestination.BOTH,
            // gameOverlayMode is intentionally ephemeral per session
            gameOverlayMode = GameSessionOverlayMode.OFF,
            controllerRumble = false,
            controllerSkin = ControllerSkin.PLAYSTATION,
            controllerPlacement = ControllerInSessionPlacement.CONTROLLER_ONLY,
            gamepadEnabled = false,
            appHaptics = false,
            customKeyboardHaptics = false,
            udpEnabled = false,
            autoUnlockOnLockScreen = false
        )

        val json = PadUiLogic.serializePreferences(custom)
        val restored = PadUiLogic.deserializePreferences(json)
        assertEquals(custom, restored)
    }

    @Test
    fun syncRemoteCursor_updatesWhenIdle_and_ignoresNonFinite() {
        val controller = TouchInputController(
            sendControl = {},
            getStickyMods = { 0L }
        )
        controller.syncRemoteCursor(0.25, 0.75, nowMs = 10_000L)
        assertEquals(0.25, controller.cursorX, 1e-9)
        assertEquals(0.75, controller.cursorY, 1e-9)

        // Non-finite values must be ignored instead of corrupting cursor coordinates
        controller.syncRemoteCursor(Double.NaN, Double.POSITIVE_INFINITY, nowMs = 20_000L)
        assertEquals(0.25, controller.cursorX, 1e-9)
        assertEquals(0.75, controller.cursorY, 1e-9)

        // Clamping out-of-range coordinates keeps cursor strictly in [0, 1]
        controller.syncRemoteCursor(1.5, -0.3, nowMs = 30_000L)
        assertEquals(1.0, controller.cursorX, 1e-9)
        assertEquals(0.0, controller.cursorY, 1e-9)
    }

    @Test
    fun fastJsonEncoders_sanitizeNonFiniteFloatsToValidJson() {
        val ptrJson = org.json.JSONObject(
            String(
                YoseiWire.encodePointerJsonBytes(
                    kind = "move",
                    x = Double.NaN,
                    y = Double.POSITIVE_INFINITY,
                    pen = true,
                    pressure = Double.NaN,
                    tilt = Double.NEGATIVE_INFINITY,
                    azimuth = Double.NaN
                ),
                Charsets.UTF_8
            )
        )
        assertEquals(0.0, ptrJson.getDouble("x"), 1e-9)
        assertEquals(0.0, ptrJson.getDouble("y"), 1e-9)
        assertEquals(0.0, ptrJson.getDouble("p"), 1e-9)
        assertEquals(0.0, ptrJson.getDouble("tilt"), 1e-9)
        assertEquals(0.0, ptrJson.getDouble("az"), 1e-9)

        val scrJson = org.json.JSONObject(
            String(YoseiWire.encodeScrollJsonBytes(0.5, 0.5, Double.NaN, Double.POSITIVE_INFINITY), Charsets.UTF_8)
        )
        assertEquals(0.0, scrJson.getDouble("dx"), 1e-9)
        assertEquals(0.0, scrJson.getDouble("dy"), 1e-9)

        val magJson = org.json.JSONObject(
            String(YoseiWire.encodeMagnifyJsonBytes("change", 0.5, 0.5, Double.NaN), Charsets.UTF_8)
        )
        assertEquals(0.0, magJson.getDouble("dx"), 1e-9)
    }

    @Test
    fun udpInputEligibility_and_inputSeqStamping_matchMacYoseiContract() {
        // Only unbuttoned, non-pen pointer moves (and fingers) are handled by Mac Yosei UDP 0x56 0x09 onInput
        assertTrue(YoseiWire.isUdpInputEligible("move", button = 0, pen = false, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("drag", button = 0, pen = false, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("down", button = 0, pen = false, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("up", button = 0, pen = false, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("move", button = 1, pen = false, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("move", button = 0, pen = true, pressure = null))
        assertFalse(YoseiWire.isUdpInputEligible("move", button = 0, pen = false, pressure = 0.5))

        assertTrue(
            YoseiWire.isUdpInputEligible(
                org.json.JSONObject().put("t", "pointer").put("kind", "move").put("x", 0.2).put("y", 0.3)
            )
        )
        assertTrue(YoseiWire.isUdpInputEligible(org.json.JSONObject().put("t", "fingers")))
        assertFalse(
            YoseiWire.isUdpInputEligible(
                org.json.JSONObject().put("t", "pointer").put("kind", "drag").put("x", 0.2).put("y", 0.3)
            )
        )
        assertFalse(
            YoseiWire.isUdpInputEligible(
                org.json.JSONObject().put("t", "scroll").put("kind", "change").put("x", 0.2).put("y", 0.3)
            )
        )

        val base = YoseiWire.encodePointerJsonBytes("move", 0.25, 0.75)
        val udpStamped = org.json.JSONObject(
            String(YoseiWire.appendInputSeqToJsonBytes(base, seq = 42L, reliableSeq = 7L), Charsets.UTF_8)
        )
        assertEquals("pointer", udpStamped.getString("t"))
        assertEquals("move", udpStamped.getString("kind"))
        assertEquals(42L, udpStamped.getLong("q"))
        assertEquals(7L, udpStamped.getLong("r"))

        val tcpStamped = org.json.JSONObject(
            String(YoseiWire.appendInputSeqToJsonBytes(base, seq = 43L), Charsets.UTF_8)
        )
        assertEquals(43L, tcpStamped.getLong("q"))
        assertFalse(tcpStamped.has("r"))
    }

    @Test
    fun audioPlayer_muted_never_autoStarts_and_mic_pts_scales_with_actual_bytes() {
        val player = OpusAudioPlayer()
        player.muted = true
        // Must return immediately without touching Android MediaCodec/AudioTrack when muted
        player.onAudioPacket(YoseiWire.DecodedAudioPacket(ptsMicros = 10_000L, opusData = byteArrayOf(1, 2, 3)))

        // 48kHz mono 16-bit PCM: 1920 bytes == 20,000 us; 960 bytes == 10,000 us
        assertEquals(20_000L, OpusMicStreamer.computePcmDurationMicros(1920, 48_000, 1))
        assertEquals(10_000L, OpusMicStreamer.computePcmDurationMicros(960, 48_000, 1))
        assertEquals(0L, OpusMicStreamer.computePcmDurationMicros(0, 48_000, 1))
        assertEquals(0L, OpusMicStreamer.computePcmDurationMicros(-1, 48_000, 1))
    }

    @Test
    fun macKeyMap_usesUsbHidUsageCodes_and_5BitWireModifierMask_matchingMacYosei() {
        // Regression test: Mac Yosei InputInjector expects USB HID Usage IDs (Usage Page 0x07),
        // NOT Carbon kVK_* codes (where Backspace 0x33 collided with USB HID Semicolon ';').
        assertEquals(0x2A, MacKeyMap.KVK_DELETE) // Backspace
        assertEquals(0x33, MacKeyMap.KVK_SEMICOLON) // ';'
        assertEquals(0x28, MacKeyMap.KVK_RETURN)
        assertEquals(0x29, MacKeyMap.KVK_ESCAPE)
        assertEquals(0x2B, MacKeyMap.KVK_TAB)
        assertEquals(0x2C, MacKeyMap.KVK_SPACE)
        assertEquals(0x4C, MacKeyMap.KVK_FORWARD_DELETE)
        assertEquals(0x4F, MacKeyMap.KVK_RIGHT_ARROW)
        assertEquals(0x50, MacKeyMap.KVK_LEFT_ARROW)
        assertEquals(0x51, MacKeyMap.KVK_DOWN_ARROW)
        assertEquals(0x52, MacKeyMap.KVK_UP_ARROW)
        assertEquals(0x04, MacKeyMap.KVK_A)
        assertEquals(0x06, MacKeyMap.KVK_C)
        assertEquals(0x19, MacKeyMap.KVK_V)
        assertEquals(0x1D, MacKeyMap.KVK_Z)
        assertEquals(0x1E, MacKeyMap.KVK_1)
        assertEquals(0x27, MacKeyMap.KVK_0)
        assertEquals(0x3A, MacKeyMap.KVK_F1)
        assertEquals(0x45, MacKeyMap.KVK_F12)

        assertEquals(0x2A, MacKeyMap.androidKeyCodeToMacVk(android.view.KeyEvent.KEYCODE_DEL))
        assertEquals(0x33, MacKeyMap.androidKeyCodeToMacVk(android.view.KeyEvent.KEYCODE_SEMICOLON))
        assertEquals(0x28, MacKeyMap.androidKeyCodeToMacVk(android.view.KeyEvent.KEYCODE_ENTER))
        assertEquals(0x4C, MacKeyMap.androidKeyCodeToMacVk(android.view.KeyEvent.KEYCODE_FORWARD_DEL))
        assertEquals(0x04, MacKeyMap.charToHidUsage('a'))
        assertEquals(0x06, MacKeyMap.charToHidUsage('C'))
        assertEquals(0x33, MacKeyMap.charToHidUsage(';'))

        // 5-bit modifier wire bitmask expected by Mac Yosei InputInjector
        assertEquals(0x01L, MacKeyMap.MOD_SHIFT)
        assertEquals(0x02L, MacKeyMap.MOD_CONTROL)
        assertEquals(0x04L, MacKeyMap.MOD_OPTION)
        assertEquals(0x08L, MacKeyMap.MOD_COMMAND)
        assertEquals(0x10L, MacKeyMap.MOD_CAPS_LOCK)

        // Legacy CustomKeyStore v1 migration (Carbon kVK & CGEventFlags -> HID & 5-bit mask)
        assertEquals(MacKeyMap.KVK_DELETE, MacKeyMap.legacyCarbonVkToHidUsage(0x33))
        assertEquals(MacKeyMap.KVK_A, MacKeyMap.legacyCarbonVkToHidUsage(0x00))
        assertEquals(MacKeyMap.KVK_V, MacKeyMap.legacyCarbonVkToHidUsage(0x09))
        assertEquals(
            MacKeyMap.MOD_COMMAND or MacKeyMap.MOD_SHIFT,
            MacKeyMap.legacyCgModsToWireMods(0x00100000L or 0x00020000L)
        )
    }

    @Test
    fun homeCardLayout_adaptsToMultiDeviceGrid_and_preventsVerticalClippingOnLandscapeTablet() {
        // Landscape OPPO Pad Mini content area (~784x440dp) with 5 devices -> 3-column vertical grid
        val multiLandscape = PadUiLogic.computeHomeCardLayout(
            availableWidthDp = 784f,
            availableHeightDp = 440f,
            cardCount = 5
        )
        assertTrue(multiLandscape.useGrid)
        assertEquals(3, multiLandscape.columns)
        assertTrue(multiLandscape.previewHeightDp in 96f..148f)

        // Portrait tablet (~520x700dp) with 5 devices -> 2-column vertical grid
        val multiPortrait = PadUiLogic.computeHomeCardLayout(
            availableWidthDp = 520f,
            availableHeightDp = 700f,
            cardCount = 5
        )
        assertTrue(multiPortrait.useGrid)
        assertEquals(2, multiPortrait.columns)

        // Landscape tablet with 1-2 devices -> Showcase mode sized so card + button never clip even with error banner
        val twoCardsTightHeight = PadUiLogic.computeHomeCardLayout(
            availableWidthDp = 784f,
            availableHeightDp = 360f,
            cardCount = 2,
            isConnecting = false
        )
        assertFalse(twoCardsTightHeight.useGrid)
        assertEquals(2, twoCardsTightHeight.columns)
        assertTrue(
            "Preview height ${twoCardsTightHeight.previewHeightDp} + 192dp chrome must fit inside 360dp",
            twoCardsTightHeight.previewHeightDp + 192f <= 360.5f
        )

        // Connecting state shrinks preview so 3-step checklist + cancel button stays visible
        val connectingCard = PadUiLogic.computeHomeCardLayout(
            availableWidthDp = 784f,
            availableHeightDp = 440f,
            cardCount = 1,
            isConnecting = true
        )
        assertTrue(connectingCard.previewHeightDp <= 140f)
    }
}
