package app.yosei.pad.protocol

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DisconnectLockPolicyTest {
    @Test
    fun encodesIndependentNearAndAwayDelaysInSeconds() {
        val seconds = listOf(0, 60, 300, 900, -1)
        assertEquals(seconds, LockDelay.entries.map { it.seconds })
        for (near in LockDelay.entries) for (away in LockDelay.entries) {
            val policy = DisconnectLockPolicy(near, away)
            val msg = policy.toControl()
            assertEquals(3, msg.length())
            assertEquals("lockDelays", msg.getString("t"))
            assertEquals(near.seconds, msg.get("lockNear"))
            assertEquals(away.seconds, msg.get("lockAway"))
            assertEquals(policy, DisconnectLockPolicy.parse(JSONObject(msg.toString())))
        }
    }

    @Test
    fun ignoresLegacyMessagesAndRequiresTwoRecognizedIntegers() {
        val policy = DisconnectLockPolicy(LockDelay.FIVE_MINUTES, LockDelay.IMMEDIATELY)
        val legacy = policy.toControl().put("t", "lockAfter").put("kind", "always")
        assertNull(DisconnectLockPolicy.parse(legacy))
        assertEquals(policy, DisconnectLockPolicy.parse(policy.toControl().put("lockNear", 300L)))
        for (field in listOf("lockNear", "lockAway")) {
            for (bad in listOf(null, JSONObject.NULL, false, "-1", 0.2, -2, 1, 3600, 4294967295L)) {
                val msg = policy.toControl().put(field, bad)
                assertNull(DisconnectLockPolicy.parse(msg))
            }
        }
    }

    @Test
    fun flagsEitherDelayIncreasingEvenIfTheOtherBecomesShorter() {
        val policy = DisconnectLockPolicy(LockDelay.FIVE_MINUTES, LockDelay.ONE_MINUTE)
        assertFalse(policy.isLessRestrictiveThan(policy))
        assertFalse(policy.copy(near = LockDelay.IMMEDIATELY).isLessRestrictiveThan(policy))
        assertTrue(policy.copy(away = LockDelay.FIFTEEN_MINUTES).isLessRestrictiveThan(policy))
        val neverNear = policy.copy(near = LockDelay.NEVER)
        assertTrue(neverNear.isLessRestrictiveThan(policy))
        assertFalse(policy.isLessRestrictiveThan(neverNear))
        assertTrue(DisconnectLockPolicy(LockDelay.IMMEDIATELY, LockDelay.NEVER)
            .isLessRestrictiveThan(policy))
    }
}
