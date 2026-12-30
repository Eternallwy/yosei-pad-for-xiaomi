package app.yosei.pad.protocol

import kotlinx.coroutines.Job
import org.json.JSONObject

/**
 * One authenticated desktop writer. All events, including delayed callbacks, run under
 * the session lock. The writer, not the clock, identifies the connection. No monitor
 * on the frame/input paths. The delay values are client policy, not host acknowledgements.
 */
internal class InitialDesktopHandoff(
    private val now: () -> Long,
    private val lastInput: () -> Long,
    private val inputBusy: () -> Boolean,
    private val schedule: (Long, () -> Unit) -> Job,
    private val send: (JSONObject) -> Boolean,
    publish: (List<MacWindowItem>) -> Unit,
    busy: (Boolean) -> Unit,
    private val trace: (String) -> Unit,
    private val lastVideoAt: () -> Long
) {
    private enum class Dock { WAIT, SENT, DONE }
    private enum class Window { WAIT, FRONT, FIRST, CONFIRM, VERIFY, SETTLING, DONE }

    private var dock = Dock.WAIT
    private var window = Window.WAIT
    private var wakeup: Job? = null
    private var dockTimer: Job? = null
    private var queryTimer: Job? = null
    private var versionOK = false
    private var unlocked = false
    private var videoAt: Long? = null
    private var desktopAt: Long? = null
    private var zeroMenu = false
    private var wallpaperAt: Long? = null
    private var wallpaperSpace: String? = null
    private var desktopEdgeAt: Long? = null
    private var dockMissingAt: Long? = null
    private var dockTransitionSeen = false
    private var dockVisible: Boolean? = null
    private var canHide: Boolean? = null
    private var rounds = 0
    private var firstQueryAt = 0L
    private var queryInput = Long.MIN_VALUE
    private var retryAt = 0L
    private var bundle: String? = null
    private var candidate: MacWindowItem? = null
    private data class Issued(val bundle: String, val id: Int, val time: Long, val input: Long)
    private var pendingRaise: Issued? = null
    private var toolbarPending = false
    private var sawFullScreen = false
    private var waitedForFrame = false
    private val picker = MacWindowPicker(schedule, send, publish, busy, trace)

    val supported get() = versionOK
    private val done get() = dock == Dock.DONE && window == Window.DONE
    private val reading get() = window != Window.WAIT && window != Window.DONE

    fun host(version: String, build: String) {
        versionOK = version == "0.9.35" && (build.isBlank() || build == "3497")
        if (!versionOK) return stop("host")
        if (!done) trace("host supported buildReported=${build.isNotBlank()}")
        reconsider()
    }

    fun lock(locked: Boolean?) {
        if (locked != false && unlocked) stop("lock")
        unlocked = locked == false
        reconsider()
    }

    fun ready() {
        if (videoAt == null) {
            videoAt = now()
            if (!done) trace("video ready unlocked=$unlocked desktop=${desktopAt != null} edgeKnown=${canHide != null}")
        }
        reconsider()
    }

    fun display(report: JSONObject, cfg: DisplayConfig) {
        if (done) return
        val matches = report.opt("w") == cfg.widthPoints && report.opt("h") == cfg.heightPoints &&
            report.opt("scale") == cfg.scale.toInt()
        val mb = (report.opt("mb") as? Number)?.toDouble()
        val normal = matches && mb != null && mb.isFinite() && mb > 0.0
        // Only a real zero on this canvas permits corroboration. Unknown, invalid
        // and different-size reports must never be promoted by later edge events.
        zeroMenu = matches && mb == 0.0
        if (zeroMenu) sawFullScreen = true
        wallpaperAt = null
        wallpaperSpace = null
        desktopEdgeAt = null
        // 3497 sends changes, not periodic snapshots. Accept an edge report before the
        // first matching display, but never carry a missing Dock across a Space change.
        if (!normal) {
            dockTransitionSeen = true
            dockMissingAt = null
        }
        updateDesktop(normal, "display")
    }

    fun wallpaper(event: WallpaperProtocol.Event?, cfg: DisplayConfig) {
        if (done || !zeroMenu) return
        if (event !is WallpaperProtocol.Metadata) return wallpaper(false)
        // 3497 can announce several shapes for one Space. An alternate thumbnail
        // is not a clear. A different Space cannot inherit a previous edge.
        if (wallpaperAt != null && event.space != wallpaperSpace) wallpaper(false)
        if (event.width == cfg.widthPoints && event.height == cfg.heightPoints) {
            wallpaperSpace = event.space
            wallpaper(true)
        }
    }

    // 3497 normally clears metadata on a full-screen Space, but can also clear
    // it for a desktop with no still. Do not overrule a positive display.mb.
    private fun wallpaper(selected: Boolean) {
        if (done || !zeroMenu) return
        if (selected) {
            wallpaperAt = now()
        } else {
            wallpaperAt = null
            wallpaperSpace = null
            desktopEdgeAt = null
            dockMissingAt = null
        }
        corroborateDesktop()
    }

    private fun corroborateDesktop() {
        // onWallpaperMeta can arrive asynchronously. Match it to an independent
        // non-hideable edge report from this Space, in either order. Once paired,
        // repeated snapshots do not restart the timer or require a heartbeat.
        val meta = wallpaperAt
        val edge = desktopEdgeAt
        val paired = meta != null && edge != null &&
            (desktopAt != null || kotlin.math.abs(meta - edge) <= PAIR_INTERVAL)
        updateDesktop(paired, "wallpaper+edge")
    }

    private fun updateDesktop(normal: Boolean, source: String) {
        if ((desktopAt != null) == normal) {
            reconsider()
            return
        }
        desktopAt = if (normal) now() else null
        waitedForFrame = false
        trace("ordinary display=$normal source=$source")
        if (!normal) {
            cancelWakeup()
            if (reading) retryWindow("desktop-changed")
        }
        reconsider()
    }

    fun edges(state: JSONObject?) {
        // A manual Dock action ends only the automatic Dock command. Continue
        // observing Space changes for the window reader and its pending replies.
        if (done) return
        dockVisible = state?.opt("dockVisible") as? Boolean
        canHide = state?.opt("dockCanHide") as? Boolean
        if (dockVisible == false && canHide == false) {
            if (dockMissingAt == null) dockMissingAt = now()
        } else dockMissingAt = null
        trace("dock visible=$dockVisible canHide=$canHide phase=$dock")
        if (dock == Dock.SENT && dockVisible == true) finishDock("visible after edgeTap")
        if (zeroMenu) {
            desktopEdgeAt = if (canHide == false) now() else null
            corroborateDesktop()
        } else reconsider()
    }

    private fun cancelWakeup() {
        wakeup?.cancel()
        wakeup = null
    }

    // One wakeup for the earliest pending check. No touch event creates a Job.
    // A waiting window retry cannot delay the Dock or require a Dock acknowledgement.
    private fun reconsider() {
        cancelWakeup()
        if (!versionOK || !unlocked || done) return
        val start = videoAt ?: return
        val desktop = desktopAt ?: return
        val at = now()
        if (at - start >= START_WINDOW) return stopAuto("expired")
        // A full-screen canHide=true sample outlasted the menu-bar
        // change by 1,565 ms. A stale visible/hideable sample is not terminal.
        val missing = if (dock == Dock.WAIT) dockMissingAt else null
        val checkWindow = window == Window.WAIT
        if (missing == null && !checkWindow) return

        val input = lastInput()
        val idleFrom = if (inputBusy()) at else input
        // A short Dock idle period must never start a window query early, or make
        // the Dock wait for the window retry. Both deadlines share just the timer.
        val dockDue = if (missing != null) {
            val grace = if (dockTransitionSeen) NATIVE_GRACE else DOCK_GRACE
            // Ordinary-looking metadata can flash briefly between two Spaces.
            val settle = if (zeroMenu) SETTLE else DOCK_SETTLE
            maxOf(start + grace, maxOf(desktop, missing) + settle, idleFrom + DOCK_IDLE)
        } else Long.MAX_VALUE
        val windowDue = if (checkWindow) {
            // On retry overlap reads with settling after an explicit menu return.
            // Never shorten the stability barrier for raise or inferred desktops.
            val readDelay = if (rounds > 0 && !zeroMenu) READ_SETTLE else SETTLE
            maxOf(start + NATIVE_GRACE, desktop + readDelay, maxOf(retryAt, idleFrom + IDLE))
        } else Long.MAX_VALUE
        val due = minOf(dockDue, windowDue)
        if (due > at) {
            wakeup = schedule(minOf(due, start + START_WINDOW) - at) {
                wakeup = null
                reconsider()
            }
            return
        }
        if (inputBusy() || input != lastInput()) {
            wakeup = schedule(if (missing != null) DOCK_IDLE else IDLE) { wakeup = null; reconsider() }
            return
        }
        if (dockDue <= at) attemptDock(at - start, at - desktop)
        if (windowDue <= at) beginWindow(input)
        if ((missing != null && dock == Dock.WAIT) || (checkWindow && window == Window.WAIT)) reconsider()
    }

    private fun attemptDock(videoMs: Long, desktopMs: Long) {
        if (canHide != false || dockVisible != false) return
        // 3497 rechecks whether handoff is needed. Never use reveal or toggle here.
        val queued = send(YoseiWire.buildScreenEdgeControl("dock", "edgeTap"))
        trace("dock edgeTap queued=$queued videoMs=$videoMs desktopMs=$desktopMs transition=$dockTransitionSeen")
        if (!queued) return finishDock("not-queued")
        dock = Dock.SENT
        dockTimer = schedule(4_000L) { finishDock("no-visible-report") }
    }

    private fun finishDock(reason: String) {
        dockTimer?.cancel()
        dockTimer = null
        dock = Dock.DONE
        trace("dock $reason")
    }

    // Mac 3497 starts HandOff independently after verifying its curtains. The
    // regular startup apps/list otherwise overlaps its native full-screen moves.
    // Coalesce with the first real list. Keep the toolbar populated if the user
    // takes over or stays in full screen. Explicit picker requests never wait.
    fun deferAppWarmup(): Boolean {
        if (!versionOK || !unlocked || window != Window.WAIT) return false
        if (!toolbarPending) trace("window deferring startup app list")
        toolbarPending = true
        return true
    }

    // Reuse the existing session heartbeat. A slow first frame must not lose
    // the refresh, nor can a timer generate traffic while the host is stuck.
    fun onHostReply() {
        if (!toolbarPending || !unlocked || !versionOK) return
        val start = videoAt ?: return
        val at = now()
        if (at - start < NATIVE_GRACE || inputBusy() || lastInput() > at - IDLE) return
        if (window != Window.DONE && desktopAt != null) return
        if (lastVideoAt() < start + NATIVE_GRACE) return
        if (send(YoseiWire.buildAppsListControl())) {
            toolbarPending = false
            // A later ordinary desktop must not reuse a toolbar reply as a selection.
            retryAt = maxOf(retryAt, at + READ_TIMEOUT)
            trace("window toolbar refresh queued=true")
        }
    }

    private fun beginWindow(input: Long) {
        val desktop = desktopAt ?: return
        // The macOS menu bar can return before the new Space produces video.
        // Don't send work into that gap. The Dock and explicit actions keep their
        // own timing. An idle picture is not proof of a WindowServer failure.
        if (sawFullScreen && lastVideoAt() < desktop + READ_SETTLE) {
            if (waitedForFrame) return finishWindow("no-post-switch-frame")
            waitedForFrame = true
            retryAt = now() + READ_TIMEOUT
            trace("window waiting for post-switch frame")
            return
        }
        toolbarPending = false
        if (rounds == 0) firstQueryAt = now()
        if (now() - firstQueryAt >= RETRY_WINDOW) return finishWindow("retry-expired")
        ++rounds
        queryInput = input
        ask(Window.FRONT, YoseiWire.buildAppsListControl())
    }

    private fun ask(step: Window, control: JSONObject) {
        queryTimer?.cancel()
        window = step
        if (!validQuery()) return
        val queued = send(control)
        trace("window round=$rounds query=$step queued=$queued")
        if (!queued) return finishWindow("query-not-queued")
        queryTimer = schedule(READ_TIMEOUT) {
            if (validQuery()) finishWindow("timeout-$step")
        }
    }

    private fun validQuery(): Boolean {
        val at = now()
        if (at - (videoAt ?: return false) >= START_WINDOW || at - firstQueryAt >= RETRY_WINDOW) {
            finishWindow("expired")
            return false
        }
        if (inputBusy() || lastInput() != queryInput) {
            retryWindow("input")
            return false
        }
        return true
    }

    private fun clearQuery() {
        queryTimer?.cancel()
        queryTimer = null
        candidate = null
        bundle = null
    }

    private fun retryWindow(reason: String) {
        if (rounds >= MAX_ROUNDS) return finishWindow("limit-$reason")
        trace("window interrupted=$reason step=$window round=$rounds")
        clearQuery()
        window = Window.WAIT
        // No request ID in the host's list response. Discard stale candidates,
        // leave a quiet gap, and require a fresh app + window pair twice.
        retryAt = now() + IDLE
        reconsider()
    }

    private fun finishWindow(reason: String) {
        clearQuery()
        window = Window.DONE
        trace("window finished=$reason rounds=$rounds")
    }

    fun apps(apps: List<MacAppItem>) {
        if (!versionOK || !unlocked) return
        toolbarPending = false
        picker.apps(apps)
        if (!reading || !validQuery()) return
        val front = apps.singleOrNull { it.isFront }?.bundleId?.takeIf(::validBundle)
            ?: return finishWindow("no-unique-app")
        if (bundle != null && bundle != front) return finishWindow("front-changed")
        when (window) {
            Window.FRONT -> {
                trace("window foreground desktopOwner=${front == "com.apple.finder"}")
                bundle = front
                ask(Window.FIRST, YoseiWire.buildAppWindowsListControl(front))
            }
            Window.CONFIRM -> ask(Window.VERIFY, YoseiWire.buildAppWindowsListControl(front))
            else -> Unit
        }
    }

    fun windows(reply: AppWindowReply) {
        if (!versionOK || !unlocked) return
        picker.windows(reply)
        if (reply.bundle != bundle || (window != Window.FIRST && window != Window.VERIFY)) return
        if (!validQuery()) return
        trace("window check=$window ${reply.summary}")
        if (!reply.complete) return finishWindow("incomplete-list")
        // During native Space handoff the front app can briefly have no AX windows.
        // Restart only an empty initial read. Never re-target a failed verification.
        if (window == Window.FIRST && reply.ordinary.isEmpty()) return retryWindow("empty")
        val item = reply.unique ?: return finishWindow("no-unique-ordinary-window")
        if (window == Window.FIRST) {
            candidate = item
            ask(Window.CONFIRM, YoseiWire.buildAppsListControl())
            return
        }
        // The list has no display ID. A different ID, title or eligibility may
        // indicate a new user choice. Never guess, activate the app or bulk bring.
        if (candidate != item) return finishWindow("window-changed")
        queryTimer?.cancel()
        window = Window.SETTLING
        val wait = (desktopAt ?: return finishWindow("desktop-lost")) + SETTLE - now()
        if (wait > 0) queryTimer = schedule(wait) { raiseVerified(item) }
        else raiseVerified(item)
    }

    private fun raiseVerified(item: MacWindowItem) {
        if (window != Window.SETTLING || candidate != item || !validQuery()) return
        val queued = send(YoseiWire.buildActivateWindowControl(item.id, item.bundleId))
        if (queued) pendingRaise = Issued(item.bundleId, item.id, now(), queryInput)
        trace("front window verified frontFlag=${item.front} raiseQueued=$queued")
        finishWindow(if (queued) "raise-queued" else "raise-not-queued")
    }

    // 3497 reports a negative result only. No timeout or list row can prove
    // which display the window landed on. Never retry an issued raise.
    fun raiseFailed(control: JSONObject) {
        val pending = pendingRaise ?: return
        if (control.opt("msg") != pending.bundle || control.opt("code") != pending.id) return
        pendingRaise = null
        trace("window raiseFailed host=true elapsedMs=${now() - pending.time} " +
            "inputChanged=${inputBusy() || lastInput() != pending.input}")
    }

    // A primary/secondary button down can change the Mac's focus. A local
    // ACTION_DOWN, hover or Space swipe alone is not a remote click. 3497 does
    // not send Dock geometry, so do not guess from coordinates. Leave a pending
    // host failure observable, and never cancel a manual picker selection here.
    fun pointerDown() {
        if (videoAt == null || desktopAt == null || window == Window.DONE) return
        finishWindow("pointer-down")
        reconsider()
    }

    fun manualEdge() {
        if (dock == Dock.DONE) return
        finishDock("manual")
        reconsider()
    }

    private fun stopWindowAuto(reason: String) {
        toolbarPending = false
        pendingRaise = null
        if (window == Window.DONE) return
        finishWindow(reason)
        reconsider()
    }

    fun manualWindow() {
        stopWindowAuto("manual-window")
        picker.close()
    }

    fun openPicker() {
        stopWindowAuto("manual-picker")
        trace("picker requested unlocked=$unlocked")
        if (versionOK && unlocked) picker.open()
    }

    fun closePicker() = picker.dismiss()
    fun choose(item: MacWindowItem) = picker.choose(item)

    fun stop(reason: String = "session") {
        toolbarPending = false
        pendingRaise = null
        stopAuto(reason)
        picker.close()
    }

    private fun stopAuto(reason: String) {
        cancelWakeup()
        if (dock != Dock.DONE) finishDock(reason)
        if (window != Window.DONE) finishWindow(reason)
    }

    companion object {
        // The initial ordinary-looking Space lasted up to 3.882 s before the
        // first full-screen move. A second move ended as late as 7.842 s.
        private const val DOCK_GRACE = 4_500L
        private const val DOCK_SETTLE = 500L
        private const val DOCK_IDLE = 300L
        // Client policy. The reported edge state trailed a desktop change by up to 1,565 ms.
        private const val PAIR_INTERVAL = 2_000L
        private const val NATIVE_GRACE = 8_000L
        private const val READ_SETTLE = 500L
        private const val SETTLE = 1_400L
        private const val MAX_ROUNDS = 3
        private const val RETRY_WINDOW = 15_000L
        private const val READ_TIMEOUT = 1_500L
        private const val IDLE = 1_000L
        private const val START_WINDOW = 180_000L

        fun accepts(cfg: DisplayConfig) = cfg.sessionMode == SessionMode.DESKTOP && !cfg.beside

        // 3497 compares exact space-delimited tokens (0x330f24, 0x57ce04).
        // Preserve every legacy comma-delimited capability, including the final windows/1.
        fun advertise(hello: JSONObject) {
            if (hello.optString("t") != "hello" || hello.opt("beside") != false) return
            val knows = hello.getString("knows")
            val separator = if (knows == YoseiWire.FULL_CAPABILITIES) ", " else " "
            hello.put("knows", knows + separator + "screenEdgeState")
        }
    }
}
