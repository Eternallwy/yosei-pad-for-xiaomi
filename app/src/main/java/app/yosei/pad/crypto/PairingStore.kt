package app.yosei.pad.crypto

import android.content.Context
import android.util.Base64
import app.yosei.pad.protocol.MacEndpoint
import app.yosei.pad.tailnet.BuiltInTailnetManager
import org.json.JSONArray
import org.json.JSONObject

data class PairedMac(
    val keyBase64: String,
    val name: String,
    val host: String,
    val port: Int,
    val model: String = "",
    val tailscaleHost: String = "",
    val tailscaleDns: String = "",
    val lastSeenMs: Long = System.currentTimeMillis(),
    val privateVpn: MacEndpoint? = null
) {
    val publicKeyBytes: ByteArray
        get() = Base64.decode(keyBase64, Base64.DEFAULT)

    val hasTailscaleAddress: Boolean
        get() = tailscaleHost.isNotBlank() || tailscaleDns.isNotBlank()

    val preferredTailscaleAddress: String
        get() = tailscaleHost.ifBlank { tailscaleDns }
}

/**
 * Persists this Android Pad's Curve25519 identity keypair and previously paired Macs.
 */
class PairingStore(context: Context) {
    private val prefs = context.getSharedPreferences("yosei_pad_pairing", Context.MODE_PRIVATE)

    @Synchronized
    fun getOrCreatePrivateKey(): ByteArray {
        val existing = prefs.getString(KEY_STATIC_PRIV, null)
        if (existing != null) {
            val decoded = Base64.decode(existing, Base64.DEFAULT)
            if (decoded.size == 32) return decoded
        }
        val fresh = Curve25519.generatePrivateKey()
        prefs.edit().putString(KEY_STATIC_PRIV, Base64.encodeToString(fresh, Base64.NO_WRAP)).apply()
        return fresh
    }

    @Synchronized
    fun listPairedMacs(): List<PairedMac> {
        val raw = prefs.getString(KEY_PAIRED_MACS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        PairedMac(
                            keyBase64 = o.getString("key"),
                            name = o.optString("name", "Mac"),
                            host = o.optString("host", ""),
                            port = o.optInt("port", 7700),
                            model = o.optString("model", ""),
                            tailscaleHost = o.optString("tailscaleHost", ""),
                            tailscaleDns = o.optString("tailscaleDns", ""),
                            lastSeenMs = o.optLong("lastSeenMs", 0L),
                            privateVpn = MacEndpoint.parse(o.optString("vpnHost", ""), o.optString("vpnPort", ""))
                        )
                    )
                }
            }.sortedByDescending { it.lastSeenMs }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun isHostPaired(remoteStaticKey: ByteArray): Boolean {
        val b64 = Base64.encodeToString(remoteStaticKey, Base64.NO_WRAP)
        return listPairedMacs().any { it.keyBase64 == b64 }
    }

    @Synchronized
    fun savePairedMac(
        remoteStaticKey: ByteArray,
        name: String,
        host: String,
        port: Int,
        model: String = "",
        tailscaleHost: String = "",
        tailscaleDns: String = ""
    ) {
        val b64 = Base64.encodeToString(remoteStaticKey, Base64.NO_WRAP)
        val existing = listPairedMacs().firstOrNull { it.keyBase64 == b64 }
        val isTs = BuiltInTailnetManager.isTailscaleAddress(host)
        val mergedLanHost = when {
            !isTs && host.isNotBlank() -> host
            existing != null && !BuiltInTailnetManager.isTailscaleAddress(existing.host) && existing.host.isNotBlank() -> existing.host
            else -> host
        }
        val mergedTsHost = when {
            tailscaleHost.isNotBlank() -> tailscaleHost
            isTs -> host
            else -> existing?.tailscaleHost.orEmpty()
        }
        val mergedTsDns = tailscaleDns.ifBlank { existing?.tailscaleDns.orEmpty() }
        val mergedModel = model.ifBlank { existing?.model.orEmpty() }

        val current = listPairedMacs().filterNot { it.keyBase64 == b64 }.toMutableList()
        current.add(
            0,
            PairedMac(
                keyBase64 = b64,
                name = name,
                host = mergedLanHost,
                port = port,
                model = mergedModel,
                tailscaleHost = mergedTsHost,
                tailscaleDns = mergedTsDns,
                lastSeenMs = System.currentTimeMillis(),
                privateVpn = existing?.privateVpn
            )
        )
        persistList(current)
    }

    @Synchronized
    fun updateTailscaleAddress(
        remoteStaticKey: ByteArray,
        tailscaleHost: String,
        tailscaleDns: String = ""
    ) {
        val b64 = Base64.encodeToString(remoteStaticKey, Base64.NO_WRAP)
        val list = listPairedMacs().toMutableList()
        val idx = list.indexOfFirst { it.keyBase64 == b64 }
        if (idx < 0) return
        val old = list[idx]
        list[idx] = old.copy(
            tailscaleHost = tailscaleHost.ifBlank { old.tailscaleHost },
            tailscaleDns = tailscaleDns.ifBlank { old.tailscaleDns }
        )
        persistList(list)
    }

    /** Never rewrite a LAN endpoint or built-in Tailscale discovery when editing a system VPN. */
    @Synchronized
    fun setPrivateVpn(key: String, address: MacEndpoint?): Boolean {
        val saved = listPairedMacs()
        if (key.isBlank() || saved.none { it.keyBase64 == key }) return false
        persistList(saved.map { if (it.keyBase64 == key) it.copy(privateVpn = address) else it })
        return true
    }

    @Synchronized
    fun removePairedMac(keyBase64: String) {
        val updated = listPairedMacs().filterNot { it.keyBase64 == keyBase64 }
        persistList(updated)
    }

    private fun persistList(list: List<PairedMac>) {
        val arr = JSONArray()
        for (m in list) {
            arr.put(
                JSONObject().apply {
                    put("key", m.keyBase64)
                    put("name", m.name)
                    put("host", m.host)
                    put("port", m.port)
                    m.privateVpn?.let {
                        put("vpnHost", it.host)
                        put("vpnPort", it.port)
                    }
                    put("model", m.model)
                    put("tailscaleHost", m.tailscaleHost)
                    put("tailscaleDns", m.tailscaleDns)
                    put("lastSeenMs", m.lastSeenMs)
                }
            )
        }
        prefs.edit().putString(KEY_PAIRED_MACS, arr.toString()).apply()
    }

    companion object {
        private const val KEY_STATIC_PRIV = "static_private_key"
        private const val KEY_PAIRED_MACS = "paired_macs"
    }
}
