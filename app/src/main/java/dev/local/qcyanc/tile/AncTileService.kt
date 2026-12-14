package dev.local.qcyanc.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import dev.local.qcyanc.AncController
import dev.local.qcyanc.MainActivity
import dev.local.qcyanc.R
import dev.local.qcyanc.protocol.AncKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** クイック設定のタイル。タップごとに ANC → 外音取り込み → 通常 → … と切り替える。 */
class AncTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listenJob: Job? = null

    override fun onStartListening() {
        AncController.init(this)
        listenJob?.cancel()
        listenJob = scope.launch { AncController.ui.collect { render(it) } }
    }

    override fun onStopListening() {
        listenJob?.cancel()
        listenJob = null
    }

    override fun onClick() {
        if (!AncController.isReady(this)) {
            openApp()
            return
        }
        AncController.cycle(this)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(s: AncController.UiState) {
        val tile = qsTile ?: return
        val kind = s.target ?: s.current?.kind
        tile.label = kind?.label ?: "ノイズ制御"
        tile.icon = Icon.createWithResource(this, iconFor(kind))
        tile.state = when {
            kind == null || kind == AncKind.NORMAL -> Tile.STATE_INACTIVE
            else -> Tile.STATE_ACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                !AncController.isReady(this) -> "タップして設定"
                s.busy -> "切替中…"
                s.error != null -> "失敗: タップで再試行"
                s.connected -> "接続中"
                else -> null
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            tile.stateDescription = if (s.busy) "切替中" else kind?.label
        }
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        fun iconFor(kind: AncKind?): Int = when (kind) {
            AncKind.ANC -> R.drawable.ic_tile_anc
            AncKind.TRANSPARENCY -> R.drawable.ic_tile_transparency
            else -> R.drawable.ic_tile_normal
        }
    }
}
