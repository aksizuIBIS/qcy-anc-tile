package dev.local.qcyanc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import dev.local.qcyanc.protocol.Hex
import dev.local.qcyanc.protocol.JlProtocol
import dev.local.qcyanc.protocol.QcyEvent
import dev.local.qcyanc.protocol.QcyProtocol
import dev.local.qcyanc.protocol.StandardProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** [retryable] = 接続そのものの失敗 (アドレス変化などで再探索すれば直る可能性がある)。 */
class GattException(message: String, val retryable: Boolean = false) : Exception(message)

/**
 * QCY イヤホンとの BLE GATT 接続 1 本分。GATT 操作は [opLock] で 1 つずつ直列化する。
 * 権限チェックは呼び出し側 (AncController) で済ませている前提。
 */
@SuppressLint("MissingPermission")
class QcyGattClient(
    private val context: Context,
    private val log: (String) -> Unit,
    private val onDisconnected: () -> Unit,
) {
    private val opLock = Mutex()
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    var protocol: QcyProtocol? = null
        private set

    @Volatile var isConnected = false
        private set

    private val _events = MutableSharedFlow<QcyEvent>(
        extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<QcyEvent> = _events

    // 進行中の操作の完了待ち。コールバックから complete される。
    @Volatile private var connWait: CompletableDeferred<Boolean>? = null
    @Volatile private var opWait: CompletableDeferred<Int>? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            log("接続状態 status=$status state=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connWait?.complete(status == BluetoothGatt.GATT_SUCCESS)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val wasConnected = isConnected
                isConnected = false
                connWait?.complete(false)
                opWait?.complete(-1)
                g.close()
                if (gatt === g) gatt = null
                if (wasConnected) onDisconnected()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            log("MTU=$mtu")
            opWait?.complete(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            opWait?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            opWait?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            opWait?.complete(status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) handleIncoming(value)
            opWait?.complete(status)
        }

        @Deprecated("Android 12 以前用")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) handleIncoming(c.value ?: ByteArray(0))
            opWait?.complete(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == notifyChar?.uuid) handleIncoming(value)
        }

        @Deprecated("Android 12 以前用")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (c.uuid == notifyChar?.uuid) handleIncoming(c.value ?: ByteArray(0))
        }
    }

    private fun handleIncoming(value: ByteArray) {
        log("← ${Hex.of(value)}")
        val parsed = protocol?.feed(value) ?: return
        parsed.events.forEach { _events.tryEmit(it) }
        // JieLi のプッシュへの ACK。コールバック内で書くと進行中の GATT 操作と衝突するため、次の送信時にまとめて送る。
        parsed.replies.forEach { reply -> pendingReplies.add(reply) }
    }

    /** コールバック中に溜まった ACK。次の送信時にまとめて送る。 */
    private val pendingReplies = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

    suspend fun connect(device: BluetoothDevice) {
        close()
        log("接続開始 ${device.address}")
        val wait = CompletableDeferred<Boolean>()
        connWait = wait
        val g = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GattException("connectGatt が失敗しました", retryable = true)
        gatt = g
        val ok = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { wait.await() } ?: false
        connWait = null
        if (!ok) {
            close()
            throw GattException("イヤホンに接続できませんでした", retryable = true)
        }

        // MTU は失敗しても続行 (短いフレームしか使わない)
        op("MTU", 3_000, required = false) { g.requestMtu(247) }
        op("サービス探索", 10_000) { g.discoverServices() }

        // A001 があれば標準方式、なければ A002 (JieLi)。N70 など Wuqi 機は A001 と 7033 の両方を持つが、7033 (OTA用) は触らない。
        val proto: QcyProtocol = listOf(StandardProtocol(), JlProtocol()).firstOrNull { p ->
            g.getService(UUID.fromString(p.serviceUuid)) != null
        } ?: run {
            val found = g.services.joinToString { it.uuid.toString().substring(4, 8) }
            close()
            throw GattException("未対応の機種です (サービス: $found)")
        }
        val service = g.getService(UUID.fromString(proto.serviceUuid))
        val w = service.getCharacteristic(UUID.fromString(proto.writeUuid))
        val n = service.getCharacteristic(UUID.fromString(proto.notifyUuid))
        if (w == null || n == null) {
            close()
            throw GattException("${proto.name}: 必要なキャラクタリスティックが見つかりません")
        }
        protocol = proto
        writeChar = w
        notifyChar = n
        log("方式: ${proto.name}")

        g.setCharacteristicNotification(n, true)
        val cccd = n.getDescriptor(CCCD)
        if (cccd != null) {
            op("通知の有効化", 3_000) { writeDescriptorCompat(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) }
        }
        isConnected = true
        proto.handshake().forEach { send(it) }
    }

    /** Notify キャラクタリスティックを Read する (標準方式では設定一式が返ってくる)。 */
    suspend fun readNotifyChar() {
        val g = gatt ?: return
        val n = notifyChar ?: return
        if (n.properties and BluetoothGattCharacteristic.PROPERTY_READ == 0) return
        op("Read", 3_000, required = false) { g.readCharacteristic(n) }
    }

    suspend fun send(bytes: ByteArray) {
        flushReplies()
        write(bytes)
    }

    private suspend fun flushReplies() {
        while (true) write(pendingReplies.poll() ?: return)
    }

    private suspend fun write(bytes: ByteArray) {
        val g = gatt ?: throw GattException("未接続です")
        val c = writeChar ?: throw GattException("未接続です")
        log("→ ${Hex.of(bytes)}")
        val type = if (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        // Write without response でも Android は onCharacteristicWrite を呼ぶ。来なくても致命的ではない。
        op("書き込み", 2_000, required = type == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) {
            writeCharacteristicCompat(g, c, bytes, type)
        }
    }

    /** GATT 操作を 1 つ実行してコールバックを待つ。 */
    private suspend fun op(what: String, timeoutMs: Long, required: Boolean = true, start: () -> Boolean) {
        opLock.withLock {
            if (gatt == null) throw GattException("切断されました")
            val wait = CompletableDeferred<Int>()
            opWait = wait
            try {
                if (!start()) {
                    if (required) throw GattException("$what を開始できませんでした")
                    log("$what: 開始できず (無視)")
                    return
                }
                val status = withTimeoutOrNull(timeoutMs) { wait.await() }
                when {
                    status == -1 -> throw GattException("切断されました")
                    status == null && required -> throw GattException("$what がタイムアウトしました")
                    status != null && status != BluetoothGatt.GATT_SUCCESS && required ->
                        throw GattException("$what 失敗 (status=$status)")
                }
            } finally {
                opWait = null
            }
        }
    }

    fun close() {
        isConnected = false
        gatt?.let {
            runCatching { it.disconnect() }
            runCatching { it.close() }
        }
        gatt = null
        writeChar = null
        notifyChar = null
        protocol = null
        pendingReplies.clear()
        opWait?.complete(-1)
        connWait?.complete(false)
    }

    @Suppress("DEPRECATION")
    private fun writeCharacteristicCompat(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray, type: Int): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, v, type) == BluetoothGatt.GATT_SUCCESS
        } else {
            c.writeType = type
            c.value = v
            g.writeCharacteristic(c)
        }

    @Suppress("DEPRECATION")
    private fun writeDescriptorCompat(g: BluetoothGatt, d: BluetoothGattDescriptor, v: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, v) == BluetoothGatt.GATT_SUCCESS
        } else {
            d.value = v
            g.writeDescriptor(d)
        }

    companion object {
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val CONNECT_TIMEOUT_MS = 10_000L
    }
}
