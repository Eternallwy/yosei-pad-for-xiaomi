package app.yosei.pad.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MacDesktopFeaturesTest {
    @get:Rule val cache = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val sent = LinkedBlockingQueue<Pair<Long, JSONObject>>()
    private val initial = DisconnectLockPolicy(LockDelay.IMMEDIATELY, LockDelay.ONE_MINUTE)
    private val next = initial.copy(near = LockDelay.FIVE_MINUTES)
    private val features = MacDesktopFeatures(Any(), scope, { cache.root }, true) { gen, msg ->
        sent.offer(gen to msg)
    }
    private val state get() = features.state.value
    private val wallpaper get() = features.wallpaper
    private val meta = JSONObject().put("t", "wallpaperMeta")
        .put("msg", """{"space":"a","w":1200,"h":800,"hash":"abc"}""")
    private val hold = JSONObject("""{"t":"wallpaper","kind":"hold"}""")

    @Test fun firstPresentedFrameMustBelongToTheCurrentConnection() {
        features.start(91, "A")
        assertFalse(state.framePresented)
        features.framePresented(90)
        assertFalse(state.framePresented)
        features.framePresented(91)
        assertTrue(state.framePresented)
        features.start(92, "A")
        features.framePresented(91)
        assertFalse(state.framePresented)
        features.reset()
        features.framePresented(-1)
        assertFalse(state.framePresented)
    }

    @After fun finish() {
        features.reset()
        scope.cancel()
    }

    @Test fun onlyLiveMetadataBelongingToTheCurrentDesktopIsForwarded() {
        features.start(2, "second")
        wallpaper.configureHello(JSONObject().put("knows", YoseiWire.FULL_CAPABILITIES), true)
        assertNull(features.receive(1, meta))
        val event = features.receive(2, meta) as WallpaperProtocol.Metadata
        assertEquals(1200, event.width)
        assertEquals(800, event.height)
        assertEquals(WallpaperProtocol.Clear, features.receive(2, JSONObject().put("t", "wallpaperMeta").put("kind", "clear")))
        wallpaper.setLocked(2, true)
        assertNull(features.receive(2, meta))
        wallpaper.setLocked(2, false)
        wallpaper.setEnabled(false)
        assertNull(features.receive(2, meta))
    }

    @Test fun policyRequiresACompleteReportAndExplicitEditFollowedByEcho() {
        features.start(1, "first")
        features.receive(1, JSONObject("""{"t":"lockAfter","kind":"never"}"""))
        features.receive(1, JSONObject("""{"t":"lockDelays","lockNear":60}"""))
        features.applyPolicy(state, next)
        assertNull(state.policy)
        features.receive(1, initial.toControl())
        features.applyPolicy(state, initial)
        assertTrue(sent.isEmpty())
        features.applyPolicy(state, next)
        features.applyPolicy(state, initial.copy(away = LockDelay.NEVER))
        assertEquals(1, sent.size)
        val (gen, request) = sent.remove()
        assertEquals(1L, gen)
        assertEquals(next, DisconnectLockPolicy.parse(request))
        assertEquals(initial, state.policy)
        assertEquals(PolicyResult.WAITING, state.result)
        features.receive(1, next.toControl())
        assertEquals(next, state.policy)
        assertEquals(PolicyResult.CONFIRMED, state.result)
    }

    @Test fun refusalOrUnavailableNeverLooksConfirmed() {
        features.start(1, "first")
        features.receive(1, initial.toControl())
        features.applyPolicy(state, next)
        features.receive(1, initial.toControl())
        assertEquals(PolicyResult.DIFFERENT, state.result)
        assertEquals(initial, state.policy)
        features.receive(1, JSONObject("""{"t":"lockDelays"}"""))
        assertNull(state.policy)
    }

    @Test fun oldDialogOldReplyAndPowerCannotCrossConnections() {
        features.start(6, "first")
        features.receive(6, initial.toControl())
        val snapshot = state
        features.receive(6, next.toControl())
        features.applyPolicy(snapshot, initial.copy(away = LockDelay.NEVER))
        features.receive(6, JSONObject("""{"t":"lid","kind":"closed"}"""))
        assertNotNull(state.power.warning(true))
        features.start(8, "second")
        features.receive(8, initial.toControl())
        features.applyPolicy(snapshot, next)
        features.receive(6, next.toControl())
        assertTrue(sent.isEmpty())
        assertEquals(initial, state.policy)
        assertEquals(MacPowerStatus(), state.power)
        features.reset()
        assertEquals(MacDesktopState(), state)
    }

    @Test fun wallpaperCapabilityDoesNotBreakLegacyAndUdpTokens() {
        features.start(1, "first")
        for (mode in SessionMode.entries) for (udp in listOf(false, true)) {
            val hello = DisplayConfig(1440, 900, 2.0, 60, udpEnabled = udp, sessionMode = mode)
                .hello("Tablet", "Xiaomi")
            val desktop = mode == SessionMode.DESKTOP
            wallpaper.configureHello(hello, desktop)
            val tokens = hello.getString("knows")
            assertEquals(desktop, "wallpaperPhase" in tokens.split(' '))
            assertEquals(desktop && udp, "udpStaleDrop" in tokens.split(' '))
            assertTrue(tokens.split(',').containsAll(YoseiWire.FULL_CAPABILITIES.split(',')))
        }
    }

    @Test fun onlyRequestOnceAndOverlayOnlyOnHostHold() {
        features.start(1, "first")
        wallpaper.configureHello(JSONObject().put("knows", YoseiWire.FULL_CAPABILITIES), true)
        features.receive(1, meta)
        val message = requireNotNull(sent.poll(3, TimeUnit.SECONDS)).second
        assertEquals("wantWallpaper", message.getString("t"))
        assertEquals("abc", message.getString("msg"))
        repeat(8) { features.receive(1, meta) }
        assertFalse(wallpaper.view.value.hold)
        features.receive(1, hold)
        assertTrue(wallpaper.view.value.hold)
        features.receive(1, JSONObject("""{"t":"wallpaper","kind":"fade"}"""))
        assertFalse(wallpaper.view.value.hold)
        assertTrue(wallpaper.view.value.fade)
        features.receive(1, hold)
        runBlocking { withTimeout(4_000) { wallpaper.view.first { !it.hold } } }
        assertTrue(sent.isEmpty())
        wallpaper.setEnabled(false)
        features.receive(1, meta)
        features.receive(1, hold)
        assertEquals(WallpaperPresentation<android.graphics.Bitmap>(), wallpaper.view.value)
        val hello = JSONObject().put("knows", YoseiWire.FULL_CAPABILITIES)
        wallpaper.configureHello(hello, true)
        assertEquals(YoseiWire.FULL_CAPABILITIES, hello.getString("knows"))
    }

    @Test fun sameWallpaperOnTwoMacsStaysIsolatedAndLimitsAreEnforced() {
        val store = WallpaperStore { cache.root }
        val hash = "../untrusted/../path"
        store.save("first", hash, byteArrayOf(1))
        store.save("second", hash, byteArrayOf(2))
        store.clear("first")
        assertNull(store.read("first", hash))
        assertArrayEquals(byteArrayOf(2), store.read("second", hash))
        store.save("first", hash, ByteArray(2 * 1024 * 1024 + 1))
        assertNull(store.read("first", hash))
        repeat(25) { store.save("first", "wallpaper$it", byteArrayOf(3)) }
        val files = cache.root.walk().filter { it.isFile }.toList()
        assertEquals(24, files.size)
        assertTrue(files.all { it.name.matches(Regex("[a-f0-9]{64}-[a-f0-9]{64}\\.jpg")) })
        store.clear()
        assertFalse(cache.root.walk().any { it.isFile })
    }
}
