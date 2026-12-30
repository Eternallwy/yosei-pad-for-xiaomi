package app.yosei.pad

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Main-thread owner of the current session's service and single background deadline. */
internal class SessionRetention(
    private val scope: CoroutineScope,
    private val startService: () -> Unit,
    private val stopService: () -> Unit,
    private val awaitGrace: suspend () -> Unit,
    private val disconnect: () -> Unit
) {
    @Volatile var visible = false
        private set
    private var connected = false
    private var closed = false
    private var timeout: Job? = null

    fun update(isVisible: Boolean = visible, isConnected: Boolean = connected) {
        if (closed || (visible == isVisible && connected == isConnected)) return
        visible = isVisible
        connected = isConnected
        timeout?.cancel()
        timeout = null
        when {
            !connected -> stopService()
            // Android restricts new foreground services once the UI is hidden.
            visible -> startService()
            else -> timeout = scope.launch {
                awaitGrace()
                ensureActive()
                if (connected && !visible) disconnect()
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        visible = false
        timeout?.cancel()
        timeout = null
        connected = false
        stopService()
    }
}
