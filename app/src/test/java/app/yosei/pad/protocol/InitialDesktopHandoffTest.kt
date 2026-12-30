package app.yosei.pad.protocol

import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InitialDesktopHandoffTest {
    private val cfg = DisplayConfig(1280, 800, 2.0, 120)
    private val app = MacAppItem("sample.one", "Sample", isFront = true)
    private val other = MacAppItem("sample.two", "Other")
    private class Task(val at: Long, val job: Job, val run: () -> Unit)
    private class Trial {
        var clock = 0L
        var lastVideo: Long? = null
        var input = Long.MIN_VALUE
        val tasks = mutableListOf<Task>()
        val sent = mutableListOf<JSONObject>()
        var rows = emptyList<MacWindowItem>()
        var reading = false
        var held = false
        var reject = ""
        val log = mutableListOf<String>()
        val handoff = InitialDesktopHandoff(
            now = { clock }, lastInput = { input }, inputBusy = { held },
            schedule = { ms, block -> Job().also { tasks += Task(clock + ms, it, block) } },
            send = { it.getString("t") != reject && sent.add(it) }, publish = { rows = it }, busy = { reading = it }, trace = { log += it },
            lastVideoAt = { lastVideo ?: clock }
        )
        fun advance(to: Long) {
            require(to >= clock)
            while (true) {
                val next = tasks.minByOrNull { it.at } ?: break
                if (next.at > to) break
                clock = next.at
                tasks.remove(next)
                if (next.job.isActive) next.run()
            }
            clock = to
        }
        val kinds get() = sent.map { it.getString("t") + "/" + it.getString("kind") }
    }
    private fun edge(visible: Boolean = false, hide: Boolean = false) =
        JSONObject().put("dockVisible", visible).put("dockCanHide", hide)
    private fun display(mb: Int = 30) =
        JSONObject().put("w", 1280).put("h", 800).put("scale", 2).put("mb", mb)
    private fun metadata(space: String = "A", w: Int = 1280, h: Int = 800): WallpaperProtocol.Event? {
        val body = JSONObject().put("w", w).put("h", h).put("space", space).put("hash", "1234")
        return WallpaperProtocol.decodeControl(JSONObject().put("t", "wallpaperMeta").put("msg", body.toString()))
    }
    private fun prepared() = Trial().apply {
        handoff.host("0.9.35", "3497")
        handoff.lock(false)
        handoff.ready()
        handoff.display(display(), cfg)
        handoff.edges(edge())
        handoff.apps(listOf(app, other))
    }
    private fun window(id: Int = 24) = JSONObject().put("id", id).put("front", true)
        .put("title", "Sample").put("minimized", false).put("elsewhere", false).put("fullScreen", false)
    private fun list(vararg windows: JSONObject, bundle: String = app.bundleId) =
        JSONObject().put("windows", JSONArray(windows.toList())).put("bundle", bundle)
    private fun control(body: JSONObject) =
        JSONObject().put("t", "appWindows").put("kind", "list").put("msg", body.toString())
    private fun reply(body: JSONObject = list(window())) = requireNotNull(AppWindowReply.parse(control(body)))

    @Test fun capabilitiesAreScopedToPrivateDesktopAndPreserveOldTokens() {
        for (udp in listOf(false, true)) for (mode in SessionMode.entries) for (beside in listOf(false, true)) {
            val c = cfg.copy(sessionMode = mode, beside = beside, udpEnabled = udp)
            val hello = c.hello("Tablet", "Model")
            val old = hello.getString("knows")
            InitialDesktopHandoff.advertise(hello)
            val updated = hello.getString("knows")
            val enabled = mode == SessionMode.DESKTOP && !beside
            assertEquals(enabled, InitialDesktopHandoff.accepts(c))
            if (!enabled) assertEquals(old, updated)
            assertTrue(updated.split(',').containsAll(YoseiWire.FULL_CAPABILITIES.split(',')))
            assertEquals(enabled, "screenEdgeState" in updated.split(' '))
            assertEquals(udp && mode == SessionMode.DESKTOP, "udpStaleDrop" in updated.split(' '))
            assertEquals(120, hello.getInt("hz"))
        }
    }

    private fun Trial.confirmFront(a: MacAppItem = app, id: Int = 24) {
        repeat(2) {
            handoff.apps(listOf(a))
            handoff.windows(reply(list(window(id), bundle = a.bundleId)))
        }
    }

    @Test fun test20MissingMenuReportIsRecoveredBeforeManualInput() = with(prepared()) {
        // Second Test20 session. Pad times relative to 10:22:38.722. Simulated
        // window responses begin only after the two independently queued requests.
        advance(2_986)
        handoff.display(display(0), cfg)
        advance(3_392)
        handoff.display(display(), cfg)
        advance(3_767)
        handoff.edges(edge(hide = true))
        advance(5_015)
        handoff.wallpaper(metadata(), cfg)
        advance(5_768)
        handoff.wallpaper(WallpaperProtocol.Clear, cfg)
        advance(5_793)
        handoff.display(display(0), cfg)
        advance(8_419)
        input = clock
        advance(9_165)
        handoff.wallpaper(metadata(), cfg)
        advance(9_767)
        handoff.edges(edge())
        advance(11_166)
        assertTrue(sent.isEmpty())
        advance(11_167)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        assertEquals("edgeTap", sent.first().getString("msg"))
        assertTrue(log.any { "source=wallpaper+edge" in it })
        handoff.edges(edge(true))
        confirmFront()
        assertEquals("appWindows/raise", kinds.last())
        handoff.display(display(), cfg)
        advance(80_000)
        assertEquals(1, kinds.count { it == "screenEdge/dock" })
        assertEquals(1, kinds.count { it == "appWindows/raise" })
    }

    @Test fun missingUnknownOrMismatchedCanvasCannotUseWallpapers() {
        for (report in listOf(null, display(0).put("scale", 1), display(0).put("h", 799),
            display(-1), display().put("mb", "0"), display().apply { remove("mb") })) with(Trial()) {
            handoff.host("0.9.35", "3497")
            handoff.lock(false)
            handoff.ready()
            if (report != null) handoff.display(report, cfg)
            handoff.wallpaper(metadata(), cfg)
            handoff.edges(edge())
            advance(20_000)
            assertTrue(sent.isEmpty())
        }
    }

    @Test fun unpairedMetadataStaleOrHideableEdgesAndBriefReturnsAreInsufficient() {
        for (case in 0..9) with(prepared()) {
            handoff.display(display(0), cfg)
            advance(10_000)
            if (case != 0) handoff.wallpaper(if (case == 1) metadata(w = 1600) else metadata(), cfg)
            if (case == 2) advance(12_001)
            if (case != 3) handoff.edges(when (case) {
                4 -> edge(hide = true)
                5 -> JSONObject().put("dockCanHide", "false")
                else -> edge()
            })
            advance(clock + 317)
            when (case) {
                6 -> handoff.wallpaper(WallpaperProtocol.Clear, cfg)
                7 -> handoff.display(display(0), cfg)
                8 -> handoff.edges(edge(hide = true))
                9 -> handoff.wallpaper(null, cfg)
            }
            advance(30_000)
            assertTrue("case=$case", sent.isEmpty())
        }
    }

    @Test fun currentSpaceAcceptsBothOrdersAndIgnoresSiblingThumbnails() {
        for (edgeFirst in listOf(true, false)) with(prepared()) {
            handoff.display(display(0), cfg)
            advance(12_000)
            if (edgeFirst) handoff.edges(edge()) else handoff.wallpaper(metadata(), cfg)
            advance(13_565)
            if (edgeFirst) handoff.wallpaper(metadata(), cfg) else handoff.edges(edge())
            advance(13_610)
            handoff.wallpaper(metadata(w = 800, h = 1280), cfg)
            advance(14_964)
            assertTrue(sent.isEmpty())
            advance(14_965)
            assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        }
    }

    @Test fun differentSpaceRequiresNewEvidenceAndCannotRaisePreviousCandidate() = with(prepared()) {
        handoff.display(display(0), cfg)
        advance(10_000)
        handoff.edges(edge(true))
        handoff.wallpaper(metadata(), cfg)
        advance(11_400)
        handoff.apps(listOf(app))
        handoff.windows(reply())
        handoff.apps(listOf(app))
        handoff.wallpaper(metadata("B"), cfg)
        handoff.windows(reply())
        advance(13_000)
        assertFalse("appWindows/raise" in kinds)
        assertEquals(2, kinds.count { it == "apps/list" })
        handoff.edges(edge())
        advance(14_400)
        confirmFront(other.copy(isFront = true), 99)
        assertEquals(99, sent.last().getInt("code"))
    }

    @Test fun explicitMenuDoesNotNeedMatchingWallpaperOrDock() = with(prepared()) {
        handoff.display(display(0), cfg)
        handoff.wallpaper(metadata(), cfg)
        handoff.edges(edge(hide = true))
        advance(10_000)
        handoff.display(display(), cfg)
        handoff.wallpaper(WallpaperProtocol.Clear, cfg)
        advance(11_400)
        assertEquals(listOf("apps/list"), kinds)
    }

    @Test fun inferenceNeverSurvivesLockOrSessionCancellation() {
        for (reason in listOf("lock", "background", "size-changed", "screen-mode", "session")) with(prepared()) {
            handoff.display(display(0), cfg)
            advance(9_000)
            handoff.wallpaper(metadata(), cfg)
            handoff.edges(edge())
            advance(10_399)
            if (reason == "lock") handoff.lock(true) else handoff.stop(reason)
            handoff.lock(false)
            handoff.wallpaper(metadata(), cfg)
            handoff.edges(edge())
            handoff.display(display(), cfg)
            advance(30_000)
            assertTrue(sent.isEmpty())
            assertTrue(tasks.isEmpty())
        }
    }

    @Test fun hideableEdgeWithdrawsInferenceWithoutCancellingLaterPrimaryDesktop() = with(prepared()) {
        handoff.display(display(0), cfg)
        advance(9_000)
        handoff.wallpaper(metadata(), cfg)
        handoff.edges(edge())
        handoff.manualEdge()
        handoff.edges(edge(hide = true))
        advance(15_000)
        assertTrue(sent.isEmpty())
        handoff.display(display(), cfg)
        advance(16_400)
        confirmFront()
        assertEquals("appWindows/raise", kinds.last())
        assertFalse("screenEdge/dock" in kinds)
    }

    @Test fun firstEdgeCanPrecedeTheDesktopWithoutAnotherSnapshot() = with(Trial()) {
        handoff.host("0.9.35", "3497")
        handoff.lock(false)
        handoff.edges(edge())
        advance(659)
        handoff.display(display(), cfg)
        advance(669)
        handoff.ready()
        advance(5_168)
        assertTrue(sent.isEmpty())
        advance(5_169)
        assertEquals(listOf("screenEdge/dock"), kinds)
        assertEquals("edgeTap", sent.single().getString("msg"))
        handoff.edges(edge(true))
        advance(8_668)
        assertEquals(1, sent.size)
        advance(8_669)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
    }

    @Test fun test19ReturnLastsOnly1665msAndContainsTwoTaps() = with(prepared()) {
        // Pad timestamps relative to 20:23:59.827 (video ready). Do not act while
        // Mac 3497 is moving the two full-screen apps through a temporary desktop.
        advance(2_644); handoff.edges(edge())
        advance(3_130); handoff.display(display(0), cfg)
        advance(3_431); handoff.display(display(), cfg)
        advance(3_593); handoff.edges(edge(hide = true))
        advance(5_584); handoff.edges(edge())
        advance(5_918); handoff.display(display(0), cfg)
        advance(6_573); handoff.edges(edge(hide = true))
        advance(11_310); input = clock
        advance(11_421); handoff.display(display(), cfg)
        advance(11_569); handoff.edges(edge())
        advance(11_953); held = true
        advance(12_010); held = false; input = clock
        advance(12_309)
        assertTrue(sent.isEmpty())
        advance(12_310)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(12_679); held = true
        advance(12_875); held = false; input = clock
        advance(13_086); handoff.display(display(0), cfg)
        advance(41_453); input = clock
        advance(41_609); handoff.display(display(), cfg)
        advance(41_630); handoff.edges(edge())
        advance(43_008)
        assertEquals(1, sent.size)
        advance(43_009)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        assertTrue(log.contains("dock no-visible-report"))
    }

    @Test fun twoSlowFullScreenMovesCannotUseShortInitialGrace() = with(prepared()) {
        advance(3_882)
        handoff.display(display(0), cfg)
        advance(4_165)
        handoff.display(display(), cfg)
        handoff.edges(edge())
        advance(7_842)
        handoff.display(display(0), cfg)
        advance(11_351)
        // Do not reuse a missing state from before the last full-screen move.
        handoff.display(display(), cfg)
        advance(12_300)
        assertTrue(sent.isEmpty())
        handoff.edges(edge())
        advance(12_751)
        assertEquals(listOf("apps/list"), kinds)
        advance(12_800)
        assertEquals(listOf("apps/list", "screenEdge/dock"), kinds)
    }

    @Test fun firstDisplayCanBeFullScreenAndEdgeCanArriveJustBeforeReturn() = with(Trial()) {
        handoff.host("0.9.35", "3497")
        handoff.lock(false)
        handoff.ready()
        handoff.display(display(0), cfg)
        advance(5_000)
        handoff.edges(edge())
        advance(5_100)
        handoff.display(display(), cfg)
        advance(7_999)
        assertTrue(sent.isEmpty())
        advance(8_000)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
    }

    @Test fun lateNativeDockOrAutoHideCancelsTheShortWait() {
        for (report in listOf(edge(true), edge(hide = true), null)) with(prepared()) {
            advance(4_499)
            handoff.edges(report)
            advance(8_000)
            assertEquals(listOf("apps/list"), kinds)
            handoff.apps(emptyList())
            advance(8_400)
            handoff.edges(edge())
            advance(8_899)
            handoff.edges(report)
            advance(20_000)
            assertEquals(listOf("apps/list"), kinds)
        }
    }

    @Test fun aHoldWhileDockIsDueNeverAdvancesTheWindowDeadline() = with(prepared()) {
        advance(4_350)
        held = true
        advance(8_140)
        assertTrue(sent.isEmpty())
        held = false
        input = clock
        advance(8_439)
        assertTrue(sent.isEmpty())
        advance(8_440)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(9_139)
        assertEquals(1, sent.size)
        advance(9_140)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
    }

    @Test fun briefDesktopThenTwoFullScreensAndLateReturn() = with(prepared()) {
        advance(3_182)
        handoff.display(display(0), cfg)
        handoff.edges(edge(hide = true))
        advance(3_593)
        handoff.display(display(), cfg)
        handoff.edges(edge())
        advance(6_540)
        handoff.edges(edge(hide = true))
        handoff.display(display(0), cfg)
        advance(86_721)
        assertTrue(sent.isEmpty())
        handoff.display(display(), cfg)
        handoff.edges(edge())
        advance(87_220)
        assertTrue(sent.isEmpty())
        advance(87_221)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(88_120)
        assertEquals(1, sent.size)
        advance(88_121)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        assertEquals("edgeTap", sent.first().getString("msg"))
        handoff.edges(edge(true))
        assertTrue(log.contains("dock visible after edgeTap"))
        confirmFront()
        assertEquals("appWindows/raise", kinds.last())
        val raise = sent.last()
        assertEquals(24, raise.getInt("code"))
        assertEquals(app.bundleId, raise.getString("msg"))
        handoff.edges(edge())
        handoff.ready()
        confirmFront()
        advance(200_000)
        assertEquals(6, sent.size)
        assertTrue(tasks.isEmpty())
    }

    @Test fun test18NewTouchDuringFrontCheckOnlyRestartsReads() = with(prepared()) {
        // Relative to Pad video ready 20:08:23.242. Actual input gap, simulated replies.
        handoff.display(display(0), cfg)
        advance(12_093)
        handoff.display(display(), cfg)
        advance(12_151)
        handoff.edges(edge())
        advance(12_650)
        assertTrue(sent.isEmpty())
        advance(12_651)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(13_485)
        input = clock
        advance(14_484)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(14_556)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        advance(14_631)
        held = true
        input = clock
        advance(14_706)
        handoff.apps(listOf(app))
        assertTrue(log.any { "interrupted=input" in it })
        advance(14_727)
        held = false
        input = clock
        // A late response for the abandoned attempt is not a fresh selection.
        handoff.apps(listOf(app))
        handoff.windows(reply())
        advance(15_726)
        assertEquals(2, sent.size)
        advance(15_727)
        assertEquals(listOf("screenEdge/dock", "apps/list", "apps/list"), kinds)
        confirmFront(other.copy(isFront = true), 51)
        assertEquals(other.bundleId, sent.last().getString("msg"))
        assertEquals(51, sent.last().getInt("code"))
        advance(200_000)
        assertEquals(1, kinds.count { it == "screenEdge/dock" })
        assertEquals(1, kinds.count { it == "appWindows/raise" })
        assertTrue(log.contains("dock no-visible-report"))
    }

    @Test fun longContactOrLocalMenuNeverCountsAsIdle() = with(prepared()) {
        held = true
        advance(20_000)
        assertTrue(sent.isEmpty())
        assertEquals(1, tasks.count { it.job.isActive })
        input = clock
        held = false
        advance(20_299)
        assertTrue(sent.isEmpty())
        advance(20_999)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(21_000)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        held = true
        advance(25_000)
        assertEquals(2, sent.size)
        input = clock
        held = false
        advance(26_500)
        assertEquals(3, sent.size)
        confirmFront()
        assertEquals("appWindows/raise", kinds.last())
    }

    @Test fun windowDoesNotDependOnDockVisibilityAutoHideOrEdgeCapability() {
        for (report in listOf(null, edge(true), edge(hide = true), JSONObject().put("dockVisible", false),
            edge().put("dockCanHide", "false"))) with(prepared()) {
            handoff.edges(report)
            advance(8_000)
            assertEquals(listOf("apps/list"), kinds)
            confirmFront()
            assertEquals("appWindows/raise", kinds.last())
            assertFalse(kinds.contains("screenEdge/dock"))
        }
    }

    @Test fun noAppsReplyOrNegativeFrontResultCannotBlockDock() {
        for (missing in listOf(false, true)) with(prepared()) {
            advance(8_000)
            if (!missing) handoff.apps(emptyList())
            advance(13_000)
            handoff.edges(edge(true))
            confirmFront()
            assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        }
    }

    @Test fun lateDockStateDoesNotRestartCompletedWindowWork() = with(prepared()) {
        handoff.edges(null)
        advance(8_000)
        confirmFront()
        advance(12_000)
        handoff.edges(edge())
        advance(12_499)
        assertFalse("screenEdge/dock" in kinds)
        advance(12_500)
        assertEquals("screenEdge/dock", kinds.last())
        handoff.edges(edge(true))
        assertEquals(2, kinds.count { it == "apps/list" })
    }

    @Test fun enqueueFailuresDoNotCrossPathsOrProduceActionRetries() {
        for (denied in listOf("apps", "screenEdge", "appWindows")) with(prepared()) {
            reject = denied
            advance(8_000)
            confirmFront()
            advance(13_000)
            assertEquals(denied != "screenEdge", "screenEdge/dock" in kinds)
            assertEquals(denied == "screenEdge", "appWindows/raise" in kinds)
            assertTrue(log.any { "queued=false" in it })
        }
    }

    @Test fun silentOnUnknownHostLockFullScreenSizeMismatchOrCancellation() {
        val cases = listOf<InitialDesktopHandoff.() -> Unit>(
            { host("0.9.32", "") }, { host("0.9.35", "3498") }, { lock(true) }, { lock(null) },
            { display(display(0), cfg) }, { display(display().put("scale", 1), cfg) },
            { display(display().put("w", 1600), cfg) },
            { display(display().apply { remove("mb") }, cfg) }, { stop() })
        for (change in cases) with(prepared()) {
            handoff.change()
            advance(10_000)
            assertTrue(sent.isEmpty())
        }
        assertNull(YoseiWire.parseUnlockState("{}")?.reportedLock)
        assertEquals(false, YoseiWire.parseUnlockState("""{"locked":false}""")?.reportedLock)
    }

    @Test fun noUiTimeoutOrOldConnectionMayReplaceVideoAndFreshSignals() = with(Trial()) {
        handoff.edges(edge())
        handoff.display(display(), cfg)
        handoff.host("0.9.35", "")
        handoff.lock(false)
        advance(15_000)
        assertTrue(sent.isEmpty())
        handoff.ready()
        advance(19_499)
        assertTrue(sent.isEmpty())
        advance(19_500)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(22_999)
        assertEquals(1, sent.size)
        input = clock
        advance(23_000)
        assertEquals(1, sent.size)
        advance(24_000)
        assertEquals(2, sent.size)
        handoff.stop()
        handoff.edges(edge(true))
        confirmFront()
        advance(30_000)
        assertEquals(2, sent.size)
    }

    @Test fun boundedRetriesAndFirstDesktopDeadline() {
        with(prepared()) {
            advance(8_000)
            repeat(3) {
                input = clock
                handoff.apps(listOf(app))
                advance(clock + 1_000)
            }
            confirmFront()
            assertEquals(3, kinds.count { it == "apps/list" })
            assertTrue(log.any { "limit-input" in it })
            assertFalse(kinds.contains("appWindows/raise"))
        }
        with(prepared()) {
            handoff.display(display(0), cfg)
            advance(180_001)
            handoff.display(display(), cfg)
            advance(190_000)
            assertTrue(sent.isEmpty())
        }
        with(prepared()) {
            advance(8_000)
            held = true
            advance(25_000)
            held = false
            input = clock
            advance(28_000)
            confirmFront()
            assertEquals(2, sent.size)
            assertTrue(log.any { "retry-expired" in it })
        }
    }

    @Test fun inputAtAnyReadStageDiscardsTheOldCandidate() {
        for (step in 0..3) with(prepared()) {
            advance(8_000)
            if (step >= 1) handoff.apps(listOf(app))
            if (step >= 2) handoff.windows(reply())
            if (step >= 3) handoff.apps(listOf(app))
            input = clock
            if (step % 2 == 0) handoff.apps(listOf(app)) else handoff.windows(reply())
            confirmFront()
            assertFalse(kinds.contains("appWindows/raise"))
            advance(9_000)
            confirmFront(other.copy(isFront = true), 63)
            assertEquals(1, kinds.count { it == "appWindows/raise" })
            assertEquals(63, sent.last().getInt("code"))
            assertEquals(1, kinds.count { it == "screenEdge/dock" })
        }
    }

    @Test fun oldFullScreenEdgeDoesNotConsumeLateDockOpportunity() = with(prepared()) {
        handoff.display(display(0), cfg)
        handoff.edges(edge(hide = true))
        advance(30_000)
        handoff.display(display(), cfg)
        advance(31_400)
        assertEquals(listOf("apps/list"), kinds)
        handoff.apps(emptyList())
        advance(31_565)
        handoff.edges(edge())
        advance(32_965)
        assertEquals(listOf("apps/list", "screenEdge/dock"), kinds)
    }

    @Test fun changedAppWindowOrEligibilityNeverTriggersAutomaticRaise() {
        for (case in 0..8) with(prepared()) {
            advance(8_000)
            handoff.apps(listOf(app))
            handoff.windows(reply())
            handoff.apps(if (case == 0) listOf(other.copy(isFront = true)) else listOf(app))
            when (case) {
                1 -> handoff.lock(true)
                2 -> handoff.display(display(0), cfg)
                3 -> handoff.windows(reply(list(window(), window(25).put("front", false))))
                4 -> handoff.windows(reply(list(window()).put("total", 2)))
                5 -> handoff.windows(reply(list(window(18))))
                6 -> handoff.windows(reply(list(window().put("title", "changed"))))
                7 -> handoff.windows(reply(list(window().put("minimized", true))))
                8 -> handoff.windows(reply(list(window().put("fullScreen", true))))
            }
            handoff.windows(reply())
            assertFalse("case=$case", kinds.contains("appWindows/raise"))
        }
    }

    @Test fun manualDockAllowsLaterDesktopSignalsAndWindowVerification() = with(prepared()) {
        handoff.display(display(0), cfg)
        advance(10_000)
        handoff.manualEdge()
        handoff.wallpaper(metadata(), cfg)
        handoff.edges(edge())
        advance(11_400)
        assertEquals(listOf("apps/list"), kinds)
        handoff.manualEdge()
        handoff.edges(edge(true))
        confirmFront()
        assertEquals("appWindows/raise", kinds.last())
        advance(60_000)
        assertFalse("screenEdge/dock" in kinds)
    }

    @Test fun manualDockAfterSendDoesNotCancelPendingWindowOrRepeatAction() = with(prepared()) {
        handoff.display(display(0), cfg)
        advance(40_000)
        handoff.display(display(), cfg)
        handoff.edges(edge())
        advance(40_500)
        assertEquals(listOf("screenEdge/dock"), kinds)
        advance(41_379)
        input = clock
        held = true
        handoff.manualEdge()
        advance(41_550)
        held = false
        input = clock
        advance(42_549)
        assertEquals(1, sent.size)
        advance(42_550)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        confirmFront()
        advance(60_000)
        assertFalse(log.any { "no-visible-report" in it })
        assertEquals(1, kinds.count { it == "screenEdge/dock" })
        assertEquals(1, kinds.count { it == "appWindows/raise" })
    }

    @Test fun manualDockTouchDuringQueryDiscardsCandidateAndRetriesAfterRelease() = with(prepared()) {
        advance(8_000)
        handoff.apps(listOf(app))
        handoff.windows(reply())
        held = true
        input = clock
        handoff.manualEdge()
        handoff.apps(listOf(app))
        handoff.windows(reply())
        advance(8_500)
        input = clock
        held = false
        advance(9_499)
        assertEquals(2, kinds.count { it == "apps/list" })
        advance(9_500)
        confirmFront(other.copy(isFront = true), 52)
        assertEquals(1, kinds.count { it == "appWindows/raise" })
        assertEquals(52, sent.last().getInt("code"))
    }

    @Test fun manualWindowEndsOnlyTheReaderAndIgnoresLateResponse() = with(prepared()) {
        handoff.edges(edge(true))
        advance(8_000)
        handoff.apps(listOf(app))
        handoff.manualWindow()
        handoff.windows(reply())
        confirmFront()
        handoff.edges(edge())
        advance(8_500)
        assertEquals(listOf("apps/list", "appWindows/list", "screenEdge/dock"), kinds)
    }

    @Test fun manualDockDoesNotCancelSelectedPickerRow() = with(prepared()) {
        handoff.openPicker()
        handoff.apps(listOf(app))
        handoff.windows(reply())
        handoff.choose(rows.single())
        handoff.closePicker()
        handoff.manualEdge()
        handoff.windows(reply())
        advance(20_000)
        assertEquals(listOf("apps/list", "appWindows/list", "appWindows/list", "appWindows/raise"), kinds)
    }

    @Test fun automaticDockRemainsBlockedByPickerOverlayUntilRelease() = with(prepared()) {
        held = true
        handoff.openPicker()
        advance(10_000)
        assertEquals(listOf("apps/list"), kinds)
        handoff.closePicker()
        held = false
        input = clock
        advance(10_299)
        assertEquals(1, sent.size)
        advance(10_300)
        assertEquals(listOf("apps/list", "screenEdge/dock"), kinds)
    }

    @Test fun cancellationStopsBothTimersAndLateReplies() {
        for (reason in listOf("screen-mode", "background", "size-changed", "controller-sandbox", "session")) with(prepared()) {
            advance(8_000)
            input = clock
            handoff.apps(listOf(app))
            handoff.stop(reason)
            advance(10_000)
            handoff.edges(edge())
            confirmFront()
            advance(100_000)
            assertEquals(2, sent.size)
            assertTrue(tasks.isEmpty())
            assertFalse(log.any { "no-visible-report" in it })
        }
    }

    @Test fun stoppedAutomaticRecoveryStillPermitsExplicitPicker() = with(prepared()) {
        handoff.stop()
        advance(20_000)
        assertTrue(sent.isEmpty())
        handoff.openPicker()
        handoff.apps(listOf(app))
        handoff.windows(reply())
        assertEquals(1, rows.size)
        handoff.lock(true)
        assertTrue(rows.isEmpty())
        assertFalse(reading)
        advance(30_000)
        assertEquals(listOf("apps/list", "appWindows/list"), kinds)
    }

    @Test fun partialOrStaleRepliesCannotActOnANewWriter() {
        val old = prepared()
        old.handoff.openPicker()
        old.handoff.apps(listOf(app, other))
        old.handoff.windows(reply())
        val stale = old.rows.single()
        old.handoff.stop()
        old.advance(15_000)
        assertTrue(old.rows.isEmpty())
        with(prepared()) {
            handoff.openPicker()
            handoff.apps(listOf(app))
            handoff.windows(reply())
            handoff.choose(stale)
            handoff.closePicker()
            advance(5_000)
            assertEquals(listOf("apps/list", "appWindows/list", "screenEdge/dock"), kinds)
        }
    }

    @Test fun rejectAmbiguousRowsInvalidIdsAndMalformedControls() {
        for (key in listOf("minimized", "elsewhere", "fullScreen")) {
            for (v in listOf(true, null, "false")) {
                val row = window().put(key, v)
                assertTrue(reply(list(row)).ordinary.isEmpty())
            }
        }
        for (key in listOf("id", "title", "minimized", "elsewhere", "fullScreen")) {
            assertTrue(reply(list(window().apply { remove(key) })).ordinary.isEmpty())
        }
        assertNull(AppWindowReply.parse(control(list(window(-1)))))
        assertEquals(24, reply(list(window().put("front", false))).unique?.id)
        assertNull(AppWindowReply.parse(control(list(window(), window()))))
        assertNull(AppWindowReply.parse(control(list(window(), bundle = ""))))
        assertNull(AppWindowReply.parse(control(list(window())).put("msg", "[]")))
        assertNull(AppWindowReply.parse(control(list(window())).put("kind", "raise")))
        assertTrue(reply(list(window()).put("reason", "accessibility")).ordinary.isEmpty())
    }

    @Test fun onlyCountEligibleRowsEvenWhenTheMacMarksFullscreenAsFront() = with(prepared()) {
        advance(8_000)
        val normal = window().put("front", false).put("title", "private title")
        val body = list(window(16).put("fullScreen", true), normal,
            window(18).put("minimized", true), window(19).put("elsewhere", true),
            window(20).apply { remove("fullScreen") })
        repeat(2) {
            handoff.apps(listOf(app))
            handoff.windows(reply(body))
        }
        assertEquals(24, sent.last().getInt("code"))
        assertEquals(1, kinds.count { it == "appWindows/raise" })
        assertTrue(log.any { "rows=5 ordinary=1 minimized=1 elsewhere=1 full=1 unknown=1" in it })
        assertFalse(log.any { "private title" in it || app.bundleId in it })
    }

    @Test fun neverGuessFromFrontFallbackOrAnIncompleteList() {
        for (body in listOf(list(window(), window(25).put("front", false)),
            list(window()).put("total", 13), list(window()).put("total", "1"),
            list(window()).put("reason", "screenRecording"),
            list(window(), window(25).apply { remove("minimized") }),
            list(window(), window(25).put("fullScreen", "false")))) with(prepared()) {
            advance(8_000)
            handoff.apps(listOf(app))
            handoff.windows(reply(body))
            confirmFront()
            advance(60_000)
            assertEquals(listOf("screenEdge/dock", "apps/list", "appWindows/list"), kinds)
        }
    }

    @Test fun blankFinderCanYieldToANewForegroundWithoutRaisingBackgroundApps() = with(prepared()) {
        val finder = MacAppItem("com.apple.finder", "Finder", isFront = true)
        advance(8_000)
        handoff.apps(listOf(finder, other))
        handoff.windows(reply(list(bundle = finder.bundleId)))
        advance(8_999)
        assertEquals(finder.bundleId, sent.last().getString("msg"))
        advance(9_000)
        confirmFront(other.copy(isFront = true), 71)
        assertEquals(71, sent.last().getInt("code"))
        assertEquals(1, kinds.count { it == "appWindows/raise" })
        assertTrue(log.any { "interrupted=empty" in it })
    }

    @Test fun noCandidateStopsWithinBudgetWithoutUnhidingAnotherApp() = with(prepared()) {
        repeat(3) {
            advance(8_000L + it * 1_000L)
            handoff.apps(listOf(app, other))
            handoff.windows(reply(list()))
        }
        advance(60_000)
        assertEquals(3, kinds.count { it == "apps/list" })
        assertTrue(sent.none { it.opt("msg") == other.bundleId })
        assertFalse("appWindows/raise" in kinds)
    }

    @Test fun test21InterruptedReadsResumeBeforeNextTapWithoutEarlyAction() = with(prepared()) {
        // Recorded Pad events relative to 10:57:00.671. Window contents are fixtures.
        advance(2_960); handoff.display(display(0), cfg)
        advance(14_706); handoff.display(display(), cfg)
        advance(14_905); handoff.edges(edge())
        advance(15_063); input = clock
        advance(15_406); handoff.edges(edge(true))
        advance(15_746); input = clock
        advance(16_746)
        assertEquals(listOf("screenEdge/dock", "apps/list"), kinds)
        advance(16_815); held = true
        advance(16_986); input = clock; held = false
        advance(17_049); handoff.apps(listOf(app))
        advance(17_457); handoff.display(display(0), cfg)
        advance(18_130); input = clock
        advance(18_875); handoff.display(display(), cfg)
        advance(19_375); assertEquals(2, kinds.count { it == "apps/list" })
        advance(19_664); handoff.apps(listOf(app))
        advance(19_747); held = true
        advance(19_826); handoff.windows(reply())
        advance(19_936); held = false; input = clock
        advance(20_534); held = true
        advance(20_711); held = false; input = clock
        advance(21_489); handoff.display(display(0), cfg)
        advance(25_687); input = clock
        advance(26_524); handoff.display(display(), cfg)
        advance(27_024)
        assertEquals(3, kinds.count { it == "apps/list" })
        // Simulate two pairs with the 289/162 ms delays measured in the final Test21 read.
        repeat(2) {
            advance(clock + 289); handoff.apps(listOf(app))
            advance(clock + 162); handoff.windows(reply(list(window(37), window(38).put("minimized", true))))
        }
        assertEquals(27_926, clock)
        assertEquals(37, sent.last().getInt("code"))
        assertTrue(clock < 28_066) // Next touch on Pad at 10:57:28.737
        assertEquals(1, kinds.count { it == "screenEdge/dock" })
        assertEquals(1, kinds.count { it == "appWindows/raise" })
    }

    @Test fun prefetchDoesNotWeakenStabilityOrInputChecks() {
        for (cancel in 0..5) with(prepared()) {
            advance(8_000); input = clock; handoff.apps(listOf(app))
            handoff.display(display(0), cfg)
            advance(10_000); handoff.display(display(), cfg)
            advance(10_500); confirmFront()
            advance(11_399)
            assertFalse("appWindows/raise" in kinds)
            when (cancel) {
                1 -> input = clock
                2 -> handoff.lock(true)
                3 -> handoff.display(display(0), cfg)
                4 -> handoff.manualWindow()
                5 -> handoff.stop()
            }
            advance(11_400)
            assertEquals(cancel == 0, "appWindows/raise" in kinds)
        }
    }

    @Test fun hostRaiseFailureOnlyMatchesLastIssuedTargetAndNeverRepeats() = with(prepared()) {
        advance(8_000)
        confirmFront()
        val failure = JSONObject().put("t", "appWindows").put("kind", "raiseFailed")
            .put("msg", app.bundleId).put("code", 78)
        handoff.raiseFailed(failure)
        handoff.raiseFailed(failure.put("code", 24).put("msg", other.bundleId))
        assertFalse(log.any { "raiseFailed" in it })
        repeat(2) { handoff.raiseFailed(failure.put("msg", app.bundleId)) }
        advance(20_000)
        assertEquals(1, log.count { "raiseFailed" in it })
        assertEquals(1, kinds.count { it == "appWindows/raise" })
    }

    @Test fun test22FrozenReturnDoesNotStartWindowQueriesOrRepeatDock() = with(prepared()) {
        // Times relative to video ready at Pad 11:44:25.370. The last frame
        // time here is a simulated bound, not a recovered per-frame timestamp.
        assertTrue(handoff.deferAppWarmup())
        advance(348); handoff.edges(edge(true))
        advance(3_332); handoff.edges(edge(true))
        advance(3_591); handoff.display(display(0), cfg)
        advance(3_930); handoff.display(display(), cfg)
        lastVideo = 4_250L
        advance(8_000)
        assertTrue(log.any { "waiting for post-switch frame" in it })
        assertTrue(sent.isEmpty())
        advance(12_000)
        assertTrue(log.any { "no-post-switch-frame" in it })
        confirmFront()
        advance(60_000)
        assertTrue(sent.isEmpty())
    }

    @Test fun delayedVideoResumesOneFreshSelectionAndDockKeepsItsDeadline() = with(prepared()) {
        assertTrue(handoff.deferAppWarmup())
        advance(3_000); handoff.display(display(0), cfg)
        advance(6_500); handoff.display(display(), cfg)
        handoff.edges(edge())
        lastVideo = 6_999L
        advance(8_000)
        assertEquals(listOf("screenEdge/dock"), kinds)
        handoff.edges(edge(true))
        advance(8_610); lastVideo = clock
        advance(9_499)
        assertEquals(1, sent.size)
        advance(9_500); confirmFront()
        advance(30_000)
        assertEquals(listOf("screenEdge/dock", "apps/list", "appWindows/list", "apps/list",
            "appWindows/list", "appWindows/raise"), kinds)
    }

    @Test fun test22ClicksAfterDockTakePrecedenceOverAutomaticRaise() = with(prepared()) {
        // Relative to Pad 11:46:02.903. Only Lift-confirmed remote clicks become
        // pointer downs. The first three surface contacts are not Mac clicks.
        assertTrue(handoff.deferAppWarmup())
        advance(816); handoff.edges(edge(true))
        for (up in listOf(3_679L, 4_679L, 5_721L)) { advance(up); input = clock }
        advance(6_376); held = true; handoff.pointerDown()
        advance(6_463); held = false; input = clock
        advance(7_166); held = true; handoff.pointerDown()
        advance(7_264); held = false; input = clock
        advance(8_269)
        assertTrue(sent.isEmpty())
        advance(9_500); handoff.onHostReply()
        handoff.apps(listOf(app))
        advance(10_319); handoff.pointerDown()
        confirmFront()
        advance(25_000)
        assertEquals(listOf("apps/list"), kinds) // one toolbar refresh only
        assertEquals(1, log.count { "finished=pointer-down" in it })
        assertFalse(log.any { "query=FRONT" in it })
    }

    @Test fun pointerDownRetiresEveryAutoStageButCannotCancelDockOrManualChoice() {
        for (step in 0..4) with(prepared()) {
            handoff.edges(edge(true))
            if (step > 0) advance(8_000)
            if (step >= 2) handoff.apps(listOf(app))
            if (step >= 3) handoff.windows(reply())
            if (step >= 4) handoff.apps(listOf(app))
            handoff.pointerDown()
            handoff.windows(reply())
            confirmFront()
            handoff.edges(edge())
            advance(10_000)
            assertEquals(1, kinds.count { it == "screenEdge/dock" })
            assertFalse("appWindows/raise" in kinds)
            handoff.openPicker()
            handoff.apps(listOf(other))
            handoff.windows(reply(list(window(32), bundle = other.bundleId)))
            handoff.choose(rows.single())
            handoff.pointerDown()
            handoff.windows(reply(list(window(32), bundle = other.bundleId)))
            assertEquals("appWindows/raise", kinds.last())
            assertEquals(32, sent.last().getInt("code"))
        }
    }

    @Test fun fullScreenClickAndSurfaceContactsDoNotCancelLaterOrdinaryDesktop() = with(prepared()) {
        handoff.display(display(0), cfg)
        advance(10_000); handoff.pointerDown()
        advance(12_000); handoff.display(display(), cfg)
        advance(13_400); confirmFront()
        assertEquals(1, kinds.count { it == "appWindows/raise" })
    }

    @Test fun clickAfterRequestPreservesFailureAndNeverActivatesOrRetries() = with(prepared()) {
        advance(8_000); confirmFront()
        advance(9_244); input = clock; handoff.pointerDown()
        advance(11_588)
        handoff.raiseFailed(JSONObject().put("msg", app.bundleId).put("code", 24))
        assertTrue(log.any { "elapsedMs=3588 inputChanged=true" in it })
        advance(60_000)
        assertEquals(1, kinds.count { it == "appWindows/raise" })
        assertFalse("apps/activate" in kinds)
        assertFalse("windows/bring" in kinds)
    }

    @Test fun appWarmupIsCoalescedAndCannotOutliveManualChoiceOrDisconnect() {
        for (case in 0..6) with(prepared()) {
            assertTrue(handoff.deferAppWarmup())
            assertTrue(handoff.deferAppWarmup())
            handoff.edges(edge(true))
            advance(1_000)
            when (case) {
                0 -> handoff.stop()
                1 -> handoff.lock(true)
                2 -> handoff.manualWindow()
                3 -> handoff.openPicker()
                4 -> handoff.display(display(0), cfg)
                5 -> { handoff.display(display(0), cfg); lastVideo = 1_010L }
                6 -> { advance(8_000); confirmFront() }
            }
            advance(20_000)
            repeat(2) { handoff.onHostReply() }
            assertEquals("case=$case", when (case) { 3, 4 -> 1; 6 -> 2; else -> 0 },
                kinds.count { it == "apps/list" })
            assertEquals(if (case == 6) 1 else 0, kinds.count { it == "appWindows/raise" })
            assertTrue(tasks.none { it.job.isActive })
        }
        with(prepared()) {
            handoff.host("0.9.32", "")
            assertFalse(handoff.deferAppWarmup())
        }
    }

    @Test fun slowFirstFrameOrTemporaryStallCanRecoverToolbarWithoutRevivingRaise() = with(Trial()) {
        handoff.host("0.9.35", "3497")
        handoff.lock(false)
        handoff.display(display(0), cfg)
        assertTrue(handoff.deferAppWarmup())
        advance(12_000); handoff.onHostReply()
        handoff.ready()
        advance(15_000); handoff.display(display(), cfg)
        lastVideo = 15_010L
        advance(22_000); handoff.onHostReply()
        assertTrue(sent.isEmpty())
        lastVideo = 22_100L
        advance(22_120); handoff.onHostReply()
        advance(25_000); handoff.onHostReply()
        confirmFront()
        assertEquals(listOf("apps/list"), kinds)
        assertTrue(log.any { "no-post-switch-frame" in it })
    }

    @Test fun pickerSerializesAndRechecksExactUserChoiceWithoutBulkBring() = with(prepared()) {
        handoff.openPicker()
        assertTrue(reading)
        handoff.apps(listOf(app, app, other))
        handoff.windows(reply(list(window(), window(25).put("minimized", true))))
        advance(100)
        assertEquals(other.bundleId, sent.last().getString("msg"))
        handoff.windows(reply(list(window(26), bundle = other.bundleId)))
        advance(200)
        assertFalse(reading)
        val selected = rows.last()
        assertEquals(2, rows.size)
        handoff.choose(selected)
        handoff.closePicker()
        assertTrue(rows.isEmpty())
        handoff.windows(reply(list(window(26), bundle = other.bundleId)))
        assertEquals(26, sent.last().getInt("code"))
        assertEquals(other.bundleId, sent.last().getString("msg"))
        advance(20_000)
        assertEquals(listOf("apps/list", "appWindows/list", "appWindows/list", "appWindows/list", "appWindows/raise", "screenEdge/dock"), kinds)
    }

    @Test fun staleChoiceAndChangedWindowNeverFallBackToBulk() = with(prepared()) {
        repeat(2) {
            handoff.openPicker()
            handoff.apps(listOf(app))
            handoff.windows(reply())
            val old = rows.single()
            if (it == 0) {
                handoff.closePicker()
                handoff.choose(old)
            } else {
                handoff.choose(old)
                handoff.windows(reply(list(window().put("title", "Another"))))
            }
        }
        advance(20_000)
        assertEquals(5, kinds.count { it.endsWith("/list") })
        assertEquals(1, kinds.count { it == "screenEdge/dock" })
        assertEquals(6, sent.size)
    }
}
