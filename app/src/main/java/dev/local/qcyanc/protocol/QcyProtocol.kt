package dev.local.qcyanc.protocol

/** イヤホンから届いた内容を解釈した結果。 */
sealed interface QcyEvent {
    /** 現在の (または今設定された) ANC 状態。0x17 の応答・エコー・通知。 */
    data class Anc(val state: AncState) : QcyEvent

    /** 0x28 ANC_RESULT: ANC 変更が適用された。 */
    data class AncApplied(val ok: Boolean) : QcyEvent

    /** その他のコマンド (ログ用)。 */
    data class Other(val cmd: Int, val params: ByteArray) : QcyEvent {
        override fun equals(other: Any?) = other is Other && other.cmd == cmd && other.params.contentEquals(params)
        override fun hashCode() = cmd * 31 + params.contentHashCode()
    }
}

/** 受信データの解析結果。[replies] はイヤホンへ返す必要のある ACK。 */
data class Parsed(val events: List<QcyEvent>, val replies: List<ByteArray> = emptyList())

interface QcyProtocol {
    val name: String
    val serviceUuid: String
    val writeUuid: String
    val notifyUuid: String

    /** 接続直後に送る初期化コマンド。 */
    fun handshake(): List<ByteArray>
    fun setAnc(state: AncState): ByteArray
    fun queryAnc(): ByteArray
    fun feed(bytes: ByteArray): Parsed

    companion object {
        const val CMD_ANC = 0x17
        const val CMD_ANC_RESULT = 0x28
        const val CMD_READ = 0xFE

        fun uuid16(short: Int): String = "%08x-0000-1000-8000-00805f9b34fb".format(short)

        /** QCY が BLE 広告の Manufacturer Specific Data に使う Company ID。 */
        const val QCY_COMPANY_ID = 0x521C

        /** `[cmd, len, params...]` が連なったブロック列を解析する (両方式共通)。 */
        fun parseBlocks(data: ByteArray, from: Int, until: Int): List<QcyEvent> {
            val out = ArrayList<QcyEvent>()
            var i = from
            while (i + 1 < until) {
                val cmd = data[i].u()
                val len = data[i + 1].u()
                if (i + 2 + len > until) break
                val params = data.copyOfRange(i + 2, i + 2 + len)
                out += when {
                    cmd == CMD_ANC && len >= 3 -> QcyEvent.Anc(AncState.fromParams(params)!!)
                    cmd == CMD_ANC_RESULT && len >= 1 -> QcyEvent.AncApplied(params[0].u() == 0x01)
                    else -> QcyEvent.Other(cmd, params)
                }
                i += 2 + len
            }
            return out
        }
    }
}

/**
 * 標準方式 (Wuqi 系: MeloBuds N70 / MeloBuds Pro など)。
 * Service 0xA001、Write 0x1001 (write without response)、Notify 0x1002。
 * フレーム: `FF <bodyLen> <cmd> <paramLen> <params…>`、チェックサムなし。
 */
class StandardProtocol : QcyProtocol {
    override val name = "Standard (A001)"
    override val serviceUuid = QcyProtocol.uuid16(0xA001)
    override val writeUuid = QcyProtocol.uuid16(0x1001)
    override val notifyUuid = QcyProtocol.uuid16(0x1002)

    override fun handshake(): List<ByteArray> = emptyList()

    override fun setAnc(state: AncState) = pack(QcyProtocol.CMD_ANC, state.toParams())

    override fun queryAnc() = pack(QcyProtocol.CMD_READ, byteArrayOf(QcyProtocol.CMD_ANC.toByte()))

    override fun feed(bytes: ByteArray): Parsed {
        if (bytes.size < 2 || bytes[0].u() != 0xFF) return Parsed(emptyList())
        val end = minOf(bytes.size, bytes[1].u() + 2)
        return Parsed(QcyProtocol.parseBlocks(bytes, 2, end))
    }

    companion object {
        fun pack(cmd: Int, params: ByteArray): ByteArray {
            val body = byteArrayOf(cmd.toByte(), params.size.toByte()) + params
            return byteArrayOf(0xFF.toByte(), body.size.toByte()) + body
        }
    }
}

/**
 * JieLi RCSP 方式 (MeloBuds N50 など)。
 * Service 0xA002、Write 0x0001、Notify 0x0002。
 * フレーム: `FE DC BA <flags> <opcode> <paramLen BE16> <sn> <payload…> EF`。
 * QCY 独自コマンドは opcode 0xFF のトンネル内に `[cmd, len, params]` として入る。
 */
class JlProtocol : QcyProtocol {
    override val name = "JieLi RCSP (A002)"
    override val serviceUuid = QcyProtocol.uuid16(0xA002)
    override val writeUuid = QcyProtocol.uuid16(0x0001)
    override val notifyUuid = QcyProtocol.uuid16(0x0002)

    private var sn = 0
    private val buf = ArrayList<Byte>()

    private fun nextSn(): Int = sn.also { sn = (sn + 1) and 0xFF }

    fun build(opcode: Int, payload: ByteArray): ByteArray {
        val paramLen = 1 + payload.size
        return HEAD + byteArrayOf(
            FLAG_COMMAND.toByte(), opcode.toByte(),
            (paramLen shr 8).toByte(), paramLen.toByte(), nextSn().toByte(),
        ) + payload + byteArrayOf(TAIL.toByte())
    }

    /** GetTargetInfo (opcode 0x03, mask 0xFFFFFFFF + platform 0)。公式アプリ・QuickyAndroid と同じ初期化。 */
    override fun handshake() = listOf(build(OP_GET_TARGET_INFO, byteArrayOf(-1, -1, -1, -1, 0)))

    override fun setAnc(state: AncState) =
        build(OP_QCY, byteArrayOf(QcyProtocol.CMD_ANC.toByte(), 3) + state.toParams())

    override fun queryAnc() =
        build(OP_QCY, byteArrayOf(QcyProtocol.CMD_READ.toByte(), 1, QcyProtocol.CMD_ANC.toByte()))

    override fun feed(bytes: ByteArray): Parsed {
        buf.addAll(bytes.toList())
        val events = ArrayList<QcyEvent>()
        val replies = ArrayList<ByteArray>()
        while (true) {
            val start = findHead()
            if (start < 0) {
                // ヘッダの途中かもしれない末尾 2 バイトだけ残す
                while (buf.size > 2) buf.removeAt(0)
                break
            }
            repeat(start) { buf.removeAt(0) }
            if (buf.size < 8) break
            val paramLen = (buf[5].u() shl 8) or buf[6].u()
            val total = paramLen + 8
            if (buf.size < total) break
            val frame = ByteArray(total) { buf[it] }
            if (frame[total - 1].u() != TAIL) {
                buf.removeAt(0) // 壊れたフレーム: 1 バイト進めて再同期
                continue
            }
            repeat(total) { buf.removeAt(0) }
            parseFrame(frame, paramLen, events, replies)
        }
        return Parsed(events, replies)
    }

    private fun parseFrame(f: ByteArray, paramLen: Int, events: MutableList<QcyEvent>, replies: MutableList<ByteArray>) {
        val flags = f[3].u()
        val op = f[4].u()
        val isCommand = flags and 0x80 != 0
        val payload: ByteArray
        if (isCommand) {
            // イヤホン側からのプッシュ: [sn][payload]
            val pushSn = f[7].u()
            payload = f.copyOfRange(8, 7 + paramLen)
            if (flags and 0x40 != 0) {
                // 応答要求ありのプッシュには status=0 で ACK を返す
                replies += HEAD + byteArrayOf(0, op.toByte(), 0, 2, 0, pushSn.toByte(), TAIL.toByte())
            }
        } else {
            // 自分のコマンドへの応答: [status][sn][payload]
            if (paramLen < 2) return
            val status = f[7].u()
            if (status != 0) {
                events += QcyEvent.Other(op, byteArrayOf(0xEE.toByte(), status.toByte()))
                return
            }
            payload = f.copyOfRange(9, 7 + paramLen)
        }
        if (op == OP_QCY) events += QcyProtocol.parseBlocks(payload, 0, payload.size)
        else events += QcyEvent.Other(0x100 + op, payload)
    }

    private fun findHead(): Int {
        for (i in 0..buf.size - 3) {
            if (buf[i].u() == 0xFE && buf[i + 1].u() == 0xDC && buf[i + 2].u() == 0xBA) return i
        }
        return -1
    }

    companion object {
        val HEAD = byteArrayOf(0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte())
        const val TAIL = 0xEF
        const val FLAG_COMMAND = 0xC0
        const val OP_GET_TARGET_INFO = 0x03
        const val OP_QCY = 0xFF
    }
}
