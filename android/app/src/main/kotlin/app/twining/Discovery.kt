package app.twining

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper

/** Looks for paired devices on the network for a short while. One is often away, and looking all day would drain the battery. */
class Discovery(private val context: Context, private val found: (id: String?, host: String, port: Int) -> Unit) {
    private val nsd by lazy { context.getSystemService(NsdManager::class.java) }
    private val main = Handler(Looper.getMainLooper())
    private val waiting = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var retried = 0
    private var listeners = emptyList<Listener>()
    private val finish = Runnable(::stop)

    fun look(): Unit = main.post {
        main.removeCallbacks(finish)
        main.postDelayed(finish, 30_000)
        if (listeners.isEmpty()) listeners = listOf(Announcer.COMPUTER, Announcer.PHONE).mapNotNull { type ->
            Listener().takeIf { l -> runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) }.isSuccess }
        }
    }.let { }

    fun stop(): Unit = main.post {
        main.removeCallbacks(finish)
        listeners.forEach { l -> runCatching { nsd.stopServiceDiscovery(l) } }
        listeners = emptyList()
        waiting.clear()
    }.let { }

    /** Older Android resolves one service at a time and refuses the rest. */
    private fun next() {
        if (resolving) return
        val s = waiting.firstOrNull() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(s, object : NsdManager.ResolveListener {
            override fun onServiceResolved(r: NsdServiceInfo) = main.post {
                r.host?.hostAddress?.let { found(r.attributes["id"]?.let { b -> String(b) }, it, r.port) }
                done(s)
            }.let { }

            override fun onResolveFailed(r: NsdServiceInfo, code: Int) = main.postDelayed({
                if (code == NsdManager.FAILURE_ALREADY_ACTIVE && retried++ < 5) { resolving = false; next() } else done(s)
            }, 500).let { }
        })
    }

    private fun done(s: NsdServiceInfo) {
        waiting.remove(s)
        resolving = false
        retried = 0
        next()
    }

    private inner class Listener : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) = main.post { if (this in listeners) { waiting.add(info); next() } }.let { }
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) = main.post { listeners = listeners - this }.let { }
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
    }
}
