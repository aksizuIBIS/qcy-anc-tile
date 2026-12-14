package dev.local.qcyanc

import android.app.Activity
import android.app.StatusBarManager
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.local.qcyanc.ble.QcyScanner
import dev.local.qcyanc.protocol.AncKind
import dev.local.qcyanc.update.Updater
import dev.local.qcyanc.tile.AncOnTileService
import dev.local.qcyanc.tile.AncTileService
import dev.local.qcyanc.tile.BaseAncTileService
import dev.local.qcyanc.tile.NormalTileService
import dev.local.qcyanc.tile.TransparencyTileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** 初回設定と動作確認用の画面。普段はタイルだけ使えばよい。 */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var statusText: TextView
    private lateinit var permButton: Button
    private lateinit var scanButton: Button
    private lateinit var foundList: LinearLayout
    private lateinit var logText: TextView
    /** イヤホン登録前は押せない動作確認ボタン。 */
    private val testButtons = ArrayList<Button>()
    private var scanning = false
    private lateinit var updateText: TextView
    private lateinit var updateButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AncController.init(this)

        val pad = dp(16)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun section(title: String) = root.addView(TextView(this).apply {
            text = title
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(20), 0, dp(6))
        })
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }

        // アップデート (新しい版があるときだけボタンが出る)
        updateText = TextView(this).apply { textSize = 13f }
        root.addView(updateText)
        updateButton = button("更新する") { onUpdateClicked() }.apply { visibility = View.GONE }
        root.addView(updateButton)

        statusText = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(statusText)

        section("1. 権限")
        permButton = button("Bluetooth の権限を許可") {
            requestPermissions(AncController.missingPermissions(this).toTypedArray(), REQ_PERM)
        }
        root.addView(permButton)

        section("2. イヤホンを選ぶ")
        root.addView(TextView(this).apply {
            text = "イヤホンをケースから出して耳に装着し、QCY 公式アプリは閉じてから探してください。"
        })
        scanButton = button("イヤホンを探す") { startScan() }
        root.addView(scanButton)
        foundList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(foundList)

        section("3. タイルを追加")
        root.addView(TextView(this).apply {
            text = "「ノーマル」「ANC」「外音取り込み」の 3 つのタイルを追加すると、押したモードに直接切り替わります。" +
                "通知パネルの鉛筆 (編集) ボタンからドラッグしても追加できます。" +
                "1 つのタイルで順に切り替えたい場合は「ANC 順に切替」タイルを使います。"
        })
        if (Build.VERSION.SDK_INT >= 33) {
            val tiles = listOf(
                Triple(NormalTileService::class.java, AncKind.NORMAL, "ノーマル"),
                Triple(AncOnTileService::class.java, AncKind.ANC, "ANC"),
                Triple(TransparencyTileService::class.java, AncKind.TRANSPARENCY, "外音取り込み"),
            )
            val tileRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for ((cls, k, label) in tiles) {
                tileRow.addView(
                    button("＋$label") { requestAddTile(cls, label, BaseAncTileService.iconFor(k)) },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                )
            }
            root.addView(tileRow)
            root.addView(button("＋ANC 順に切替 (1 タイル)") {
                requestAddTile(AncTileService::class.java, "ANC 順に切替", R.drawable.ic_tile_anc)
            })
        }

        section("動作確認")
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (k in AncKind.entries) {
            row.addView(button(k.label) { AncController.select(this, k) }.also { testButtons += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(row)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(button("次へ (タイルと同じ)") { AncController.cycle(this) }.also { testButtons += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row2.addView(button("状態を読む") { AncController.refresh(this) }.also { testButtons += it }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(row2)
        root.addView(button("切断") { AncController.disconnect() })

        section("通信ログ")
        root.addView(TextView(this).apply {
            text = "うまく動かないときは、このログをコピーして送ってください (長押しで選択)。"
        })
        root.addView(button("ログを消去") { AncController.clearLogs() })
        logText = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
        }
        root.addView(logText)

        setContentView(ScrollView(this).apply { addView(root, MATCH_PARENT, WRAP_CONTENT) })

        scope.launch { AncController.ui.collect { renderStatus() } }
        scope.launch { AncController.logs.collect { logText.text = it.joinToString("\n") } }
        scope.launch { Updater.state.collect { renderUpdate(it) } }
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
        scope.launch { Updater.check(this@MainActivity) }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        renderStatus()
    }

    private fun renderStatus() {
        val p = AncController.prefs
        val s = AncController.ui.value
        val missing = AncController.missingPermissions(this)
        permButton.isEnabled = missing.isNotEmpty()
        permButton.text = if (missing.isEmpty()) "権限: 許可済み" else "Bluetooth の権限を許可"
        scanButton.isEnabled = missing.isEmpty() && !scanning
        val usable = missing.isEmpty() && p.deviceAddress != null
        testButtons.forEach { it.isEnabled = usable }
        statusText.text = buildString {
            append("イヤホン: ")
            append(p.deviceAddress?.let { "${p.deviceName ?: "名前なし"} ($it)" } ?: "未選択")
            append("\n接続: ")
            append(if (s.connected) "接続中 / ${s.protocolName}" else "未接続")
            append("\n現在のモード: ${s.current ?: "不明"}")
            if (s.busy) append("\n→ ${s.target?.label ?: ""} に切替中…")
            s.error?.let { append("\n最後のエラー: $it") }
            append("\nANC で送る値: ${p.preset(AncKind.ANC)} / 外音取り込み: ${p.preset(AncKind.TRANSPARENCY)}")
        }
    }

    private fun startScan() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            toast("Bluetooth をオンにしてください")
            return
        }
        scanning = true
        renderStatus()
        foundList.removeAllViews()
        scanButton.text = "探しています…"
        scope.launch {
            val found = try {
                QcyScanner.scan(adapter, 8_000, onFound = { f -> addFound(f) })
            } catch (e: SecurityException) {
                toast("権限がありません")
                emptyList()
            }
            scanning = false
            scanButton.text = "もう一度探す"
            renderStatus()
            if (found.isEmpty()) toast("QCY のイヤホンが見つかりませんでした")
        }
    }

    private fun addFound(f: dev.local.qcyanc.ble.FoundEarbuds) {
        val label = "${f.name ?: "名前なし"}\n${f.address}  vendor=0x%04x  RSSI ${f.rssi}".format(f.vendorId)
        foundList.addView(Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener {
                AncController.setDevice(this@MainActivity, f.device, f.name, f.vendorId)
                toast("${f.name ?: f.address} を登録しました")
                renderStatus()
                AncController.refresh(this@MainActivity)
            }
        })
    }

    private fun requestAddTile(cls: Class<*>, label: String, icon: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        val sbm = getSystemService(StatusBarManager::class.java) ?: return
        sbm.requestAddTileService(
            ComponentName(this, cls),
            label,
            Icon.createWithResource(this, icon),
            mainExecutor,
        ) { result ->
            if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) toast("タイルは追加済みです")
        }
    }

    private fun renderUpdate(s: Updater.State) {
        val version = "バージョン ${Updater.versionName(this)}"
        updateText.text = when (s) {
            Updater.State.Idle -> version
            Updater.State.Checking -> "$version (更新を確認中…)"
            is Updater.State.UpToDate -> "$version (最新です)"
            is Updater.State.Available -> "$version → 新しい版 1.${s.latest} があります"
            is Updater.State.Downloading -> "ダウンロード中… ${s.percent}%"
            Updater.State.Installing -> "インストール中…"
            is Updater.State.Failed -> "$version\n${s.message}"
        }
        updateButton.visibility = if (s is Updater.State.Available || s is Updater.State.Failed) View.VISIBLE else View.GONE
        updateButton.text = if (s is Updater.State.Available) "更新する (1.${s.latest})" else "もう一度確認する"
    }

    private fun onUpdateClicked() {
        val s = Updater.state.value
        if (s !is Updater.State.Available) {
            scope.launch { Updater.check(this@MainActivity) }
            return
        }
        // 初回だけ「このアプリからのインストールを許可」が必要
        if (!packageManager.canRequestPackageInstalls()) {
            toast("「この提供元のアプリを許可」をオンにして戻り、もう一度「更新する」を押してください")
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        scope.launch { Updater.downloadAndInstall(this@MainActivity) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQ_PERM = 1
    }
}
