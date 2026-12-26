package app.twining

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.VibrationEffect
import android.os.Vibrator

class App : Application() {
    val link by lazy { Link(this) }
    val updater by lazy { Updater(this) }

    override fun onCreate() {
        super.onCreate()
        // The queue is only in memory, so copies from an earlier run will never be sent.
        SendActivity.outgoing(this).deleteRecursively()
    }
}

val Context.link get() = (applicationContext as App).link

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.link.paired) LinkService.start(context)
    }
}

object Buzz {
    fun tick(context: Context) = context.getSystemService(Vibrator::class.java)
        .vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
}
