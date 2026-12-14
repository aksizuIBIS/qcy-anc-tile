package dev.local.qcyanc.protocol

/** ノイズコントロールの大分類。タイルはこの順番で巡回する: ANC → 外音取り込み → 通常 → ANC … */
enum class AncKind(val label: String) {
    ANC("ANC"),
    TRANSPARENCY("外音取り込み"),
    NORMAL("ノイキャンオフ");

    fun next(): AncKind = when (this) {
        ANC -> TRANSPARENCY
        TRANSPARENCY -> NORMAL
        NORMAL -> ANC
    }
}

/**
 * コマンド 0x17 (ANC_SETTING) のパラメータ 3 バイト: mode / サブシーン / レベル。
 *
 * 値は公開されている解析結果 (qcyx, ca-za/N70-RE, N50 protocol doc) に基づく:
 *  - 通常        02 00 00
 *  - ANC         01 <scene> <level>  (Adaptive = 01 05 00, 屋内/通勤/騒音 = 01 01..03 00..02, 風 = 01 04 00)
 *  - 外音取り込み 03 01 <0..6>  または 03 02 00 (音声強調)
 */
data class AncState(val mode: Int, val sub: Int, val level: Int) {
    val kind: AncKind
        get() = when (mode) {
            MODE_ANC -> AncKind.ANC
            MODE_TRANSPARENCY -> AncKind.TRANSPARENCY
            else -> AncKind.NORMAL
        }

    fun toParams(): ByteArray = byteArrayOf(mode.toByte(), sub.toByte(), level.toByte())

    fun encode(): String = "%02x%02x%02x".format(mode, sub, level)

    override fun toString(): String = "${kind.label} (${Hex.of(toParams())})"

    companion object {
        const val MODE_ANC = 0x01
        const val MODE_NORMAL = 0x02
        const val MODE_TRANSPARENCY = 0x03

        val NORMAL = AncState(MODE_NORMAL, 0x00, 0x00)
        val ANC_ADAPTIVE = AncState(MODE_ANC, 0x05, 0x00)
        val ANC_FALLBACK = AncState(MODE_ANC, 0x01, 0x00)
        val TRANSPARENCY_DEFAULT = AncState(MODE_TRANSPARENCY, 0x01, 0x04)

        fun fromParams(p: ByteArray): AncState? =
            if (p.size >= 3) AncState(p[0].u(), p[1].u(), p[2].u()) else null

        fun decode(s: String?): AncState? {
            if (s == null || s.length != 6) return null
            return runCatching {
                AncState(s.substring(0, 2).toInt(16), s.substring(2, 4).toInt(16), s.substring(4, 6).toInt(16))
            }.getOrNull()
        }
    }
}

internal fun Byte.u(): Int = toInt() and 0xFF

object Hex {
    fun of(b: ByteArray): String = b.joinToString(" ") { "%02x".format(it.u()) }
}
