package app.yosei.pad.protocol

import kotlinx.coroutines.Job
import org.json.JSONObject

internal fun validBundle(bundle: String) =
    bundle.isNotBlank() && bundle.length <= 255 && bundle.none { it.isWhitespace() || it.isISOControl() }

/** Mac 3497 AppWindowList (0x790de8). Control.msg contains an object, not the legacy array. */
internal class AppWindowReply private constructor(
    val bundle: String,
    val ordinary: List<MacWindowItem>,
    val complete: Boolean,
    val summary: String
) {
    // 3497 sets front on the AX main row or falls back to the first available row.
    // It cannot disambiguate siblings. Count eligible rows, not every returned row.
    val unique get() = if (complete) ordinary.singleOrNull() else null

    companion object {
        fun parse(control: JSONObject): AppWindowReply? {
            if (control.opt("t") != "appWindows" || control.opt("kind") != "list") return null
            val raw = control.opt("msg") as? String ?: return null
            if (raw.length !in 1..131_072) return null
            val body = try { JSONObject(raw) } catch (_: org.json.JSONException) { return null }
            val bundle = body.opt("bundle") as? String ?: return null
            if (!validBundle(bundle)) return null
            val entries = body.optJSONArray("windows") ?: return null
            if (entries.length() > 12) return null
            val result = mutableListOf<MacWindowItem>()
            val seen = mutableSetOf<Int>()
            val denied = !body.isNull("reason")
            val partial = !body.isNull("total") && body.opt("total") != entries.length()
            var minimized = 0
            var elsewhere = 0
            var full = 0
            var unknown = 0
            var invalid = 0
            if (!denied) {
                for (i in 0 until entries.length()) {
                    val row = entries.optJSONObject(i)
                    val id = row?.opt("id") as? Int
                    if (row == null || id == null) {
                        invalid++
                        continue
                    }
                    if (id <= 0 || !seen.add(id)) return null
                    val title = row.opt("title") as? String
                    val front = row.opt("front") as? Boolean
                    val mini = row.opt("minimized") as? Boolean
                    val away = row.opt("elsewhere") as? Boolean
                    val fullscreen = row.opt("fullScreen")
                    // AX rows may be on either display. ServerWindow-only rows can
                    // omit fullScreen. Never coerce a missing flag to false.
                    when {
                        title == null || front == null || mini == null || away == null -> invalid++
                        mini -> minimized++
                        away -> elsewhere++
                        fullscreen == true -> full++
                        row.isNull("fullScreen") -> unknown++
                        fullscreen != false -> invalid++
                        else -> result += MacWindowItem(id, title.take(256), bundle, front = front, targeted = true)
                    }
                }
            }
            val summary = "rows=${entries.length()} ordinary=${result.size} minimized=$minimized " +
                "elsewhere=$elsewhere full=$full unknown=$unknown invalid=$invalid partial=$partial denied=$denied"
            return AppWindowReply(bundle, result, !denied && !partial && invalid == 0, summary)
        }
    }
}

/** Only the user's existing picker requests background apps. At most one query in flight. */
internal class MacWindowPicker(
    private val schedule: (Long, () -> Unit) -> Job,
    private val send: (JSONObject) -> Boolean,
    private val publish: (List<MacWindowItem>) -> Unit,
    private val busy: (Boolean) -> Unit,
    private val trace: (String) -> Unit
) {
    private var waitingApps = false
    private var expected: String? = null
    private val queue = ArrayDeque<String>()
    private val rows = mutableListOf<MacWindowItem>()
    private var timer: Job? = null
    private var choice: MacWindowItem? = null

    fun open() {
        close()
        waitingApps = send(YoseiWire.buildAppsListControl())
        busy(waitingApps)
        if (waitingApps) timer = schedule(2_500L) { close() }
    }

    fun apps(list: List<MacAppItem>) {
        if (!waitingApps) return
        waitingApps = false
        timer?.cancel()
        queue.addAll(list.asSequence().map { it.bundleId }.filter(::validBundle).distinct().take(32).toList())
        next()
    }

    private fun next() {
        val bundle = queue.removeFirstOrNull()
        if (bundle == null) {
            busy(false)
            trace("picker ordinary=${rows.size}")
            return
        }
        if (!send(YoseiWire.buildAppWindowsListControl(bundle))) {
            busy(false)
            return
        }
        expected = bundle
        timer = schedule(1_200L) {
            expected = null
            next()
        }
    }

    fun windows(reply: AppWindowReply) {
        if (reply.bundle != expected) return
        timer?.cancel()
        expected = null
        val selected = choice
        if (selected != null) {
            choice = null
            val match = reply.ordinary.any { it.id == selected.id && it.title == selected.title }
            val sent = match && send(YoseiWire.buildActivateWindowControl(selected.id, selected.bundleId))
            trace("picker rechecked=$match raiseQueued=$sent")
            return
        }
        if (reply.ordinary.isNotEmpty()) {
            rows.addAll(reply.ordinary)
            publish(rows.toList())
        }
        timer = schedule(100L) { next() }
    }

    // Never trust a stale Compose row after reconnect. Recheck against the same app
    // before raising since the user can keep this sheet open while windows change.
    fun choose(item: MacWindowItem) {
        if (rows.none { it === item }) return
        close()
        if (!send(YoseiWire.buildAppWindowsListControl(item.bundleId))) return
        choice = item
        expected = item.bundleId
        timer = schedule(2_000L) { close() }
    }

    fun dismiss() {
        if (choice == null) close()
    }

    fun close() {
        busy(false)
        timer?.cancel()
        timer = null
        waitingApps = false
        choice = null
        expected = null
        queue.clear()
        if (rows.isNotEmpty()) {
            rows.clear()
            publish(emptyList())
        }
    }
}
