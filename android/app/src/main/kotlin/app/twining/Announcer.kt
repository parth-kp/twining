package app.twining

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

/** Lets phones paired with this one find it again after its address changes. Not listed on computers, which can't connect to a phone. */
class Announcer(private val context: Context) {
    private val nsd by lazy { context.getSystemService(NsdManager::class.java) }
    private val awake by lazy { context.getSystemService(WifiManager::class.java).createMulticastLock("twining").apply { setReferenceCounted(false) } }
    private var current: NsdManager.RegistrationListener? = null
    private var said: List<Any>? = null

    /** [awake] also answers phones that are looking right now, which costs battery. */
    @Synchronized fun on(name: String, port: Int, id: String, awake: Boolean) {
        runCatching { if (awake) this.awake.acquire() else this.awake.release() }
        val now = listOf(name, port, addresses())
        if (now == said) return
        withdraw()
        said = now
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = PHONE
            setPort(port)
            setAttribute("id", id.take(16))
        }
        val l = Ignore()
        current = l
        if (runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.isFailure) failed(l)
    }

    @Synchronized fun off() {
        runCatching { awake.release() }
        withdraw()
        said = null
    }

    /** Tried again the next time anything changes. */
    @Synchronized private fun failed(l: NsdManager.RegistrationListener) {
        if (current !== l) return
        current = null
        said = null
    }

    private fun withdraw() {
        current?.let { runCatching { nsd.unregisterService(it) } }
        current = null
    }

    private inner class Ignore : NsdManager.RegistrationListener {
        override fun onServiceRegistered(info: NsdServiceInfo) {}
        override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) = failed(this)
        override fun onServiceUnregistered(info: NsdServiceInfo) {}
        override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {}
    }

    companion object {
        const val PHONE = "_twining-phone._tcp"
        const val COMPUTER = "_twining._tcp"

        private val elsewhere = listOf("rmnet", "ccmni", "pdp", "tun", "ppp", "clat", "v4-", "dummy", "ipsec", "wwan")
        private val best = listOf("wlan", "swlan", "ap", "softap", "eth")

        /** Where others on the same Wi-Fi or this phone's hotspot can reach it. Never mobile data or a VPN. */
        fun addresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { i -> i.isUp && !i.isLoopback && !i.isPointToPoint && elsewhere.none { i.name.startsWith(it) } }
                .sortedBy { i -> best.indexOfFirst { i.name.startsWith(it) }.let { if (it < 0) best.size else it } }
                .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().filter { !it.isLinkLocalAddress }
                .mapNotNull { it.hostAddress }.take(4)
        }.getOrDefault(emptyList())
    }
}
