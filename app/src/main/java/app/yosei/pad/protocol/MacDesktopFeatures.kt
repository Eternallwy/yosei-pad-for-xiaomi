package app.yosei.pad.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

enum class PolicyResult { IDLE, WAITING, CONFIRMED, DIFFERENT, TIMEOUT, NOT_SENT }

data class MacDesktopState(
    val generation: Long = -1,
    val pictureKey: String = "",
    val display: PictureDisplay? = null,
    val supportsPicture: Boolean? = null,
    val power: MacPowerStatus = MacPowerStatus(),
    val policy: DisconnectLockPolicy? = null,
    val result: PolicyResult = PolicyResult.IDLE,
    val framePresented: Boolean = false,
    val supportsRefresh: Boolean = false
)

/** Session-owned. All writes use the same lock and generation as the authenticated writer. */
class MacDesktopFeatures internal constructor(
    private val lock: Any,
    private val scope: CoroutineScope,
    cacheRoot: () -> File,
    previewsEnabled: Boolean,
    private val trace: (String) -> Unit = {},
    importRoot: () -> File? = { null },
    private val send: (Long, JSONObject) -> Boolean
) {
    private val current = MutableStateFlow(MacDesktopState())
    val state = current.asStateFlow()
    internal val wallpaper = SessionWallpaper(
        lock, scope, cacheRoot, previewsEnabled, trace, send, ::decodeWallpaperBitmap,
        importRoot = importRoot, watchUploads = true
    )
    private var pending: DisconnectLockPolicy? = null
    private var timer: Job? = null

    internal fun start(gen: Long, mac: String) = synchronized(lock) {
        reset()
        current.value = MacDesktopState(generation = gen, pictureKey = mac)
        wallpaper.start(gen, mac)
    }

    // A matching timestamp on the live TextureView, never the startup UI timeout.
    internal fun framePresented(gen: Long) = synchronized(lock) {
        val old = current.value
        if (gen >= 0 && old.generation == gen && !old.framePresented) {
            current.value = old.copy(framePresented = true)
        }
    }

    internal fun pictureVersion(gen: Long, supported: Boolean, refresh: Boolean) = synchronized(lock) {
        val old = current.value
        if (gen == old.generation) current.value = old.copy(supportsPicture = supported, supportsRefresh = refresh)
    }

    internal fun reset() = synchronized(lock) {
        timer?.cancel()
        timer = null
        pending = null
        current.value = MacDesktopState()
        wallpaper.reset()
    }

    internal fun receive(gen: Long, json: JSONObject): WallpaperProtocol.Event? = synchronized(lock) {
        val old = current.value
        if (old.generation != gen || gen < 0) return@synchronized null
        when (json.optString("t")) {
            "lid" -> {
                val power = old.power.withControl(json)
                current.value = old.copy(power = power)
                trace("lid: awakeReport=${power.awakeEnabled != null} batteryReport=${power.batteryPercent != null}")
            }
            "lockDelays" -> {
                val policy = DisconnectLockPolicy.parse(json)
                val result = when {
                    pending == null -> PolicyResult.IDLE
                    pending == policy -> PolicyResult.CONFIRMED
                    else -> PolicyResult.DIFFERENT
                }
                timer?.cancel()
                timer = null
                pending = null
                current.value = old.copy(policy = policy, result = result)
                trace("lockDelays: supported=${policy != null} result=$result")
            }
            "wallpaperMeta", "wallpaper" -> return@synchronized wallpaper.control(json)
            "display", "timing" -> {
                if (json.optString("t") == "display") {
                    PictureDisplay.parse(json)?.let { current.value = old.copy(display = it) }
                }
                wallpaper.resizeReport(json)
            }
        }
        null
    }

    // Only invoked by the explicit confirmation in the session panel. Never
    // replay this on reconnect and never derive a delay from legacy lockAfter.
    fun applyPolicy(snapshot: MacDesktopState, choice: DisconnectLockPolicy) = synchronized(lock) {
        val old = current.value
        if (old.generation < 0 || snapshot.generation != old.generation ||
            old.policy == null || snapshot.policy != old.policy || pending != null ||
            choice == old.policy
        ) return@synchronized
        if (!send(old.generation, choice.toControl())) {
            current.value = old.copy(result = PolicyResult.NOT_SENT)
            return@synchronized
        }
        trace("lockDelays: sent")
        pending = choice
        current.value = old.copy(result = PolicyResult.WAITING)
        timer = scope.launch {
            delay(30_000)
            synchronized(lock) {
                if (current.value.generation == old.generation && pending === choice) {
                    pending = null
                    current.value = current.value.copy(result = PolicyResult.TIMEOUT)
                    trace("lockDelays: no confirmation")
                }
            }
        }
    }
}
