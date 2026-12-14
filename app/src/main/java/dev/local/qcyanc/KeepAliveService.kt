package dev.local.qcyanc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BLE で切替えている数秒〜数十秒の間だけプロセスを生かしておく前景サービス。
 * 切替が終わり接続が切れたら (または 2 分経ったら) 自分で止まる。
 */
class KeepAliveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "ANC 切替中", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
            }
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_tile_anc)
            .setContentTitle("イヤホンと通信中")
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(ID, notification)
            }
        } catch (e: Exception) {
            AncController.log("前景サービス開始失敗 (${e.javaClass.simpleName})")
            stopSelf()
            return START_NOT_STICKY
        }

        AncController.init(this)
        watcher?.cancel()
        watcher = scope.launch {
            withTimeoutOrNull(120_000) {
                delay(500)
                AncController.ui.first { !it.busy && !it.connected }
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val CHANNEL = "anc_work"
        const val ID = 1
    }
}
