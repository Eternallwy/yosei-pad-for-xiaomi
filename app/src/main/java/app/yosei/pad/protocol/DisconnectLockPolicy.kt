package app.yosei.pad.protocol

import org.json.JSONObject

/** Ordered from shortest to longest. The Mac encodes “never” as -1. */
enum class LockDelay(val seconds: Int) {
    IMMEDIATELY(0),
    ONE_MINUTE(60),
    FIVE_MINUTES(300),
    FIFTEEN_MINUTES(900),
    NEVER(-1)
}

/** The Mac reports and accepts both settings together, even when only one changes. */
data class DisconnectLockPolicy(val near: LockDelay, val away: LockDelay) {
    fun isLessRestrictiveThan(other: DisconnectLockPolicy): Boolean =
        near > other.near || away > other.away

    fun toControl(): JSONObject = JSONObject()
        .put("t", "lockDelays")
        .put("lockNear", near.seconds)
        .put("lockAway", away.seconds)

    companion object {
        // The older lockAfter.kind cannot represent independent delays. Never use
        // it, partial updates, or unknown values to infer settings for a write.
        fun parse(msg: JSONObject): DisconnectLockPolicy? {
            if (msg.opt("t") != "lockDelays") return null
            val near = parseDelay(msg.opt("lockNear")) ?: return null
            val away = parseDelay(msg.opt("lockAway")) ?: return null
            return DisconnectLockPolicy(near, away)
        }

        private fun parseDelay(value: Any?): LockDelay? {
            val seconds = when (value) {
                is Int -> value.toLong()
                is Long -> value
                else -> return null
            }
            return LockDelay.entries.firstOrNull { it.seconds.toLong() == seconds }
        }
    }
}
