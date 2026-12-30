package app.yosei.pad

import app.yosei.pad.TabletClip.Kind
import app.yosei.pad.protocol.ClipboardTransferEngine
import app.yosei.pad.protocol.YoseiWire
import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class TabletClipTest {
    @Test fun noFileUriOrMixedFileCanBeCoercedIntoText() {
        assertEquals(Kind.TEXT, TabletClip.classify(null, null, false, true, false))
        assertEquals(Kind.LINK, TabletClip.classify("https", null, true, false, true))
        assertEquals(Kind.IMAGE, TabletClip.classify("content", "image/png", false, true, true))
        assertEquals(Kind.IMAGE, TabletClip.classify("content", null, true, false, true))
        assertEquals(Kind.IMAGE, TabletClip.classify("content", "application/octet-stream", true, false, true))
        assertEquals(Kind.UNSUPPORTED, TabletClip.classify("content", "application/pdf", true, true, true))
        assertEquals(Kind.UNSUPPORTED, TabletClip.classify("content", null, false, true, true))
        assertEquals(Kind.UNSUPPORTED, TabletClip.classify("file", "image/jpeg", true, true, true))
        assertEquals(Kind.UNSUPPORTED, TabletClip.classify("intent", "text/plain", false, true, true))
        assertEquals(Kind.UNSUPPORTED, TabletClip.classify(null, null, false, false, false))
    }

    @Test fun boundedReaderHandlesTheLimitUnknownLengthsAndNoProgress() {
        val raw = ByteArray(16_390) { (it % 251).toByte() }
        assertArrayEquals(raw, TabletClip.readBounded(ByteArrayInputStream(raw), raw.size))
        assertNull(TabletClip.readBounded(ByteArrayInputStream(raw), raw.size - 1))
        assertNull(TabletClip.readBounded(ByteArrayInputStream(ByteArray(0))))
        assertNull(TabletClip.readBounded(object : InputStream() {
            override fun read(): Int = -1
            override fun read(bytes: ByteArray, off: Int, len: Int) = 0
        }))
    }

    private class Conversation {
        val events = mutableListOf<String>()
        lateinit var chunk: YoseiWire.DecodedClipboardChunkPacket.Data
        val engine = ClipboardTransferEngine({ packet ->
            if (packet[0] == YoseiWire.TAG_CLIPBOARD_CHUNK) {
                chunk = YoseiWire.decodeClipboardChunk(packet) as YoseiWire.DecodedClipboardChunkPacket.Data
                events += "data-${chunk.offset}"
            } else {
                events += "direct"
            }
        }, { error("Unexpected remote item") })

        fun image() = engine.enqueueOutgoing(YoseiWire.encodeClipboardImage(ByteArray(20_480), "a.png"), true) {
            events += "paste-image"
        }
        fun text(id: Int) = engine.enqueueOutgoing(YoseiWire.encodeClipboardText("hello-$id"), true) {
            events += "paste-$id"
        }
        fun ack(id: Long = chunk.transferId, end: Int = chunk.offset + chunk.data.size) =
            engine.onChunkPacket(YoseiWire.encodeClipboardChunkAck(id, end))
    }

    @Test fun finalImageAckPastesBeforeEitherQueuedTextItemIsSent() {
        val c = Conversation()
        c.image()
        c.text(1)
        c.text(2)
        c.ack(end = 900)
        c.ack(id = c.chunk.transferId + 1)
        assertEquals(listOf("data-0"), c.events)
        c.ack()
        assertEquals(listOf("data-0", "data-16384"), c.events)
        c.ack()
        c.ack()
        assertEquals(listOf("data-0", "data-16384", "paste-image", "direct", "paste-1", "direct", "paste-2"), c.events)
    }

    @Test fun cancelledTransferAndDelayedAckCannotPasteAnAbandonedDrop() {
        val c = Conversation()
        c.image()
        c.text(1)
        c.ack(end = YoseiWire.CLIPBOARD_ACK_CANCEL)
        assertEquals(listOf("data-0", "direct", "paste-1"), c.events)
        c.image()
        c.ack()
        val old = c.chunk
        c.engine.reset()
        c.image()
        c.ack(id = old.transferId, end = old.total)
        assertFalse("paste-image" in c.events)
        c.ack()
        c.ack()
        assertEquals(1, c.events.count { it == "paste-image" })
    }
}
