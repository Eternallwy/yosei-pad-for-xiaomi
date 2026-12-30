package app.yosei.pad.protocol

import org.json.JSONObject

/** Last lid report for one connection. A missing report means the status is unknown. */
data class MacPowerStatus(
    // The Mac combines several sleep conditions. "open" clears the warning even
    // when the physical lid is still closed and the Mac can stay awake.
    val lidClosed: Boolean? = null,
    val onBattery: Boolean? = null,
    val batteryPercent: Int? = null,
    val awakeEnabled: Boolean? = null,
    val holding: Boolean? = null,
    val sleepMode: String? = null,
    val ended: String? = null,
    val helper: String? = null,
    val minutes: Int? = null,
    val starts: Int? = null
) {
    fun withControl(json: JSONObject): MacPowerStatus {
        if (json.opt("t") != "lid") return this
        val closed = when (json.opt("kind")) {
            "closed" -> true
            "open" -> false
            else -> return this
        }
        // Each report replaces the snapshot. Do not retain an old battery
        // reading or a previous hold if the new report omits those fields.
        val awake = json.optJSONObject("awake")
        val enabled = awake?.opt("on") as? Boolean
        if (awake == null || enabled == null) return MacPowerStatus(lidClosed = closed)
        return MacPowerStatus(
            lidClosed = closed,
            onBattery = awake.opt("battery") as? Boolean,
            batteryPercent = awake.integer("percent", 0..100),
            awakeEnabled = enabled,
            holding = awake.opt("holding") as? Boolean,
            sleepMode = awake.opt("when") as? String,
            ended = awake.opt("ended") as? String,
            helper = awake.opt("helper") as? String,
            // Policy values, not a countdown or the current battery charge.
            minutes = awake.integer("mins", 0..Int.MAX_VALUE),
            starts = awake.integer("starts", 0..100)
        )
    }

    fun summary(zh: Boolean): String = buildList<String> {
        val source = when (onBattery) {
            true -> if (zh) "电池供电" else "On battery"
            false -> if (zh) "已接电源" else "On power"
            null -> null
        }
        val charge = batteryPercent?.let { "$it%" }
        if (source != null || charge != null) add(listOfNotNull(source, charge).joinToString(" "))
        if (lidClosed == true) add(if (zh) "已合盖" else "Lid closed")
        when {
            holding == true -> add(if (zh) "正在保持唤醒" else "Staying awake")
            awakeEnabled == false -> add(if (zh) "未启用合盖保持唤醒" else "Keep awake when closed (off)")
            holding == false -> add(if (zh) "当前未保持唤醒" else "Not keeping awake")
            awakeEnabled == true -> add(when (sleepMode) {
                "session" -> if (zh) "合盖保持唤醒（连接期间）" else "Stay awake while connected"
                "power" -> if (zh) "合盖保持唤醒（接通电源时）" else "Stay awake on power"
                "always" -> if (zh) "合盖保持唤醒（始终）" else "Always stay awake"
                else -> if (zh) "已启用合盖保持唤醒" else "Keep awake when closed (on)"
            })
        }
    }.joinToString(" · ")

    fun warning(zh: Boolean): String? = when {
        lidClosed == true -> if (zh) "Mac 已合盖，可能进入睡眠" else "The Mac lid is closed. It may sleep."
        holding == true -> null
        ended == "lowBattery" -> if (zh) "电量过低，Mac 已停止保持唤醒" else "The battery was too low to keep the Mac awake."
        ended == "hot" -> if (zh) "Mac 过热，已停止保持唤醒" else "The Mac was too hot to stay awake."
        ended == "failed" -> if (zh) "Mac 保持唤醒失败" else "The Mac could not stay awake."
        ended == "unplugged" && onBattery == true -> if (zh) "Mac 已拔下电源" else "The Mac was unplugged."
        awakeEnabled != true -> null
        helper == "approval" -> if (zh) "合盖保持唤醒需在 Mac 上批准" else "Approve the sleep helper on the Mac."
        helper in listOf("notFound", "notRegistered", "outsideApplications") ->
            if (zh) "Mac 合盖保持唤醒服务不可用" else "The Mac sleep helper is unavailable."
        else -> null
    }

    private fun JSONObject.integer(key: String, range: IntRange): Int? {
        val value = opt(key) as? Number ?: return null
        return value.toInt().takeIf { it in range && it.toDouble() == value.toDouble() }
    }
}
