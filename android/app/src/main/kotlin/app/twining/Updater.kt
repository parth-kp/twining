package app.twining

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/** Fetches updates from GitHub. Android itself refuses any APK that isn't signed with the key this app was signed with. */
class Updater(private val context: Context) {
    /** The version that is downloaded and waiting, if any. */
    var ready by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var onReady: (String) -> Unit = {}

    private val prefs = Prefs(context)
    private val main = Handler(Looper.getMainLooper())
    private val apk = File(context.cacheDir, "update.apk")
    private var checked = -DAY
    private var busy = false
    private var asked = false

    val allowed get() = context.packageManager.canRequestPackageInstalls()

    /** Called about once an hour, and when the app opens. */
    fun tick() {
        if (!prefs.autoUpdate) return
        if (ready != null) quietly() else if (SystemClock.elapsedRealtime() - checked > DAY) check()
    }

    fun check() {
        if (busy) return
        busy = true
        checked = SystemClock.elapsedRealtime()
        status = "Checking…"
        thread(name = "twining-update") {
            val result = runCatching {
                val info = JSONObject(JSONObject(String(get(BuildConfig.UPDATE_URL))).getString("payload")).getJSONObject("android")
                if (info.getInt("code") <= BuildConfig.VERSION_CODE) return@runCatching null
                val data = get(info.getString("url"))
                val sum = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                check(sum == info.getString("sha256")) { "damaged download" }
                apk.writeBytes(data)
                info.getString("version")
            }
            main.post {
                busy = false
                ready = result.getOrNull()
                status = when {
                    result.isFailure -> "Couldn't check. Try again later."
                    ready != null -> "Version $ready is ready"
                    else -> "Up to date"
                }
                ready?.let { if (quiet) quietly() else onReady(it) }
            }
        }
    }

    /** Android 12 and later let an app that may install apps update itself without asking. Never while it is being used. */
    private val quiet get() = Build.VERSION.SDK_INT >= 31 && prefs.autoUpdate && allowed

    private fun quietly() {
        if (quiet && context.link.resting) commit()
    }

    /** From a tap. Asks for permission to install first if it is missing; [resume] carries on afterwards. */
    fun install(from: Context) {
        if (allowed) return commit()
        asked = true
        from.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
    }

    fun resume() {
        if (asked && allowed && ready != null) commit()
        asked = false
    }

    private fun commit() {
        thread {
            runCatching {
                val installer = context.packageManager.packageInstaller
                installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                installer.openSession(installer.createSession(params)).use { s ->
                    s.openWrite("twining", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    s.commit(PendingIntent.getBroadcast(context, 9, Intent(context, UpdateReceiver::class.java), flags).intentSender)
                }
            }.onFailure { failed() }
        }
    }

    fun failed() = main.post { ready = null; status = if (Build.MANUFACTURER.equals("samsung", true)) SAMSUNG else "Couldn't install the update. Try again later." }.let { }

    private fun get(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.useCaches = false
        try {
            check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private companion object {
        const val DAY = 86_400_000L
        const val SAMSUNG = "Couldn't install the update. If Auto Blocker is on, turn it off in your phone's Settings, under Security and privacy, then try again."
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val updater = (context.applicationContext as App).updater
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val ask = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (context.link.watched && ask != null) context.startActivity(ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) else updater.ready?.let(updater.onReady)
            }
            else -> updater.failed()
        }
    }
}
