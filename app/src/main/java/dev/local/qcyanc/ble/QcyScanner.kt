package dev.local.qcyanc.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import dev.local.qcyanc.protocol.QcyProtocol
import dev.local.qcyanc.protocol.u
import kotlinx.coroutines.delay

data class FoundEarbuds(
    val device: BluetoothDevice,
    val name: String?,
    val vendorId: Int,
    val rssi: Int,
) {
    val address: String get() = device.address
}

/** QCY の Company ID (0x521C) を広告しているイヤホンを探す。 */
@SuppressLint("MissingPermission")
object QcyScanner {
    /** [durationMs] だけスキャンして見つかった機器を返す。[onFound] は見つかるたびに呼ばれる。 */
    suspend fun scan(
        adapter: BluetoothAdapter,
        durationMs: Long,
        stopWhen: (FoundEarbuds) -> Boolean = { false },
        onFound: (FoundEarbuds) -> Unit = {},
    ): List<FoundEarbuds> {
        val scanner = adapter.bluetoothLeScanner ?: return emptyList()
        val found = LinkedHashMap<String, FoundEarbuds>()
        var done = false
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val data = result.scanRecord?.getManufacturerSpecificData(QcyProtocol.QCY_COMPANY_ID) ?: return
                val vendor = if (data.size >= 2) (data[0].u() shl 8) or data[1].u() else -1
                val item = FoundEarbuds(result.device, result.scanRecord?.deviceName ?: result.device.name, vendor, result.rssi)
                val isNew = !found.containsKey(item.address)
                found[item.address] = item
                if (isNew) onFound(item)
                if (stopWhen(item)) done = true
            }
        }
        // 空データの Manufacturer フィルタ = Company ID だけで一致。画面オフ中のスキャンにもフィルタが必要。
        val filter = ScanFilter.Builder().setManufacturerData(QcyProtocol.QCY_COMPANY_ID, ByteArray(0)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, cb)
        try {
            var waited = 0L
            while (waited < durationMs && !done) {
                delay(100)
                waited += 100
            }
        } finally {
            runCatching { scanner.stopScan(cb) }
        }
        return found.values.sortedByDescending { it.rssi }
    }
}
