package app.yosei.pad.protocol

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

class StillPicturesTest {
    private val independent = Int.MIN_VALUE + 5
    private val band = 0x40000005
    private val inline = byteArrayOf(0, 8, 2, 1, 0, 4, 0x42, 1, 2, 3)
    private val video = byteArrayOf(0, 0, 0, 4, 0x26, 1, 2, 3)
    private val arrivals = mutableListOf<StillPicture>()
    private val requests = mutableListOf<Pair<Int, List<Int>>>()
    private val receiver = StillPictures({ arrivals.add(it) }, { id, missing -> requests.add(id to missing) })

    private fun wire(id: Int, index: Int, count: Int, flags: Int, payload: ByteArray,
                     pts: Long = 120, sent: Long = pts + 91): ByteArray =
        ByteBuffer.allocate(27 + payload.size).put(0x56).put(1).putInt(id).putShort(index.toShort())
            .putShort(count.toShort()).put(flags.toByte()).putLong(pts).putLong(sent).put(payload).array()

    private fun stripe(id: Int, flags: Int, data: List<ByteArray>, groups: Int = 1, group: Int = 0): ByteArray {
        val pieces = data.filterIndexed { i, _ -> i % groups == group }
        val body = ByteArray(pieces.maxOf { it.size })
        var xor = 0
        pieces.forEach { b ->
            xor = xor xor b.size
            for (i in b.indices) body[i] = (body[i].toInt() xor b[i].toInt()).toByte()
        }
        return ByteBuffer.allocate(31 + body.size).put(0x56).put(8).putInt(id)
            .putShort(group.toShort()).putShort(groups.toShort()).putShort(data.size.toShort())
            .put(flags.toByte()).putLong(120).putLong(211).putShort(xor.toShort()).put(body).array()
    }

    private fun ByteArray.send(now: Long = 1000) {
        assertTrue(StillPictures.owns(this, size))
        receiver.accept(this, size, now)
    }

    @Test fun handlesOutOfOrderReuseDuplicatesAndInlineParameterSets() {
        val second = wire(independent, 1, 2, 9, video.copyOfRange(2, 8))
        second.send()
        second.send()
        second.fill(0)
        val first = wire(independent, 0, 2, 11, inline + video.copyOfRange(0, 2))
        first.send()
        first.send()
        val p = arrivals.single()
        assertFalse(p.bands)
        assertTrue(p.final && p.frame.keyframe && p.frame.still)
        assertArrayEquals(video, p.frame.hvccData)
        assertArrayEquals(byteArrayOf(0x42, 1, 2, 3), p.frame.paramSets.single())
        assertEquals(1, receiver.full)
        assertTrue(requests.isEmpty())
    }

    @Test fun interPicturesHoldForPriorBandEvenWhenTheLastBandCompletesFirst() {
        wire(band + 2, 0, 1, 48, video, 122).send()
        wire(band + 1, 0, 1, 16, video, 121).send()
        assertTrue(arrivals.isEmpty())
        wire(band, 0, 1, 19, inline + video).send()
        assertEquals(listOf(120L, 121L, 122L), arrivals.map { it.frame.ptsMicros })
        assertTrue(arrivals.all { it.bands })
        assertEquals(listOf(false, false, true), arrivals.map { it.final })
        assertEquals(3, receiver.passes)
        assertEquals(1, receiver.complete)
    }

    @Test fun newerIndependentFrameSupersedesMissingReferencesResetAcceptsNewIds() {
        wire(band, 0, 2, 19, inline + video).send()
        wire(band + 1, 0, 1, 48, video, 121).send()
        wire(band + 2, 0, 1, 51, inline + video, 123).send()
        wire(band, 1, 2, 17, video).send()
        assertEquals(123L, arrivals.single().frame.ptsMicros)
        receiver.reset()
        wire(band, 0, 1, 51, inline + video).send()
        assertEquals(120L, arrivals.last().frame.ptsMicros)
    }

    @Test fun separateStillAndBandStreamsDoNotBlockEachOther() {
        wire(band + 1, 0, 1, 48, video, 123).send()
        wire(independent, 0, 1, 11, inline + video, 119).send()
        wire(band, 0, 1, 19, inline + video).send()
        assertEquals(listOf(false, true, true), arrivals.map { it.bands })
        assertEquals(1, receiver.full)
        assertEquals(1, receiver.complete)
    }

    @Test fun parityBeforeDataRestoresLostHeaderAndShortTail() {
        val bodies = listOf(inline + video.copyOf(4), video.copyOfRange(4, 7), video.copyOfRange(7, 8))
        for (i in bodies.indices) {
            val id = independent + i
            stripe(id, 11, bodies).send()
            for (k in bodies.indices) {
                if (k != i) wire(id, k, 3, if (k == 0) 11 else 9, bodies[k]).send()
            }
            assertEquals(i + 1, receiver.restored)
            assertArrayEquals(video, arrivals.last().frame.hvccData)
        }
        assertEquals(3, arrivals.size)
    }

    @Test fun parityForFinalBandRepairsMultipleGroupsUnderRandomReordering() {
        val random = Random(35)
        val payloads = List(17) { random.nextBytes(if (it == 16) 7 else 1050) }
        val content = payloads.fold(byteArrayOf()) { a, b -> a + b }
        val data = payloads.mapIndexed { i, bytes -> if (i == 0) inline + bytes else bytes }
        repeat(60) { k ->
            val id = band + k
            val groups = 1 + k % 6
            val packets = (0 until groups).map { stripe(id, 51, data, groups, it) }.toMutableList()
            val lost = (0 until groups).map { g -> (g until data.size step groups).toList().random(random) }
            for (i in data.indices) if (i !in lost) packets.add(wire(id, i, data.size, if (i == 0) 51 else 49, data[i]))
            packets.shuffled(random).forEach { it.send() }
            assertEquals(k + 1, arrivals.size)
            assertArrayEquals(content, arrivals.last().frame.hvccData)
        }
        assertEquals(210, receiver.restored)
        assertEquals(60, receiver.complete)
    }

    @Test fun limitedRepairIncludesTailAndStopsOnCompletion() {
        wire(independent, 0, 4, 11, inline + video).send()
        wire(independent, 2, 4, 9, video).send()
        receiver.tick(20_999, 20)
        assertTrue(requests.isEmpty())
        receiver.tick(21_000, 20)
        assertEquals(independent to listOf(1), requests.single())
        receiver.tick(70_000, 20)
        assertEquals(listOf(1, 3), requests.last().second)
        wire(independent, 1, 4, 9, video).send(71_000)
        wire(independent, 3, 4, 9, video).send(75_000)
        receiver.tick(160_000, 20)
        assertEquals(2, receiver.repairs)
        assertEquals(1, arrivals.size)
    }

    @Test fun noNackStormAndAnExpiredFrameCannotCompleteFromALatePiece() {
        wire(independent, 70, 72, 9, video).send()
        repeat(80) { receiver.tick(1000L + it * 10_000L, 20) }
        assertEquals(3, requests.size)
        assertTrue(requests.all { it.second.size == 32 })
        wire(band, 0, 2, 19, inline + video).send(900_000)
        receiver.tick(1_550_000, 20)
        wire(band, 1, 2, 17, video).send(1_551_000)
        assertTrue(arrivals.isEmpty())
    }

    @Test fun malformedOrHighIdDataCannotBecomeMotionOrCompleteAQuietPicture() {
        val motion = wire(2, 0, 1, 5, video)
        assertFalse(StillPictures.owns(motion, motion.size))
        wire(band, 0, 1, 1, video).send()
        wire(independent, 0, 1, 1, video).send()
        wire(independent, 0, 1, 11, byteArrayOf(1, 7, 2)).send()
        wire(independent, 0, 1, 11, inline).send()
        wire(independent, 0, 1, 11, inline + video, 0).send()
        wire(independent, 0, 1, 11, inline + video, sent = 0).send()
        wire(independent, 0, 4097, 11, inline + video).send()
        wire(independent, 0, 1, 11, ByteArray(1176)).send()
        wire(independent, 1, 1, 11, inline + video).send()
        wire(independent, 0, 2, 11, inline + video).send()
        wire(independent, 1, 2, 9, video, 121).send()
        wire(independent, 1, 2, 9, video, sent = 500L).send()
        assertTrue(arrivals.isEmpty())
        wire(independent, 1, 2, 9, video).send()
        assertEquals(1, arrivals.size)
    }

    @Test fun rejectsShortOrTruncatedPacketsWithoutIndexErrors() {
        val sample = stripe(independent, 11, listOf(inline + video))
        for (j in 0 until sample.size) {
            val short = sample.copyOf(j)
            receiver.accept(short, j, 1)
            receiver.accept(short, j + 1, 2)
            receiver.accept(short, -1, 2)
            assertFalse(StillPictures.owns(short, j + 1))
        }
        assertTrue(arrivals.isEmpty())
    }
}
