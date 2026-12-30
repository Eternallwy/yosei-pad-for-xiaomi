package app.yosei.pad.protocol

import org.junit.Assert.*
import org.junit.Test

class SessionDisplayPlanTest {
    private val privateScreen = DisplayConfig(
        widthPoints = 1440, heightPoints = 900, scale = 2.0, hz = 60,
        beside = false, qualityMode = QualityMode.LOW_DATA
    )

    @Test
    fun privateDesktopChangesOnlyTheInitialRateAndRestoresItOnce() {
        for (udp in listOf(false, true)) {
            val preferred = privateScreen.copy(udpEnabled = udp)
            val plan = SessionDisplayPlan(preferred)
            assertEquals(preferred.copy(hz = 120), plan.initial)
            assertTrue(plan.awaitingRestore)
            assertNull(plan.nextCanvas(preferred))
            assertEquals(preferred, plan.nextCanvas(preferred, settled = true))
            assertFalse(plan.awaitingRestore)
            assertNull(plan.nextCanvas(preferred, settled = true))
            assertNull(plan.nextCanvas(preferred.copy(qualityMode = QualityMode.AUTOMATIC)))
        }
    }

    @Test
    fun wireStartsPrivateAt120ThenRestoresWithCanvasAndNoModeSwitch() {
        val plan = SessionDisplayPlan(privateScreen)
        val hello = plan.initial.hello("Tablet", "Xiaomi")
        assertEquals("hello", hello.getString("t"))
        assertFalse(hello.getBoolean("beside"))
        assertEquals(120, hello.getInt("hz"))
        assertEquals(120.0, hello.getDouble("fps"), 0.0)
        val restore = requireNotNull(plan.nextCanvas(privateScreen, settled = true)).canvas()
        assertEquals("canvas", restore.getString("t"))
        assertFalse(restore.has("beside"))
        assertEquals(60, restore.getInt("hz"))
        assertEquals(60.0, restore.getDouble("fps"), 0.0)
        for (key in listOf("w", "h", "scale")) assertEquals(hello.getInt(key), restore.getInt(key))
    }

    @Test
    fun secondaryOrNonDesktopSessionsAndNative120HzNeedNoExtraCanvas() {
        for (config in listOf(
            privateScreen.copy(beside = true),
            privateScreen.copy(sessionMode = SessionMode.KEYS_ONLY),
            privateScreen.copy(sessionMode = SessionMode.CONTROLLER_ONLY),
            privateScreen.copy(hz = 120)
        )) {
            val plan = SessionDisplayPlan(config)
            assertEquals(config, plan.initial)
            assertFalse(plan.awaitingRestore)
            assertNull(plan.nextCanvas(config, settled = true))
        }
    }

    @Test
    fun startupRotationAndResizeAreCoalescedUsingTheLatestBounds() {
        val plan = SessionDisplayPlan(privateScreen)
        val portrait = privateScreen.copy(widthPoints = 900, heightPoints = 1440)
        val resized = portrait.copy(heightPoints = 960)
        assertNull(plan.nextCanvas(portrait))
        assertNull(plan.nextCanvas(resized))
        assertEquals(resized, plan.nextCanvas(resized, settled = true))
        assertNull(plan.nextCanvas(resized))
        assertEquals(portrait, plan.nextCanvas(portrait))
        assertNull(plan.nextCanvas(portrait))
    }

    @Test
    fun userChoosing120DuringStartupCancelsRestoreWithoutDuplicatingTheInitialCanvas() {
        val plan = SessionDisplayPlan(privateScreen)
        val userChoice = privateScreen.copy(hz = 120)
        assertNull(plan.nextCanvas(userChoice))
        assertFalse(plan.awaitingRestore)
        assertNull(plan.nextCanvas(userChoice, settled = true))
        assertEquals(privateScreen, plan.nextCanvas(privateScreen))
    }

    @Test
    fun switchingToSecondaryScreenRestoresPreferredRateImmediately() {
        val plan = SessionDisplayPlan(privateScreen)
        val beside = privateScreen.copy(beside = true)
        assertEquals(beside, plan.nextCanvas(beside))
        assertFalse(plan.awaitingRestore)
        assertNull(plan.nextCanvas(beside, settled = true))
        assertNull(plan.nextCanvas(privateScreen))
    }

    @Test
    fun reconnectCreatesANewRestoreAndRejectsUnrelatedSessionModes() {
        val previous = SessionDisplayPlan(privateScreen)
        val next = SessionDisplayPlan(privateScreen)
        assertEquals(privateScreen, previous.nextCanvas(privateScreen, settled = true))
        assertNull(next.nextCanvas(privateScreen.copy(sessionMode = SessionMode.KEYS_ONLY), settled = true))
        assertTrue(next.awaitingRestore)
        assertEquals(privateScreen, next.nextCanvas(privateScreen, settled = true))
    }
}
