package app.yosei.pad.protocol

/** Validate user input offline. Parsing the form never looks up a name, contacts a host or initiates pairing. */
@ConsistentCopyVisibility
data class MacEndpoint private constructor(val host: String, val port: Int) {
    val address: String get() = if (':' in host) "[$host]:$port" else "$host:$port"

    companion object {
        private val label = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        private val hex = Regex("[0-9A-Fa-f]{1,4}")

        private fun ipv4(value: String): Boolean {
            val fields = value.split('.')
            return fields.size == 4 && fields.all {
                it.length in 1..3 && (it.length == 1 || it[0] != '0') &&
                    it.all { ch -> ch in '0'..'9' } && it.toInt() in 0..255
            }
        }

        private fun ipv6(value: String): Boolean {
            val parts = value.split("::")
            if (parts.size > 2) return false
            val groups = parts.filter { it.isNotEmpty() }.flatMap { it.split(':') }
            if (!groups.all(hex::matches)) return false
            return if (parts.size == 2) groups.size < 8 else groups.size == 8
        }

        fun parse(hostText: String, portText: String): MacEndpoint? {
            val port = portText.takeIf { s -> s.length in 1..5 && s.all { it in '0'..'9' } }
                ?.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val raw = hostText.trim()
            if (raw.isEmpty() || raw.length > 254) return null
            val host = if (':' in raw) raw.removeSurrounding("[", "]") else raw.removeSuffix(".")
            when {
                ':' in host -> if (!ipv6(host)) return null
                host.all { it == '.' || it in '0'..'9' } -> if (!ipv4(host) || raw.endsWith('.')) return null
                host.length > 253 || !host.split('.').all(label::matches) -> return null
            }
            return MacEndpoint(host, port)
        }
    }
}

/** For a saved private route, abort after message 2 if this isn't the selected pairing.
 * The normal Add Mac flow remains available for new devices. */
internal fun acceptsPrivateRoute(expected: String?, actual: String, paired: Boolean): Boolean =
    expected == null || (expected.isNotBlank() && expected == actual && paired)
