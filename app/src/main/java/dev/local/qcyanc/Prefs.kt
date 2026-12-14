package dev.local.qcyanc

import android.content.Context
import android.content.SharedPreferences
import dev.local.qcyanc.protocol.AncKind
import dev.local.qcyanc.protocol.AncState

/** 選んだイヤホンと、最後に分かった状態・各モードのプリセットを保存する。 */
class Prefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("qcyanc", Context.MODE_PRIVATE)

    var deviceAddress: String?
        get() = sp.getString("address", null)
        set(v) = sp.edit().putString("address", v).apply()

    var deviceName: String?
        get() = sp.getString("name", null)
        set(v) = sp.edit().putString("name", v).apply()

    /** 広告の Manufacturer Data 先頭 2 バイト。アドレスが変わった時の再探索に使う。-1 = 不明。 */
    var vendorId: Int
        get() = sp.getInt("vendor", -1)
        set(v) = sp.edit().putInt("vendor", v).apply()

    var lastState: AncState?
        get() = AncState.decode(sp.getString("last", null))
        set(v) = sp.edit().putString("last", v?.encode()).apply()

    /** ANC / 外音取り込みで送る値。イヤホンや公式アプリで設定された値を見たら覚える。 */
    fun preset(kind: AncKind): AncState = when (kind) {
        AncKind.ANC -> AncState.decode(sp.getString("preset_anc", null)) ?: AncState.ANC_ADAPTIVE
        AncKind.TRANSPARENCY -> AncState.decode(sp.getString("preset_trans", null)) ?: AncState.TRANSPARENCY_DEFAULT
        AncKind.NORMAL -> AncState.NORMAL
    }

    fun learn(state: AncState) {
        when (state.kind) {
            AncKind.ANC -> sp.edit().putString("preset_anc", state.encode()).apply()
            AncKind.TRANSPARENCY -> sp.edit().putString("preset_trans", state.encode()).apply()
            AncKind.NORMAL -> Unit
        }
    }
}
