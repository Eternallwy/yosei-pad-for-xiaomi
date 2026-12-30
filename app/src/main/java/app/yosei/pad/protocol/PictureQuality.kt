package app.yosei.pad.protocol

import org.json.JSONObject

/** The Mac sees the actual route after failover, never the address initially tapped on Home. */
enum class PictureRoute(val localColor: Boolean = false) {
    LAN(true), USB(true), TAIL_WIFI, TAIL_CELL, TAIL_RELAY, VPN_WIFI, VPN_CELL, IP_WIFI, IP_CELL, OTHER;

    companion object {
        fun resolve(
            loopback: Boolean, builtIn: Boolean, relay: Boolean, tailAddress: Boolean,
            vpn: Boolean, cellular: Boolean, wifi: Boolean, localPeer: Boolean
        ): PictureRoute = when {
            builtIn && relay -> TAIL_RELAY
            builtIn -> if (cellular) TAIL_CELL else TAIL_WIFI
            loopback -> USB
            tailAddress || vpn -> if (cellular) VPN_CELL else VPN_WIFI
            localPeer && !cellular -> LAN
            cellular -> IP_CELL
            wifi -> IP_WIFI
            else -> OTHER
        }
    }
}

enum class RasterPolicy(val wire: String) { FULL("full"), MOVING("moving"), HALF("half") }
enum class PictureColor(val wire: String) { STANDARD("standard"), MAIN10("10bit") }
enum class PictureMode { AUTO, MANUAL, LOW }

data class PictureProfile(
    val mode: PictureMode = PictureMode.AUTO,
    val mbps: Int = 60,
    val fps: Int = 120,
    val raster: RasterPolicy = RasterPolicy.FULL,
    val color: PictureColor = PictureColor.STANDARD
) {
    init { require(mbps in BITRATES && fps in RATES) }

    val dataMode: QualityMode get() = if (mode == PictureMode.LOW) QualityMode.LOW_DATA else QualityMode.AUTOMATIC

    fun effective(route: PictureRoute, main10: Boolean): PictureProfile =
        if (color == PictureColor.STANDARD || (route.localColor && main10)) this else copy(color = PictureColor.STANDARD)

    /** Mac 3500 +3373a4 -> +56817c accepts a complete tuple. Missing limits revoke tuning. */
    internal fun tune(): JSONObject {
        check(mode == PictureMode.MANUAL)
        return automatic().put("kbps", mbps * 1_000).put("fps", fps.toDouble())
            .put("kind", raster.wire).put("msg", color.wire)
    }

    internal fun json() = JSONObject().put("mode", mode.name).put("mbps", mbps)
        .put("fps", fps).put("raster", raster.wire).put("color", color.wire)

    companion object {
        val BITRATES = listOf(1, 2, 4, 8, 15, 25, 40, 60)
        val RATES = listOf(120, 60, 30, 15)
        internal fun automatic() = JSONObject().put("t", "tune")

        internal fun parse(json: JSONObject): PictureProfile? {
            val mode = PictureMode.entries.find { it.name == json.optString("mode") } ?: return null
            val mbps = json.opt("mbps") as? Int ?: return null
            val fps = json.opt("fps") as? Int ?: return null
            if (mbps !in BITRATES || fps !in RATES) return null
            val raster = RasterPolicy.entries.find { it.wire == json.optString("raster") } ?: return null
            val color = PictureColor.entries.find { it.wire == json.optString("color") } ?: PictureColor.STANDARD
            return PictureProfile(mode, mbps, fps, raster, color)
        }
    }
}

/** Public pairing identity only. Never keyed by a mutable display name or a VPN address. */
data class PictureBook(
    val hosts: Map<String, Map<PictureRoute, PictureProfile>> = emptyMap()
) {
    fun read(host: String, route: PictureRoute, legacy: QualityMode): PictureProfile =
        hosts[host]?.get(route) ?: if (legacy == QualityMode.LOW_DATA) {
            PictureProfile(mode = PictureMode.LOW)
        } else PictureProfile()

    fun put(host: String, route: PictureRoute, value: PictureProfile): PictureBook {
        if (host.isBlank()) return this
        return PictureBook(hosts + (host to (hosts[host].orEmpty() + (route to value))))
    }

    fun without(host: String) = PictureBook(hosts - host)

    fun reset(host: String, legacy: QualityMode): PictureBook = when {
        host.isBlank() -> this
        legacy == QualityMode.LOW_DATA -> PictureBook(hosts + (host to PictureRoute.entries.associateWith { PictureProfile() }))
        else -> without(host)
    }

    fun json(): JSONObject = JSONObject().apply {
        for ((key, paths) in hosts) {
            val routes = JSONObject()
            paths.forEach { (route, profile) -> routes.put(route.name, profile.json()) }
            put(key, routes)
        }
    }

    companion object {
        fun parse(json: JSONObject?): PictureBook {
            if (json == null) return PictureBook()
            val hosts = mutableMapOf<String, Map<PictureRoute, PictureProfile>>()
            for (key in json.keys()) {
                if (key.isBlank() || key.length > 256) continue
                val paths = json.optJSONObject(key) ?: continue
                val routes = mutableMapOf<PictureRoute, PictureProfile>()
                for (route in PictureRoute.entries) {
                    val entry = paths.optJSONObject(route.name) ?: continue
                    routes[route] = PictureProfile.parse(entry) ?: continue
                }
                if (routes.isNotEmpty()) hosts[key] = routes.toMap()
            }
            return PictureBook(hosts.toMap())
        }
    }
}

/** Real display reports use logical points and scale. A decoded frame size is not a display report. */
data class PictureDisplay(val width: Int, val height: Int, val scale: Int) {
    companion object {
        fun parse(json: JSONObject): PictureDisplay? {
            val w = json.optInt("w")
            val h = json.optInt("h")
            val s = json.optInt("scale")
            return if (w in 1..16384 && h in 1..16384 && s in 1..4) PictureDisplay(w, h, s) else null
        }
    }
}

data class ViewerPictureSupport(val separate: Boolean = false, val main10: Boolean = false) {
    // Authenticated hello precedes hostInfo. Only offer features the decoder can actually consume.
    fun advertise(hello: JSONObject) {
        if (hello.optString("t") != "hello") return
        val extra = buildList {
            if (separate && hello.optInt("udp") == 1) {
                add("stillsApart")
                add("calmLane")
            }
            if (main10) add("main10")
        }
        val old = hello.getString("knows")
        val add = extra.filterNot { it in old.split(' ') }
        if (add.isNotEmpty()) hello.put("knows", old + (if (old == YoseiWire.FULL_CAPABILITIES) ", " else " ") + add.joinToString(" "))
    }
}
