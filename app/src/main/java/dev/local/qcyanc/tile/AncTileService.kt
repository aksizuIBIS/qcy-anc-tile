package dev.local.qcyanc.tile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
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

/**
 * クイック設定タイルの共通部分。
 * [kind] が null なら「順に切替」タイル、指定があればそのモードに直接切り替えるタイル。
 */
abstract class BaseAncTileService(private val kind: AncKind?) : TileService() {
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
        if (kind == null) AncController.cycle(this) else AncController.select(this, kind)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun render(s: AncController.UiState) {
        val tile = qsTile ?: return
        if (kind == null) renderCycle(tile, s) else renderFixed(tile, kind, s)
        tile.updateTile()
    }

    /** 順に切替タイル: 現在 (または切替先) のモードを表示する。 */
    private fun renderCycle(tile: Tile, s: AncController.UiState) {
        val shown = s.target ?: s.current?.kind
        tile.label = shown?.label ?: "ノイズ制御"
        tile.icon = Icon.createWithResource(this, iconFor(shown))
        tile.state = if (shown == null || shown == AncKind.NORMAL) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        setSubtitle(tile, s, switchingHere = s.busy)
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = if (s.busy) "切替中" else shown?.label
    }

    /** モード別タイル: 自分のモードが今のモードなら点灯する。 */
    private fun renderFixed(tile: Tile, kind: AncKind, s: AncController.UiState) {
        val switchingHere = s.busy && s.target == kind
        val isOn = if (s.busy && s.target != null) s.target == kind else s.current?.kind == kind
        tile.label = kind.label
        tile.icon = Icon.createWithResource(this, iconFor(kind))
        tile.state = if (isOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        setSubtitle(tile, s, switchingHere)
        if (Build.VERSION.SDK_INT >= 30) tile.stateDescription = if (isOn) "オン" else "オフ"
    }

    private fun setSubtitle(tile: Tile, s: AncController.UiState, switchingHere: Boolean) {
        if (Build.VERSION.SDK_INT < 29) return
        tile.subtitle = when {
            !AncController.isReady(this) -> "タップして設定"
            switchingHere -> "切替中…"
            s.error != null && !s.busy -> "失敗: タップで再試行"
            else -> null
        }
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

        /** 全タイル。状態が変わったら全部に再描画を頼む。 */
        val all: List<Class<out BaseAncTileService>> = listOf(
            NormalTileService::class.java,
            AncOnTileService::class.java,
            TransparencyTileService::class.java,
            AncTileService::class.java,
        )

        fun requestUpdateAll(context: Context) {
            for (cls in all) {
                runCatching { requestListeningState(context, ComponentName(context, cls)) }
            }
        }
    }
}

/** ノーマル (ノイズキャンセリングも外音取り込みもオフ) に切り替えるタイル。 */
class NormalTileService : BaseAncTileService(AncKind.NORMAL)

/** ANC に切り替えるタイル。 */
class AncOnTileService : BaseAncTileService(AncKind.ANC)

/** 外音取り込みに切り替えるタイル。 */
class TransparencyTileService : BaseAncTileService(AncKind.TRANSPARENCY)

/** タップごとに ANC → 外音取り込み → ノーマル → … と順に切り替えるタイル (最初の版)。 */
class AncTileService : BaseAncTileService(null)
