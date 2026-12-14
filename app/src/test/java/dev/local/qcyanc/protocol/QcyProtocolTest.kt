package dev.local.qcyanc.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QcyProtocolTest {
    private fun hex(s: String): ByteArray =
        s.split(" ").filter { it.isNotBlank() }.map { it.toInt(16).toByte() }.toByteArray()

    private fun assertBytes(expected: String, actual: ByteArray) =
        assertEquals(expected, Hex.of(actual))

    // ---- 標準方式 (N70 / MeloBuds Pro) ----

    @Test fun standardFrames() {
        val p = StandardProtocol()
        assertBytes("ff 05 17 03 02 00 00", p.setAnc(AncState.NORMAL))
        assertBytes("ff 05 17 03 01 05 00", p.setAnc(AncState.ANC_ADAPTIVE))
        assertBytes("ff 05 17 03 03 01 04", p.setAnc(AncState.TRANSPARENCY_DEFAULT))
        assertBytes("ff 03 fe 01 17", p.queryAnc())
        assertTrue(p.handshake().isEmpty())
    }

    @Test fun standardUuids() {
        val p = StandardProtocol()
        assertEquals("0000a001-0000-1000-8000-00805f9b34fb", p.serviceUuid)
        assertEquals("00001001-0000-1000-8000-00805f9b34fb", p.writeUuid)
        assertEquals("00001002-0000-1000-8000-00805f9b34fb", p.notifyUuid)
    }

    @Test fun standardParsesEchoAndResult() {
        val p = StandardProtocol()
        assertEquals(listOf(QcyEvent.Anc(AncState(1, 5, 0))), p.feed(hex("ff 05 17 03 01 05 00")).events)
        assertEquals(listOf(QcyEvent.AncApplied(true)), p.feed(hex("ff 03 28 01 01")).events)
    }

    @Test fun standardParsesSettingsBlob() {
        // qcyx に載っている 1002 の Read 応答の冒頭 (0x30 = 48 バイトのボディ、ここでは途中まで)
        val blob = hex("ff 30 2c 04 00 01 01 01 08 03 24 24 0f 09 01 02 17 03 03 02 00")
        val events = StandardProtocol().feed(blob).events
        assertTrue(events.contains(QcyEvent.Anc(AncState(3, 2, 0))))
        assertEquals(AncKind.TRANSPARENCY, events.filterIsInstance<QcyEvent.Anc>().single().state.kind)
    }

    @Test fun standardIgnoresGarbage() {
        assertTrue(StandardProtocol().feed(hex("00 01 02")).events.isEmpty())
        assertTrue(StandardProtocol().feed(hex("ff")).events.isEmpty())
    }

    // ---- JieLi 方式 (N50 など) ----

    @Test fun jlFrames() {
        val p = JlProtocol()
        assertBytes("fe dc ba c0 03 00 06 00 ff ff ff ff 00 ef", p.handshake().single())
        assertBytes("fe dc ba c0 ff 00 06 01 17 03 02 00 00 ef", p.setAnc(AncState.NORMAL))
        assertBytes("fe dc ba c0 ff 00 04 02 fe 01 17 ef", p.queryAnc())
        assertBytes("fe dc ba c0 ff 00 06 03 17 03 01 05 00 ef", p.setAnc(AncState.ANC_ADAPTIVE))
    }

    @Test fun jlParsesResponse() {
        val p = JlProtocol()
        val parsed = p.feed(hex("fe dc ba 00 ff 00 07 00 01 17 03 03 01 04 ef"))
        assertEquals(listOf(QcyEvent.Anc(AncState(3, 1, 4))), parsed.events)
        assertTrue(parsed.replies.isEmpty())
    }

    @Test fun jlReassemblesSplitFramesAndSkipsJunk() {
        val p = JlProtocol()
        assertTrue(p.feed(hex("00 11 fe dc ba 00 ff 00")).events.isEmpty())
        val parsed = p.feed(hex("07 00 05 17 03 02 00 00 ef fe dc ba 00 ff 00 05 00 06 28 01 01 ef"))
        assertEquals(listOf(QcyEvent.Anc(AncState.NORMAL), QcyEvent.AncApplied(true)), parsed.events)
    }

    @Test fun jlAcksPushThatWantsResponse() {
        val p = JlProtocol()
        val parsed = p.feed(hex("fe dc ba c0 ff 00 06 2a 17 03 01 05 00 ef"))
        assertEquals(listOf(QcyEvent.Anc(AncState.ANC_ADAPTIVE)), parsed.events)
        assertBytes("fe dc ba 00 ff 00 02 00 2a ef", parsed.replies.single())
    }

    @Test fun jlDropsErrorStatus() {
        val events = JlProtocol().feed(hex("fe dc ba 00 ff 00 02 01 05 ef")).events
        assertTrue(events.none { it is QcyEvent.Anc })
    }

    // ---- 状態 ----

    @Test fun cycleOrder() {
        assertEquals(AncKind.TRANSPARENCY, AncKind.ANC.next())
        assertEquals(AncKind.NORMAL, AncKind.TRANSPARENCY.next())
        assertEquals(AncKind.ANC, AncKind.NORMAL.next())
    }

    @Test fun stateRoundTrip() {
        val s = AncState(1, 3, 2)
        assertEquals(s, AncState.decode(s.encode()))
        assertEquals(null, AncState.decode("zz"))
    }
}
