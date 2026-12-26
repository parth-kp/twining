package app.twining

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.twining.core.CancelledException
import app.twining.core.Clip
import app.twining.core.ClipChannel
import app.twining.core.DamagedException
import app.twining.core.DeniedException
import app.twining.core.Dialer
import app.twining.core.FrameConn
import app.twining.core.Mac
import app.twining.core.PairLink
import app.twining.core.Source
import app.twining.core.Transfer
import app.twining.core.header
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

enum class Status { UNPAIRED, SEARCHING, CONNECTED }

data class Item(val kind: String, val name: String, val size: Long, val outgoing: Boolean, val at: Long = System.currentTimeMillis())
data class Moving(val id: String, val name: String, val done: Long, val total: Long, val outgoing: Boolean, val rate: Double)

data class State(
    val status: Status = Status.UNPAIRED,
    val macName: String = "Computer",
    val paused: Boolean = false,
    val last: Item? = null,
    val moving: Moving? = null,
    val notice: String? = null,
)

/** Owns the connection to the Mac. UI, service and entry points all go through this. */
class Link(private val context: Context) {
    var state by mutableStateOf(State())
        private set

    /** Set by the service: called on the main thread after every state change. */
    var onState: (State) -> Unit = {}
    var onFile: (name: String, uri: Uri, place: String) -> Unit = { _, _, _ -> }

    /** True while the app's screen is open: retry quickly instead of backing off to save battery. */
    @Volatile var watched = false
        set(v) {
            field = v
            leftAt = SystemClock.elapsedRealtime()
        }
    private var leftAt = -REST

    /** Nobody is in the app, or in a picker or scanner it opened, and nothing is on its way. */
    val resting get() = !watched && state.moving == null && outbox.isEmpty() && SystemClock.elapsedRealtime() - leftAt > REST

    private val main = Handler(Looper.getMainLooper())
    private val prefs = context.getSharedPreferences("link", Context.MODE_PRIVATE)
    private val inbox = Inbox(context)
    private val partials = File(context.filesDir, "partial")
    private val deviceName = Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL
    private val dialer by lazy { Dialer(Keys.managers(), deviceName) }

    @Volatile private var mac: Mac? = load()
    @Volatile private var channel: ClipChannel? = null
    @Volatile private var live: Pair<String, Int>? = null
    @Volatile private var running = false
    @Volatile private var fileConn: FrameConn? = null
    private val nudge = Semaphore(0)
    private val clips = Executors.newSingleThreadExecutor()
    private val files = Executors.newSingleThreadExecutor()
    private val outbox = ConcurrentLinkedDeque<Source>()
    private val found = ConcurrentLinkedDeque<Pair<String, Int>>()

    init {
        mac?.let { m -> state = State(Status.SEARCHING, m.name) }
        Transfer.sweep(partials)
    }

    val paired get() = mac != null

    private fun update(f: (State) -> State) {
        main.post {
            state = f(state)
            onState(state)
        }
    }

    fun notice(s: String?) = update { it.copy(notice = s) }

    // Pairing

    fun pair(link: PairLink, done: (Boolean) -> Unit) {
        thread(name = "twining-pair") {
            var denied = false
            for (h in link.mac.hosts) {
                try {
                    val (conn, name) = dialer.open(link.mac, h, link.mac.port, "clip", secret = link.secret)
                    conn.close()
                    store(link.mac.copy(name = name, hosts = listOf(h) + (link.mac.hosts - h)))
                    update { State(Status.SEARCHING, name) }
                    main.post { LinkService.start(context); done(true) }
                    return@thread
                } catch (e: DeniedException) {
                    denied = true
                } catch (e: Exception) {
                    android.util.Log.i("Twining", "pairing via $h failed: $e")
                }
            }
            notice(if (denied) "That code has expired. Reopen Twining on your computer for a new one." else "Can't reach your computer. Check both are on the same Wi-Fi, then scan again.")
            main.post { done(false) }
        }
    }

    fun unpair() {
        val ch = channel
        clips.execute { runCatching { ch?.unpair() }; ch?.close() }
        forget()
    }

    private fun forget() {
        store(null)
        outbox.forEach(::drop)
        fileConn?.close()
        partials.deleteRecursively()
        update { State() }
        nudge.release()
    }

    // Connection loop, driven by the service

    fun run() {
        if (running) return
        running = true
        thread(name = "twining-link") {
            var fails = 0
            while (running) {
                val m = mac ?: break
                val conn = connect(m)
                if (conn == null) {
                    update { it.copy(status = Status.SEARCHING, macName = m.name) }
                    discover(true)
                    val wait = WAITS[minOf(fails++, WAITS.lastIndex)]
                    nudge.tryAcquire(if (watched) minOf(wait, 3) else wait, TimeUnit.SECONDS)
                    nudge.drainPermits()
                    continue
                }
                fails = 0
                discover(false)
                val ch = ClipChannel(conn, events)
                channel = ch
                update { it.copy(status = Status.CONNECTED, macName = mac?.name ?: m.name, notice = null) }
                if (outbox.isNotEmpty()) files.execute(::drain)
                runCatching { ch.run() }
                channel = null
                if (mac != null) update { it.copy(status = Status.SEARCHING) }
                nudge.drainPermits()
                nudge.tryAcquire(500, TimeUnit.MILLISECONDS)
            }
            running = false
            discover(false)
        }
    }

    fun stop() {
        running = false
        channel?.close()
        nudge.release()
    }

    /** Something changed (network, screen, app opened): reconnect now, or prove the link is alive. */
    fun poke() {
        val ch = channel
        if (ch != null) clips.execute { ch.check() } else nudge.release()
    }

    private fun connect(m: Mac): FrameConn? {
        val targets = (found.toList() + listOfNotNull(live) + m.hosts.map { it to m.port }).distinct()
        for ((h, p) in targets) {
            try {
                val (conn, name) = dialer.open(m, h, p, "clip")
                live = h to p
                if (name != m.name || m.hosts.firstOrNull() != h || m.port != p) store(m.copy(name = name, hosts = (listOf(h) + m.hosts).distinct().take(4), port = p))
                return conn
            } catch (e: DeniedException) {
                main.post { forget(); notice("Your computer no longer recognises this phone. Pair again.") }
                return null
            } catch (_: Exception) {
            }
        }
        found.clear()
        return null
    }

    private val events = object : ClipChannel.Events {
        override fun clip(clip: Clip) {
            main.post {
                try {
                    if (clip.kind == "text") inbox.text(String(clip.data)) else inbox.image(clip)
                    update { it.copy(last = Item(clip.kind, if (clip.kind == "text") "Text" else clip.name, clip.data.size.toLong(), false), notice = null) }
                    Buzz.tick(context)
                } catch (e: Exception) {
                    notice("Couldn't put that on the clipboard.")
                }
            }
        }

        override fun paused(on: Boolean) = update { it.copy(paused = on) }
        override fun filesWaiting() = files.execute(::pull)
        override fun unpaired() {
            main.post { forget(); notice("Unpaired from your computer.") }
        }
    }

    // Sending

    fun setPaused(on: Boolean) {
        update { it.copy(paused = on) }
        clips.execute { runCatching { channel?.pause(on) } }
    }

    fun send(clip: Clip, done: (Boolean) -> Unit) {
        val problem = blocked()
        if (problem != null) {
            notice(problem)
            return done(false)
        }
        clips.execute {
            val ok = channel?.send(clip) == true
            update {
                if (ok) it.copy(last = Item(clip.kind, clip.name, clip.data.size.toLong(), true), notice = null)
                else it.copy(notice = "That didn't reach your computer. Try again.")
            }
            main.post { done(ok) }
        }
    }

    fun send(sources: List<Source>) {
        outbox.addAll(sources)
        files.execute(::drain)
    }

    fun blocked(): String? = when {
        mac == null -> "Pair with your computer first."
        state.paused -> "Sharing is paused."
        channel == null -> "Can't find your computer. Check both are on the same Wi-Fi."
        else -> null
    }

    fun cancelTransfer() {
        val m = state.moving ?: return
        val c = fileConn
        if (m.outgoing) outbox.filter { it.id == m.id }.forEach(::drop)
        cancelled = m.id
        thread {
            runCatching { c?.send(header("cancel", "id" to m.id)) }
            // Closing with unread data resets the connection, which can destroy the cancel in flight.
            Thread.sleep(500)
            c?.close()
        }
        update { it.copy(moving = null) }
    }

    @Volatile private var cancelled: String? = null

    private fun openFiles(dir: String): FrameConn? {
        val m = mac ?: return null
        val (h, p) = live ?: return null
        return runCatching { dialer.open(m, h, p, "file", dir).first }.getOrNull()?.also { fileConn = it }
    }

    private fun drop(s: Source) {
        outbox.remove(s)
        s.release()
    }

    private fun drain() {
        if (outbox.isEmpty() || channel == null) return
        val conn = openFiles("up") ?: return
        try {
            while (true) {
                val s = outbox.peek() ?: break
                try {
                    Transfer.send(s, conn, progress(true))
                    drop(s)
                    update { it.copy(last = Item("file", s.name, s.size, true), moving = null, notice = null) }
                } catch (e: CancelledException) {
                    drop(s)
                    break
                } catch (e: DamagedException) {
                    drop(s)
                    notice("${s.name} changed while sending. Try again.")
                    break
                }
            }
            if (outbox.isEmpty()) conn.send(header("bye"))
        } catch (_: IOException) {
            retryDrain()
        } catch (e: SecurityException) {
            outbox.peek()?.let { drop(it); notice("Can't read ${it.name}.") }
        } finally {
            conn.close()
            fileConn = null
            update { it.copy(moving = null) }
        }
        if (outbox.isNotEmpty()) retryDrain()
    }

    private fun retryDrain() = main.postDelayed({ files.execute(::drain) }, 2_000).let { }

    private fun pull() {
        Transfer.sweep(partials)
        val conn = openFiles("down") ?: return
        try {
            while (Transfer.receive(conn, partials, progress(false)) { part, name, _ ->
                    val (uri, place) = inbox.file(part, name)
                    val size = part.length()
                    update { it.copy(last = Item("file", name, size, false), moving = null, notice = null) }
                    main.post { onFile(name, uri, place); Buzz.tick(context) }
                }) Unit
        } catch (e: DamagedException) {
            notice("A file arrived damaged and was discarded. Send it again.")
        } catch (_: Exception) {
        } finally {
            conn.close()
            fileConn = null
            cancelled?.let { File(partials, "$it.part").delete(); cancelled = null }
            update { it.copy(moving = null) }
        }
    }

    private fun progress(outgoing: Boolean): (String, String, Long, Long) -> Unit {
        var shown = 0L
        var markAt = SystemClock.elapsedRealtime()
        var markDone = -1L
        var rate = 0.0
        return { id, name, done, total ->
            if (id == cancelled) {
                Thread.sleep(500)
                throw CancelledException()
            }
            val now = SystemClock.elapsedRealtime()
            if (markDone < 0 || done < markDone) { markDone = done; markAt = now }
            if (now - markAt > 500) {
                rate = (done - markDone) * 1000.0 / (now - markAt)
                markDone = done
                markAt = now
            }
            if (now - shown > 100 && done < total) {
                shown = now
                val r = rate
                update { it.copy(moving = Moving(id, name, done, total, outgoing, r)) }
            }
        }
    }

    // Discovery, only while disconnected

    private val nsd by lazy { context.getSystemService(NsdManager::class.java) }
    private var listener: NsdManager.DiscoveryListener? = null

    private fun discover(on: Boolean) {
        main.post {
            if (on && listener == null) {
                listener = Discovery().also { runCatching { nsd.discoverServices("_twining._tcp", NsdManager.PROTOCOL_DNS_SD, it) }.onFailure { listener = null } }
            } else if (!on) {
                listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
                listener = null
            }
        }
    }

    private inner class Discovery : NsdManager.DiscoveryListener {
        override fun onServiceFound(info: NsdServiceInfo) {
            @Suppress("DEPRECATION")
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(s: NsdServiceInfo) {
                    val host = s.host?.hostAddress ?: return
                    found.addFirst(host to s.port)
                    nudge.release()
                }
                override fun onResolveFailed(s: NsdServiceInfo, code: Int) {}
            })
        }
        override fun onServiceLost(info: NsdServiceInfo) {}
        override fun onDiscoveryStarted(type: String) {}
        override fun onDiscoveryStopped(type: String) {}
        override fun onStartDiscoveryFailed(type: String, code: Int) { main.post { if (listener === this) listener = null } }
        override fun onStopDiscoveryFailed(type: String, code: Int) {}
    }

    // Storage

    private fun load(): Mac? {
        val f = prefs.getString("finger", null) ?: return null
        return Mac(prefs.getString("name", null) ?: "Computer", f, prefs.getString("hosts", "")!!.split(",").filter { it.isNotEmpty() }, prefs.getInt("port", 47811))
    }

    private fun store(m: Mac?) {
        mac = m
        prefs.edit().run {
            if (m == null) clear() else {
                putString("finger", m.fingerprint); putString("name", m.name)
                putString("hosts", m.hosts.joinToString(",")); putInt("port", m.port)
            }
            apply()
        }
    }

    private companion object {
        val REST = BuildConfig.REST_SECONDS * 1000L
        val WAITS = longArrayOf(1, 2, 5, 10, 30, 60, 300)
    }
}
