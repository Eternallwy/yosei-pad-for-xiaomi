package app.yosei.pad.protocol

import java.util.ArrayDeque

/**
 * Bidirectional 16 KiB stop-and-wait clipboard chunk transfer engine matching Mac Yosei v0.9.29
 * (`ClipboardTransfer`, wire tag `0x08`):
 * - DATA (`0x08 0x00`): [0x08, 0x00, id: BE u64, offset: BE u32, total: BE u32, slice (1..16384B)]
 * - ACK  (`0x08 0x01`): [0x08, 0x01, id: BE u64, ackedOffset: BE u32] (`-1` cancels transfer)
 *
 * Payloads <= 16 KiB are sent directly as a single `0x05` frame for minimal latency when no
 * chunked transfer is currently active; larger payloads (images, long text) are streamed in
 * 16 KiB slices paced by peer ACKs so Noise TCP framing stays well below the 64 KiB limit and
 * interactive control/input traffic is never head-of-line blocked.
 */
internal class ClipboardTransferEngine(
    private val sendFrame: (ByteArray) -> Unit,
    private val onItemReceived: (YoseiWire.DecodedClipboardItem) -> Unit
) {
    private class IncomingTransfer(
        val id: Long,
        val total: Int,
        val buffer: ByteArray,
        var received: Int = 0
    )

    private class OutgoingTransfer(
        val id: Long,
        val data: ByteArray,
        val useChunks: Boolean,
        val onComplete: (() -> Unit)?,
        var sent: Int = 0
    )

    private val lock = Any()
    private var nextTransferId = 1L
    private var incoming: IncomingTransfer? = null
    private var outgoing: OutgoingTransfer? = null
    private val pendingOutgoing = ArrayDeque<OutgoingTransfer>()

    fun reset() {
        synchronized(lock) {
            incoming = null
            outgoing = null
            pendingOutgoing.clear()
        }
    }

    /**
     * Enqueues a fully encoded `TAG_CLIPBOARD_ITEM` (`0x05`) payload for transmission.
     * [onComplete] runs once the peer has received the entire item (immediately after direct `0x05`
     * enqueue, or right after the final chunk ACK for chunked `0x08` transfers) so an ordered `⌘V`
     * paste never overtakes a multi-chunk image transfer.
     */
    fun enqueueOutgoing(
        encodedItem: ByteArray,
        peerSupportsChunks: Boolean,
        onComplete: (() -> Unit)? = null
    ) {
        if (encodedItem.size < 4 || encodedItem[0] != YoseiWire.TAG_CLIPBOARD_ITEM) return
        if (encodedItem.size > YoseiWire.CLIPBOARD_MAX_TOTAL_BYTES) return

        val actions = ArrayList<() -> Unit>(2)

        synchronized(lock) {
            val useChunks = peerSupportsChunks && encodedItem.size > YoseiWire.CLIPBOARD_CHUNK_MAX_PAYLOAD
            val transfer = OutgoingTransfer(
                id = nextTransferId++,
                data = encodedItem,
                useChunks = useChunks,
                onComplete = onComplete
            )
            if (outgoing == null) {
                startTransferLocked(transfer, actions)
            } else {
                // Keep at most the latest pending clipboard item to avoid stale backlog
                while (pendingOutgoing.size >= MAX_PENDING_OUTGOING) {
                    pendingOutgoing.removeFirst()
                }
                pendingOutgoing.addLast(transfer)
            }
        }

        for (action in actions) action()
    }

    /**
     * Handles an incoming `TAG_CLIPBOARD_CHUNK` (`0x08`) plaintext frame (either DATA or ACK).
     */
    fun onChunkPacket(plain: ByteArray) {
        val packet = YoseiWire.decodeClipboardChunk(plain) ?: return
        when (packet) {
            is YoseiWire.DecodedClipboardChunkPacket.Data -> handleIncomingData(packet)
            is YoseiWire.DecodedClipboardChunkPacket.Ack -> handleIncomingAck(packet)
        }
    }

    private fun handleIncomingData(pkt: YoseiWire.DecodedClipboardChunkPacket.Data) {
        var frameToSend: ByteArray? = null
        var completedItem: YoseiWire.DecodedClipboardItem? = null
        var completionAck: ByteArray? = null

        synchronized(lock) {
            val cur = if (pkt.offset == 0) {
                IncomingTransfer(
                    id = pkt.transferId,
                    total = pkt.total,
                    buffer = ByteArray(pkt.total),
                    received = 0
                ).also { incoming = it }
            } else {
                incoming
            }

            if (cur == null ||
                cur.id != pkt.transferId ||
                cur.total != pkt.total ||
                cur.received != pkt.offset ||
                pkt.offset + pkt.data.size > cur.total
            ) {
                if (cur != null && cur.id == pkt.transferId) {
                    incoming = null
                }
                frameToSend = YoseiWire.encodeClipboardChunkAck(pkt.transferId, YoseiWire.CLIPBOARD_ACK_CANCEL)
            } else {
                System.arraycopy(pkt.data, 0, cur.buffer, pkt.offset, pkt.data.size)
                cur.received += pkt.data.size
                if (cur.received < cur.total) {
                    frameToSend = YoseiWire.encodeClipboardChunkAck(cur.id, cur.received)
                } else {
                    incoming = null
                    val decoded = YoseiWire.decodeClipboardItem(cur.buffer)
                    if (decoded != null) {
                        completedItem = decoded
                        completionAck = YoseiWire.encodeClipboardChunkAck(cur.id, cur.total)
                    } else {
                        frameToSend = YoseiWire.encodeClipboardChunkAck(cur.id, YoseiWire.CLIPBOARD_ACK_CANCEL)
                    }
                }
            }
        }

        frameToSend?.let(sendFrame)
        completedItem?.let { item ->
            onItemReceived(item)
            completionAck?.let(sendFrame)
        }
    }

    private fun handleIncomingAck(pkt: YoseiWire.DecodedClipboardChunkPacket.Ack) {
        val actions = ArrayList<() -> Unit>(2)

        synchronized(lock) {
            val cur = outgoing ?: return
            if (cur.id != pkt.transferId) return

            if (pkt.ackedOffset == YoseiWire.CLIPBOARD_ACK_CANCEL) {
                outgoing = null
                advanceQueueLocked(actions)
            } else if (pkt.ackedOffset == cur.sent) {
                if (cur.sent < cur.data.size) {
                    sendNextChunkLocked(cur, actions)
                } else {
                    outgoing = null
                    // The completed paste must precede the next pending item, including direct text.
                    // Run both in this order after releasing the transfer lock.
                    cur.onComplete?.let { actions.add(it) }
                    advanceQueueLocked(actions)
                }
            }
        }

        for (action in actions) action()
    }

    private fun advanceQueueLocked(
        actions: MutableList<() -> Unit>
    ) {
        while (outgoing == null && pendingOutgoing.isNotEmpty()) {
            val next = pendingOutgoing.removeFirst()
            startTransferLocked(next, actions)
        }
    }

    private fun startTransferLocked(
        transfer: OutgoingTransfer,
        actions: MutableList<() -> Unit>
    ) {
        if (!transfer.useChunks) {
            actions.add { sendFrame(transfer.data) }
            transfer.onComplete?.let { actions.add(it) }
            return
        }
        outgoing = transfer
        sendNextChunkLocked(transfer, actions)
    }

    private fun sendNextChunkLocked(
        transfer: OutgoingTransfer,
        actions: MutableList<() -> Unit>
    ) {
        val offset = transfer.sent
        val remaining = transfer.data.size - offset
        if (remaining <= 0) return
        val len = remaining.coerceAtMost(YoseiWire.CLIPBOARD_CHUNK_MAX_PAYLOAD)
        transfer.sent = offset + len
        val frame = YoseiWire.encodeClipboardChunkData(
            transferId = transfer.id,
            offset = offset,
            total = transfer.data.size,
            source = transfer.data,
            sliceOffset = offset,
            sliceLength = len
        )
        actions.add { sendFrame(frame) }
    }

    companion object {
        private const val MAX_PENDING_OUTGOING = 2
    }
}
