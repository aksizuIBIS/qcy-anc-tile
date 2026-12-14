package dev.local.qcyanc.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases の latest から新しい版を取ってきて入れ替える。
 * CI が latest リリースに `version.txt`（versionCode）と `qcy-anc-tile.apk` を置いている前提。
 * GitHub API は使わないので、トークンもレート制限も関係ない (リポジトリは Public)。
 */
object Updater {
    private const val BASE = "https://github.com/aksizuIBIS/qcy-anc-tile/releases/latest/download/"

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data class UpToDate(val current: Long) : State
        data class Available(val current: Long, val latest: Long) : State
        data class Downloading(val percent: Int) : State
        data object Installing : State
        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    fun currentVersion(context: Context): Long {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        return if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    }

    fun versionName(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"

    suspend fun check(context: Context) {
        val s = _state.value
        if (s is State.Checking || s is State.Downloading || s is State.Installing) return
        _state.value = State.Checking
        _state.value = try {
            val latest = withContext(Dispatchers.IO) { fetchText(BASE + "version.txt").trim().toLong() }
            val current = currentVersion(context)
            if (latest > current) State.Available(current, latest) else State.UpToDate(current)
        } catch (e: Exception) {
            State.Failed("更新の確認に失敗しました (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** ダウンロードしてインストーラに渡す。確認画面は [InstallResultReceiver] が開く。 */
    suspend fun downloadAndInstall(context: Context) {
        val app = context.applicationContext
        try {
            _state.value = State.Downloading(0)
            val apk = File(app.cacheDir, "update.apk")
            withContext(Dispatchers.IO) { download(BASE + "qcy-anc-tile.apk", apk) }
            _state.value = State.Installing
            withContext(Dispatchers.IO) { install(app, apk) }
        } catch (e: Exception) {
            _state.value = State.Failed("更新に失敗しました (${e.message ?: e.javaClass.simpleName})")
        }
    }

    internal fun onInstallFailed(message: String?) {
        _state.value = State.Failed("インストールできませんでした${message?.let { " ($it)" } ?: ""}")
    }

    internal fun onInstallCancelled() {
        _state.value = State.Idle
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true // github.com → 配信用ホストへリダイレクトされる
            useCaches = false
            connectTimeout = 15_000
            readTimeout = 30_000
            if (responseCode != 200) throw IllegalStateException("HTTP $responseCode")
        }

    private fun fetchText(url: String): String {
        val c = open(url)
        try {
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun download(url: String, dest: File) {
        val c = open(url)
        try {
            val total = c.contentLengthLong
            c.inputStream.use { input ->
                dest.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) _state.value = State.Downloading((done * 100 / total).toInt())
                    }
                }
            }
        } finally {
            c.disconnect()
        }
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            // 自分自身の更新は、Android 12 以上なら確認なしで済む場合がある (だめなら確認画面が出る)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(
                context, sessionId, Intent(context, InstallResultReceiver::class.java), flags,
            )
            session.commit(pending.intentSender)
        }
    }
}
