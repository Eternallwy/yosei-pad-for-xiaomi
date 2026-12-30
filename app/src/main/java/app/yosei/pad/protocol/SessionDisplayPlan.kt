package app.yosei.pad.protocol

/** Only use a saved size once the handshake identifies the computer. Never guess from its name or IP. */
internal fun DisplayConfig.forPairing(
    key: String, saved: Map<String, PictureDisplay>
): DisplayConfig {
    if (sessionMode != SessionMode.DESKTOP || key.isBlank()) return this
    val target = saved[key] ?: return this
    if (target.scale != scale.toInt() || target.width !in 1..2560 || target.height !in 1..2560 ||
        (target.width or target.height) and 1 != 0 ||
        (hz > 60 && !MacDisplayMode.supportsHighRefresh(target.width, target.height, target.scale))
    ) return this
    return copy(widthPoints = target.width, heightPoints = target.height)
}

/** Created before the first authenticated hello. Later submissions are serialized by the session lock. */
internal class SessionDisplayPlan(request: DisplayConfig) {
    private val preferredHz = request.hz
    // A full-size 60 Hz preset above the Mac's pixel limit would already start
    // at 60. Do not shrink it for a temporary 120 Hz hello or send a redundant restore.
    val initial = if (request.sessionMode == SessionMode.DESKTOP && !request.beside && request.hz != 120 &&
        MacDisplayMode.supportsHighRefresh(request.widthPoints, request.heightPoints, request.scale.toInt())
    ) {
        request.copy(hz = 120)
    } else {
        request
    }
    @Volatile var awaitingRestore = initial.hz != preferredHz
        private set
    @Volatile private var sent = initial

    // A failed queue write must not make the next explicit choice look redundant.
    fun submit(request: DisplayConfig, settled: Boolean, enqueue: (DisplayConfig) -> Boolean): Boolean {
        if (wouldChangeSizeAndRate(request)) return false
        val before = sent
        val pending = awaitingRestore
        val next = nextCanvas(request, settled) ?: return false
        if (enqueue(next)) return true
        sent = before
        awaitingRestore = pending
        return false
    }

    // A display report has no request ID. On timeout only rebase on actual Mac dimensions,
    // keeping the requested refresh rate. Never send a compensating canvas automatically.
    fun rebase(actual: PictureDisplay) {
        if (actual.scale == sent.scale.toInt()) {
            sent = sent.copy(widthPoints = actual.width, heightPoints = actual.height)
        }
    }

    fun wouldChangeSizeAndRate(request: DisplayConfig): Boolean =
        sent.hz != request.hz && (sent.widthPoints != request.widthPoints ||
            sent.heightPoints != request.heightPoints || sent.scale != request.scale)

    /** Only submit() can dispatch. It rejects combined size and refresh changes before reaching here. */
    fun nextCanvas(request: DisplayConfig, settled: Boolean = false): DisplayConfig? {
        if (request.sessionMode != initial.sessionMode) return null
        if (awaitingRestore) {
            // An explicit mode/rate change wins, including a switch to the temporary rate.
            if (!settled && !request.beside && request.hz == preferredHz) return null
            awaitingRestore = false
        }
        if (sent.widthPoints == request.widthPoints && sent.heightPoints == request.heightPoints &&
            sent.scale == request.scale && sent.hz == request.hz
        ) return null
        sent = request
        return request
    }
}
