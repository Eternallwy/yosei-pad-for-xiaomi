package app.yosei.pad.protocol

/** Preserve what this attempt actually reached. A discovery result alone is never a service check. */
data class ConnectionChecks(
    val port: Int,
    val discovered: Boolean,
    val tcp: Boolean,
    val handshake: Boolean,
    val authenticated: Boolean,
    val presented: Boolean,
    val mode: SessionMode
) {
    fun summary(zh: Boolean): String {
        fun t(c: String, e: String) = if (zh) c else e
        val seen = when {
            tcp -> t("设备可达", "Device reached")
            discovered -> t("已发现设备", "Device discovered")
            else -> t("设备可见性未知", "Visibility unknown")
        }
        val service = if (tcp) t("TCP $port 已连通", "TCP $port reached") else t("TCP $port 未连通", "TCP $port not reached")
        val pairing = when {
            authenticated -> t("配对已确认", "Pairing confirmed")
            handshake -> t("配对未确认", "Pairing not confirmed")
            tcp -> t("加密握手未完成", "Handshake incomplete")
            else -> t("未检查配对", "Pairing not checked")
        }
        val screen = when {
            mode != SessionMode.DESKTOP -> null
            presented -> t("首帧已显示", "Frame shown")
            !authenticated -> t("未开始传画面", "Video not started")
            else -> t("首帧未确认", "Frame not confirmed")
        }
        return listOfNotNull(seen, service, pairing, screen).joinToString(" · ")
    }
}
