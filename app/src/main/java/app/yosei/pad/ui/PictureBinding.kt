package app.yosei.pad.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.yosei.pad.media.HevcVideoDecoder
import app.yosei.pad.protocol.MacDesktopState
import app.yosei.pad.protocol.PictureBook
import app.yosei.pad.protocol.PictureProfile
import app.yosei.pad.protocol.PictureRoute
import app.yosei.pad.protocol.SessionMode
import app.yosei.pad.protocol.SessionState
import app.yosei.pad.protocol.VideoPath
import app.yosei.pad.protocol.ViewerPictureSupport
import app.yosei.pad.protocol.YoseiSession
import app.yosei.pad.tailnet.BuiltInTailnetManager
import app.yosei.pad.tailnet.BuiltInTailnetStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

private data class Link(val vpn: Boolean, val mobile: Boolean, val wifi: Boolean)

private fun NetworkCapabilities?.link(): Link = Link(
    this?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true,
    this?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true,
    this?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
)

/** Observe network changes only. The Tailscale bridge itself is resolved after TCP failover. */
private fun links(context: Context) = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    var current: Network? = null
    val listener = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { current = network }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            if (current == network) trySend(caps.link())
        }
        // Hold the last known path during handover. A temporary loss is not a new route.
    }
    val registered = runCatching { cm.registerDefaultNetworkCallback(listener) }.isSuccess
    trySend(runCatching { cm.getNetworkCapabilities(cm.activeNetwork) }.getOrNull().link())
    awaitClose { if (registered) runCatching { cm.unregisterNetworkCallback(listener) } }
}.distinctUntilChanged().flowOn(Dispatchers.IO)

internal data class PictureBinding(
    val key: String,
    val name: String,
    val route: PictureRoute?,
    val mac: MacDesktopState,
    val support: ViewerPictureSupport,
    val path: VideoPath?,
    val stats: kotlinx.coroutines.flow.StateFlow<app.yosei.pad.media.VideoStats>,
    val connection: kotlinx.coroutines.flow.StateFlow<SessionState>,
    val stills: kotlinx.coroutines.flow.StateFlow<app.yosei.pad.media.StillStatus>? = null,
    val checks: app.yosei.pad.protocol.SessionChecks? = null,
    val network: String? = null,
    val update: (PictureBook) -> Unit
)

internal val LocalPictures = compositionLocalOf<PictureBinding?> { null }

@Composable
internal fun PictureProvider(
    preferences: PadPreferences,
    session: YoseiSession,
    connected: SessionState.Connected?,
    tailnet: BuiltInTailnetStatus,
    decoder: HevcVideoDecoder,
    onEdit: (PictureBook) -> Unit,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current.applicationContext
    val mac by session.desktopFeatures.state.collectAsState()
    val usingBridge by session.usingBuiltInTailnet.collectAsState()
    val path by session.videoPath.collectAsState()
    val support by produceState<ViewerPictureSupport?>(null, decoder) {
        value = withContext(Dispatchers.IO) { decoder.pictureSupport }
    }
    val network by remember(context) { links(context) }.collectAsState(initial = null)
    val live = connected?.takeIf { it.sessionMode == SessionMode.DESKTOP && mac.pictureKey.isNotBlank() }
    val key = if (live != null) mac.pictureKey else ""
    val route = live?.let { desktop ->
        network?.let { link ->
            val address = desktop.host
            val pinnedVpn = desktop.progress?.systemVpnOnly == true
            val peer = if (usingBridge) tailnet.peers.firstOrNull { address in it.tailscaleIps } else null
            PictureRoute.resolve(
                loopback = !pinnedVpn && (address == "10.0.2.2" || address == "127.0.0.1" || address == "::1"),
                builtIn = usingBridge,
                relay = peer != null && peer.active && peer.curAddr.isBlank() && peer.relay.isNotBlank(),
                tailAddress = BuiltInTailnetManager.isTailscaleAddress(address),
                vpn = link.vpn || pinnedVpn, cellular = link.mobile, wifi = link.wifi,
                localPeer = desktop.progress?.localPeer == true
            )
        }
    }
    val selected = route?.let {
        preferences.pictureBook.read(key, it, preferences.qualityMode).effective(it, support?.main10 == true)
    }
    // This effect never sends canvas, hello, Dock or finger commands. The session
    // rechecks generation + identity under the writer lock and waits for desktopVideoReady.
    LaunchedEffect(mac.generation, key, route, selected, support) {
        if (selected == null || key.isBlank() || support == null) return@LaunchedEffect
        delay(120) // collapse intermediate network notifications and rapid successive choices
        Log.i("YoseiPicture", "Test30 route=$route mode=${selected.mode} separate=${support?.separate}")
        session.setPicture(mac.generation, key, selected)
    }
    val binding = PictureBinding(key, live?.macName.orEmpty(), route, mac,
        support ?: ViewerPictureSupport(), path, decoder.stats, session.state, decoder.stills.status,
        checks = session.checks.takeIf { live != null },
        network = when {
            network?.wifi == true -> "Wi-Fi"
            network?.mobile == true -> "cellular"
            else -> null
        }, update = onEdit)
    CompositionLocalProvider(LocalPictures provides binding) { content() }
}
