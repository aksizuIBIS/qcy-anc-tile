package dev.local.qcyanc

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.local.qcyanc.ble.GattException
import dev.local.qcyanc.ble.QcyGattClient
import dev.local.qcyanc.ble.QcyScanner
import dev.local.qcyanc.protocol.AncKind
import dev.local.qcyanc.protocol.AncState
import dev.local.qcyanc.protocol.QcyEvent
import dev.local.qcyanc.protocol.StandardProtocol
import dev.local.qcyanc.tile.BaseAncTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * アプリ全体で 1 つの ANC 制御役。タイル・画面・サービスはここを呼ぶだけ。
 * 状態はすべてメインスレッドで変更する。
 */
object AncController {
    data class UiState(
        /** イヤホンから確認できた現在の状態 (未接続時は最後に分かった状態)。 */
        val current: AncState? = null,
        /** 切替中の目標。null = 切替中でない。 */
        val target: AncKind? = null,
        val busy: Boolean = false,
        val connected: Boolean = false,
        val protocolName: String? = null,
        val error: String? = null,
    )

    private const val TAG = "QcyAnc"
    private const val MIN_SET_INTERVAL_MS = 1_600L   // ファームは約 1.5 秒以内の連続変更を捨てる
    private const val ECHO_TIMEOUT_MS = 2_000L       // 変更のエコーは通常 0.5 秒以内に返る
    private const val RESULT_TIMEOUT_MS = 7_000L     // 適用完了 (0x28) まで: 外音取り込み ~3 秒、Adaptive ~6.5 秒
    private const val AFTER_RESULT_GAP_MS = 300L     // 0x28 を受けてから次を送るまでの余裕
    private const val IDLE_DISCONNECT_MS = 30_000L   // 連打に備えて少しの間つないだままにする

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui
    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs

    private lateinit var app: Context
    lateinit var prefs: Prefs
        private set

    private var client: QcyGattClient? = null
    private var eventJob: Job? = null
    private var worker: Job? = null
    private var idleJob: Job? = null
    private var cachedDevice: BluetoothDevice? = null
    private var lastSetAt = 0L
    /** 送った変更の適用完了 (0x28) 待ち。値は送信時刻。イヤホンは完了まで次の変更を受け付けない。 */
    private val awaitingResult = MutableStateFlow<Long?>(null)

    /** 切替先。worker が到達したら null に戻す。 */
    private var goal: AncKind? = null
    /** まだ目標に反映していない「次へ」の回数。現在の状態を確認してから worker が解決する。 */
    private var pendingSteps = 0
    private var refreshRequested = false

    fun init(context: Context) {
        if (::app.isInitialized) return
        app = context.applicationContext
        prefs = Prefs(app)
        _ui.value = UiState(current = prefs.lastState)
        scope.launch {
            ui.collect { BaseAncTileService.requestUpdateAll(app) }
        }
    }

    fun missingPermissions(context: Context): List<String> {
        val needed = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    }

    fun isReady(context: Context): Boolean {
        init(context)
        return missingPermissions(context).isEmpty() && prefs.deviceAddress != null
    }

    /** タイル: ANC → 外音取り込み → 通常 → … と 1 つ進める。切替中の連打は目標をさらに進める。 */
    fun cycle(context: Context) {
        init(context)
        val g = goal
        if (g != null) goal = g.next() else pendingSteps++
        var shown = goal ?: _ui.value.current?.kind ?: AncKind.NORMAL
        repeat(pendingSteps) { shown = shown.next() }
        startWork(shown)
    }

    fun select(context: Context, kind: AncKind) {
        init(context)
        pendingSteps = 0
        goal = kind
        startWork(kind)
    }

    fun refresh(context: Context) {
        init(context)
        refreshRequested = true
        startWork(null)
    }

    fun setDevice(context: Context, device: BluetoothDevice, name: String?, vendorId: Int) {
        init(context)
        disconnect()
        cachedDevice = device
        prefs.deviceAddress = device.address
        prefs.deviceName = name
        prefs.vendorId = vendorId
        log("イヤホンを登録: ${name ?: "?"} ${device.address} vendor=0x%04x".format(vendorId))
    }

    private fun startWork(target: AncKind?) {
        idleJob?.cancel()
        _ui.update { it.copy(target = target ?: it.target, busy = true, error = null) }
        startKeepAlive()
        if (worker?.isActive != true) worker = scope.launch { runWorker() }
    }

    private suspend fun runWorker() {
        try {
            val wasConnected = client?.isConnected == true
            val c = ensureConnected()
            if (refreshRequested && wasConnected) query(c)
            refreshRequested = false
            while (true) {
                if (pendingSteps > 0) {
                    var k = goal ?: _ui.value.current?.kind ?: AncKind.NORMAL
                    repeat(pendingSteps) { k = k.next() }
                    pendingSteps = 0
                    goal = k
                }
                val g = goal ?: break
                _ui.update { it.copy(target = g) }
                if (_ui.value.current?.kind != g) apply(c, g)
                if (goal == g) goal = null // 途中で目標が変わっていなければ完了
            }
            _ui.update { it.copy(busy = false, target = null, error = null) }
        } catch (e: Exception) {
            log("エラー: ${e.message}")
            Log.w(TAG, "ANC 切替失敗", e)
            goal = null
            pendingSteps = 0
            refreshRequested = false
            _ui.update { it.copy(busy = false, target = null, error = e.message ?: e.javaClass.simpleName) }
        }
        idleJob = scope.launch {
            delay(IDLE_DISCONNECT_MS)
            disconnect()
        }
    }

    private suspend fun apply(c: QcyGattClient, kind: AncKind) {
        val proto = c.protocol ?: throw GattException("未接続です")
        var target = prefs.preset(kind)
        var resent = false
        var fellBack = false
        while (true) {
            waitUntilReady()
            log("${kind.label} に切替: $target${if (resent) " (再送)" else ""}")
            awaitingResult.value = SystemClock.elapsedRealtime()
            // 応答として扱うのはエコー (0x17) だけ。0x28 は前の変更の遅れた完了通知のことがある。
            val echo = awaitEvent(c, ECHO_TIMEOUT_MS, { it is QcyEvent.Anc }) {
                c.send(proto.setAnc(target))
            } as QcyEvent.Anc?
            lastSetAt = SystemClock.elapsedRealtime()
            val after: AncState?
            if (echo != null) {
                if (echo.state.kind == kind) return // 成功。適用完了 (0x28) は次の送信前に待つ
                after = echo.state
            } else {
                awaitingResult.value = null // 無視された変更の完了通知は来ない
                if (!resent) {
                    log("エコーなし → 1 回だけ再送します")
                    resent = true
                    continue
                }
                after = query(c)
                if (after?.kind == kind) return
            }
            // ANC のシーン値が機種に合わない場合に 1 度だけ別の値で試す
            if (kind == AncKind.ANC && !fellBack && target != AncState.ANC_FALLBACK) {
                log("ANC 値 $target が受け付けられなかったので ${AncState.ANC_FALLBACK} で再試行")
                target = AncState.ANC_FALLBACK
                fellBack = true
                resent = false
                continue
            }
            throw GattException(
                if (after == null) "イヤホンが応答しません" else "切り替わりませんでした (現在: ${after.kind.label})"
            )
        }
    }

    /** 前の変更の適用完了 (0x28) を待つ。届かなければ最低間隔だけ空ける。 */
    private suspend fun waitUntilReady() {
        val since = awaitingResult.value
        if (since != null) {
            val remaining = since + RESULT_TIMEOUT_MS - SystemClock.elapsedRealtime()
            val done = remaining > 0 &&
                withTimeoutOrNull(remaining) { awaitingResult.first { it == null } } != null
            if (done) {
                delay(AFTER_RESULT_GAP_MS)
                return
            }
            log("前の変更の適用完了が届かないまま続行します")
            awaitingResult.value = null
        }
        val wait = lastSetAt + MIN_SET_INTERVAL_MS - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
    }

    /** 現在の ANC 状態を問い合わせる。分からなければ null。 */
    private suspend fun query(c: QcyGattClient): AncState? {
        val proto = c.protocol ?: return null
        val ev = awaitEvent(c, 2_500, { it is QcyEvent.Anc }) { c.send(proto.queryAnc()) }
            ?: if (proto is StandardProtocol) awaitEvent(c, 2_500, { it is QcyEvent.Anc }) { c.readNotifyChar() } else null
        return (ev as? QcyEvent.Anc)?.state
    }

    /** [action] を実行し、条件に合うイベントを待つ。購読を先に始めてから送るので取りこぼさない。 */
    private suspend fun awaitEvent(
        c: QcyGattClient, timeoutMs: Long, match: (QcyEvent) -> Boolean, action: suspend () -> Unit,
    ): QcyEvent? = coroutineScope {
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(timeoutMs) { c.events.first(match) }
        }
        action()
        waiter.await()
    }

    private suspend fun ensureConnected(): QcyGattClient {
        client?.takeIf { it.isConnected }?.let { return it }
        val missing = missingPermissions(app)
        if (missing.isNotEmpty()) throw GattException("Bluetooth の権限がありません。アプリを開いて許可してください")
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: throw GattException("Bluetooth が使えません")
        if (!adapter.isEnabled) throw GattException("Bluetooth がオフです")
        val address = prefs.deviceAddress ?: throw GattException("アプリを開いてイヤホンを選んでください")

        client?.close()
        awaitingResult.value = null
        val c = QcyGattClient(app, ::log) {
            scope.launch { _ui.update { it.copy(connected = false) } }
        }
        client = c
        eventJob?.cancel()
        eventJob = scope.launch {
            c.events.collect { ev ->
                when (ev) {
                    is QcyEvent.Anc -> {
                        prefs.lastState = ev.state
                        prefs.learn(ev.state)
                        _ui.update { it.copy(current = ev.state) }
                    }
                    is QcyEvent.AncApplied -> {
                        log("適用完了 ok=${ev.ok}")
                        awaitingResult.value = null
                    }
                    is QcyEvent.Other -> Unit
                }
            }
        }

        val device = cachedDevice?.takeIf { it.address == address } ?: adapter.getRemoteDevice(address)
        try {
            c.connect(device)
        } catch (e: GattException) {
            if (!e.retryable) throw e
            // BLE のアドレスが変わった / キャッシュがない場合に備えて、少しだけ探し直す
            log("${e.message} → 周辺を再探索します")
            val vendor = prefs.vendorId
            val found = QcyScanner.scan(adapter, 6_000, stopWhen = { it.address == address })
            val pick = found.firstOrNull { it.address == address }
                ?: found.firstOrNull { vendor >= 0 && it.vendorId == vendor }
                ?: found.singleOrNull()
                ?: throw GattException("イヤホンが見つかりません (ケースから出していますか？)")
            cachedDevice = pick.device
            prefs.deviceAddress = pick.address
            c.connect(pick.device)
        }
        _ui.update { it.copy(connected = true, protocolName = c.protocol?.name) }
        query(c)
        return c
    }

    fun disconnect() {
        idleJob?.cancel()
        eventJob?.cancel()
        client?.close()
        client = null
        awaitingResult.value = null
        if (::app.isInitialized) _ui.update { it.copy(connected = false) }
    }

    private fun startKeepAlive() {
        // BLE 通信中にプロセスが止められないよう短命の前景サービスを立てる。
        // 端末の制限で起動できなくても、処理自体はこのオブジェクトのスコープで続行する。
        try {
            app.startForegroundService(Intent(app, KeepAliveService::class.java))
        } catch (e: Exception) {
            log("前景サービスを起動できませんでした (${e.javaClass.simpleName})。そのまま続行します")
        }
    }

    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun log(msg: String) {
        Log.d(TAG, msg)
        val line = "${synchronized(timeFmt) { timeFmt.format(Date()) }} $msg"
        _logs.update { (it + line).takeLast(300) }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
