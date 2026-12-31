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
import android.os.SystemClock
import android.provider.Settings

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
    private var shown = emptyList<String>()
    private var shownAt = 0L

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = link.poke()
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = link.poke()
        override fun onLost(network: Network) = link.poke()
    }

    override fun onCreate() {
        super.onCreate()
        notes.createNotificationChannel(NotificationChannel(BACKGROUND, "Running in the background", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notes.createNotificationChannel(NotificationChannel("moving", "Files on the way", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        notes.createNotificationChannel(NotificationChannel("files", "Received files", NotificationManager.IMPORTANCE_DEFAULT))
        startForeground(1, background(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON))
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        link.onState = ::render
        link.onFile = ::received
        hourly.run()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!link.paired) {
            stopSelf()
            return START_NOT_STICKY
        }
        link.run()
        return START_STICKY
    }

    override fun onDestroy() {
        link.onState = {}
        notes.cancel(MOVING)
        handler.removeCallbacks(hourly)
        link.stop()
        unregisterReceiver(screen)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun render(s: State) {
        if (s.status == Status.UNPAIRED) return stopSelf()
        val names = s.moving.map { it.id }
        val now = SystemClock.elapsedRealtime()
        if (names == shown && now - shownAt < 500) return
        if (names.isEmpty()) { if (shown.isNotEmpty()) notes.cancel(MOVING) } else notes.notify(MOVING, moving(s.moving))
        shown = names
        shownAt = now
    }

    private fun moving(all: List<Moving>): Notification {
        val one = all.singleOrNull()
        val total = all.sumOf { it.total }
        val percent = if (total > 0) (all.sumOf { it.done } * 100 / total).toInt() else 0
        return note("moving").setContentTitle(one?.name ?: "${all.size} files")
            .setContentText(if (one == null) "On the way" else if (one.outgoing) "Sending to ${one.deviceName}" else "Coming from ${one.deviceName}")
            .setProgress(100, percent, false).setOnlyAlertOnce(true).setContentIntent(open()).build()
    }

    /** Android insists on one while we stay connected. It says nothing about the connection, so it can't be wrong, and it is never posted again once swiped away. */
    private fun background() = note(BACKGROUND).setContentTitle("Twining is running in the background").setContentIntent(open()).build()

    private fun note(channel: String) = Notification.Builder(this, channel).setSmallIcon(R.drawable.ic_twine).setColor(0xFF2746E8.toInt()).setShowWhen(false)

    private fun open() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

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
        private const val BACKGROUND = "link"
        private const val MOVING = 3

        /** True while Android's own notice about the app running can still show up. */
        fun noticed(context: Context) = context.getSystemService(NotificationManager::class.java).run {
            areNotificationsEnabled() && getNotificationChannel(BACKGROUND).let { it != null && it.importance != NotificationManager.IMPORTANCE_NONE }
        }

        /** Only the person using the phone may turn it off. */
        fun noticeSettings(context: Context) = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, BACKGROUND)

        fun start(context: Context) = context.startForegroundService(Intent(context, LinkService::class.java)).let { }
    }
}
