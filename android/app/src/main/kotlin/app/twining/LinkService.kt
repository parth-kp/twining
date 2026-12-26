package app.twining

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Handler
import android.os.Looper

class LinkService : Service() {
    private val notes by lazy { getSystemService(NotificationManager::class.java) }
    private val updater get() = (application as App).updater
    private val handler = Handler(Looper.getMainLooper())
    private val hourly = object : Runnable {
        override fun run() {
            updater.tick()
            handler.postDelayed(this, BuildConfig.REST_SECONDS * 12_000L)
        }
    }
    private var shown = ""

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = link.poke()
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = link.poke()
        override fun onLost(network: Network) = link.poke()
    }

    override fun onCreate() {
        super.onCreate()
        notes.createNotificationChannel(NotificationChannel("link", "Connection", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notes.createNotificationChannel(NotificationChannel("files", "Received files", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(1, status(link.state), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON))
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        link.onState = ::render
        link.onFile = ::received
        updater.onReady = ::updateReady
        hourly.run()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!link.paired) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == RESUME) link.setPaused(false)
        if (intent?.action == PAUSE) link.setPaused(true)
        link.run()
        return START_STICKY
    }

    override fun onDestroy() {
        link.onState = {}
        updater.onReady = {}
        handler.removeCallbacks(hourly)
        link.stop()
        unregisterReceiver(screen)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun render(s: State) {
        if (s.status == Status.UNPAIRED) return stopSelf()
        val key = "${s.status}${s.names}${s.connectedNames}${s.paused}"
        if (key != shown) {
            shown = key
            notes.notify(1, status(s))
        }
    }

    private fun status(s: State): Notification {
        val title = when {
            s.paused -> "Paused"
            s.status != Status.CONNECTED -> "Looking for ${s.names}"
            else -> "Connected to ${s.connectedNames}"
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val b = Notification.Builder(this, "link").setSmallIcon(R.drawable.ic_twine).setContentTitle(title).setContentIntent(open)
            .setOngoing(true).setShowWhen(false).setColor(0xFF2746E8.toInt())
        if (s.status == Status.CONNECTED || s.paused) {
            if (!s.paused) b.addAction(action("Send clipboard", SendActivity.clipboard(this)))
            val toggle = Intent(this, LinkService::class.java).setAction(if (s.paused) RESUME else PAUSE)
            b.addAction(Notification.Action.Builder(null, if (s.paused) "Resume" else "Pause", PendingIntent.getService(this, 2, toggle, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
        }
        return b.build()
    }

    private fun action(label: String, i: Intent) =
        Notification.Action.Builder(null, label, PendingIntent.getActivity(this, 1, i, PendingIntent.FLAG_IMMUTABLE)).build()

    private fun updateReady(version: String) = notes.notify(
        2,
        Notification.Builder(this, "link").setSmallIcon(R.drawable.ic_twine).setColor(0xFF2746E8.toInt())
            .setContentTitle("Twining $version is ready").setContentText("Tap to update").setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java).putExtra("update", true), PendingIntent.FLAG_IMMUTABLE)).build(),
    )

    private fun received(name: String, uri: Uri, place: String) {
        val mime = Inbox.mimeOf(name)
        val id = uri.hashCode()
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        fun pending(code: Int, i: Intent) = PendingIntent.getActivity(this, id + code, i, PendingIntent.FLAG_IMMUTABLE)
        notes.notify(
            id,
            Notification.Builder(this, "files").setSmallIcon(R.drawable.ic_twine).setColor(0xFF2746E8.toInt())
                .setContentTitle("$name received").setContentText("Saved in $place").setAutoCancel(true).setContentIntent(pending(0, view))
                .addAction(Notification.Action.Builder(null, "Open", pending(0, view)).build())
                .addAction(Notification.Action.Builder(null, "Share", pending(1, Intent.createChooser(send, null))).build())
                .build(),
        )
    }

    companion object {
        private const val PAUSE = "pause"
        private const val RESUME = "resume"
        fun start(context: Context) = context.startForegroundService(Intent(context, LinkService::class.java)).let { }
    }
}
