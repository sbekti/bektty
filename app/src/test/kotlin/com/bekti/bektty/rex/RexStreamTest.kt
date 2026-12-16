package com.bekti.bektty.rex

import com.bekti.bektty.session.ConnectFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RexStreamTest {
    private val nonce = 1234567890123uL

    /** A snapshot with one 3-byte record and a finish record, as Rex opens a new stream with. */
    private val snapshot = "GHOSTSNP".toByteArray() + byteArrayOf(1, 0) +
        record(tag = 1, payload = byteArrayOf(9, 9, 9)) + record(tag = 6, payload = byteArrayOf())

    private fun record(tag: Int, payload: ByteArray): ByteArray =
        byteArrayOf(tag.toByte(), 0, payload.size.toByte(), 0, 0, 0, 0, 0, 0, 0) + payload

    private fun message(json: String, nonce: ULong = this.nonce) = "\u001b_rex1;$nonce;$json\u001b\\".toByteArray()

    private fun RexStreamDecoder.feedAll(vararg chunks: ByteArray) = chunks.flatMap { feed(it) }

    private fun List<RexOutput>.text() = filterIsInstance<RexOutput.Bytes>().joinToString("") {
        it.bytes.decodeToString()
    }

    @Test fun collectsTheSnapshotWhereverTheChunksSplitIt() {
        val stream = snapshot + "hello".toByteArray()
        for (split in 1 until stream.size) {
            val out = RexStreamDecoder(
                nonce
            ).feedAll(stream.copyOfRange(0, split), stream.copyOfRange(split, stream.size))
            assertEquals("split at $split", "hello", out.text())
            assertArrayEquals("split at $split", snapshot, out.filterIsInstance<RexOutput.Snapshot>().single().bytes)
        }
    }

    @Test fun readsTheSnapshotAndSizeThatRexSends() {
        val out = RexStreamDecoder(REX_NONCE).feed(rexStream())
        assertEquals(2, out.size)
        assertEquals(REX_SNAPSHOT_BYTES, (out[0] as RexOutput.Snapshot).bytes.size)
        assertEquals(RexOutput.Size(80, 24, null), out[1])
    }

    @Test fun takesOutItsOwnMessagesAndKeepsLookAlikesAProgramPrinted() {
        val printed = message("""{"type":"resize","cols":1,"rows":1}""", nonce = 7uL)
        val out = RexStreamDecoder(nonce).feedAll(
            snapshot + message("""{"type":"resize","cols":120,"rows":40,"owner":"client:a"}""") +
                "a".toByteArray() + printed + message("""{"type":"child_exited","exit_code":0}""")
        )
        assertTrue(out[0] is RexOutput.Snapshot)
        assertEquals(RexOutput.Size(120, 40, "client:a"), out[1])
        assertEquals("a" + printed.decodeToString(), out.text())
    }

    @Test fun waitsForTheRestOfAMessageSplitAcrossChunks() {
        val whole = message("""{"type":"resize","cols":80,"rows":24}""") + "b".toByteArray()
        for (split in 1 until whole.size) {
            val out = RexStreamDecoder(
                nonce
            ).feedAll(snapshot + whole.copyOfRange(0, split), whole.copyOfRange(split, whole.size))
            assertTrue("split at $split", RexOutput.Size(80, 24, null) in out)
            assertEquals("split at $split", "b", out.text())
        }
    }

    @Test fun refusesAStreamThatIsNotASnapshot() {
        val failure = runCatching { RexStreamDecoder(nonce).feed("hello".toByteArray()) }.exceptionOrNull()
        assertEquals(ConnectFailure.Reason.Rex, (failure as ConnectFailure).reason)
    }

    @Test fun encodesTheHandshakeAsRexDescribesIt() {
        val token = ByteArray(16) { it.toByte() }
        assertArrayEquals(byteArrayOf(1) + token, RexStream.hello(token))
        assertArrayEquals(
            byteArrayOf(2) + token + byteArrayOf(0x34, 0x12, 0, 0, 0, 0, 0, 0),
            RexStream.resume(token, 0x1234)
        )
        val welcome = byteArrayOf(0x81.toByte()) + token + ByteArray(7) +
            byteArrayOf(0xcb.toByte(), 0x04, 0xfb.toByte(), 0x71, 0x1f, 0x01, 0, 0)
        val accepted = RexStream.welcome(welcome) as RexStream.Welcome.Accepted
        assertArrayEquals(token, accepted.token)
        assertEquals(nonce, accepted.nonce)
        assertEquals(3, (RexStream.welcome(byteArrayOf(0x82.toByte(), 3)) as RexStream.Welcome.Rejected).reason)
    }

    companion object {
        // stream.bin is the start of a real Rex 1.0.1 terminal stream: a snapshot of 30 styled lines on
        // an 80x24 terminal that has set its title and bracketed paste, then the resize message.
        private const val REX_NONCE = 7166531971255920949uL
        private const val REX_SNAPSHOT_BYTES = 2751

        fun rexStream(): ByteArray = RexStreamTest::class.java.getResourceAsStream("stream.bin")!!.readBytes()

        /** The snapshot that opens [rexStream]. */
        fun rexSnapshot(): ByteArray =
            RexStreamDecoder(REX_NONCE).feed(rexStream()).filterIsInstance<RexOutput.Snapshot>().single().bytes
    }
}
