package app.twining

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.twining.core.Clip
import app.twining.core.DeniedException
import app.twining.core.Dialer
import app.twining.core.Mac
import app.twining.core.Me
import app.twining.core.PairLink
import app.twining.core.Share
import app.twining.core.Source
import app.twining.core.copies
import app.twining.core.shortName
import org.json.JSONArray
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.concurrent.thread

enum class Status { UNPAIRED, SEARCHING, CONNECTED }

/** [paused] is that device's own pause, not ours. */
data class Device(val id: String, val name: String, val icon: String, val connected: Boolean, val paused: Boolean) {
    val ready get() = connected && !paused
}

data class Item(val kind: String, val name: String, val size: Long, val outgoing: Boolean, val at: Long = System.currentTimeMillis())
data class Moving(val id: String, val device: String, val deviceName: String, val name: String, val done: Long, val total: Long, val outgoing: Boolean, val rate: Double)

data class State(
    val me: Me,
    val devices: List<Device> = emptyList(),
    val paused: Boolean = false,
    val last: Item? = null,
    val moving: List<Moving> = emptyList(),
    val notice: String? = null,
) {
    val online get() = devices.count { it.connected }
    val status get() = if (devices.isEmpty()) Status.UNPAIRED else if (online > 0) Status.CONNECTED else Status.SEARCHING

    /** The paired computer, or how many there are. */
    val names get() = devices.singleOrNull()?.name ?: "${devices.size} computers"
    val connectedNames get() = devices.filter { it.connected }.let { it.singleOrNull()?.name ?: "${it.size} computers" }
}

/** Owns the paired computers. UI, service and entry points all go through this. */
class Link(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val store = context.getSharedPreferences("link", Context.MODE_PRIVATE)
    private val settings = Prefs(context)
    private val inbox = Inbox(context)
    private val partial = File(context.filesDir, "partial")
    private val share = Share(SystemClock::elapsedRealtime)
    private val lines = CopyOnWriteArrayList<Line>()
    private val sending = Executors.newCachedThreadPool()
    private val discovery = Discovery(context) { id, host, port -> lines.forEach { it.found(id, host, port) } }
    @Volatile private var running = false

    val dialer by lazy { Dialer(Keys.managers(), SystemClock::elapsedRealtime) { settings.me } }

    var state by mutableStateOf(State(settings.me))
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

    /** Someone is choosing where files go, which an update would interrupt. */
    @Volatile var choosing = false

    /** Nobody is in the app, or in a picker or scanner it opened, and nothing is on its way. */
    val resting get() = !watched && !choosing && lines.none { it.busy } && SystemClock.elapsedRealtime() - leftAt > REST

    val paired get() = lines.isNotEmpty()
    val paused get() = share.paused

    init {
        load().mapTo(lines) { Line(this, share, it) }
        if (settings.paused && paired) share.pause(true)
        state = snapshot(state)
        inbox.onCopied = share::touched
    }

    private fun snapshot(s: State) = s.copy(me = settings.me, devices = lines.map { it.device }, paused = share.paused, moving = lines.mapNotNull { it.moving })

    private fun update(f: (State) -> State) {
        main.post {
            state = snapshot(f(state))
            onState(state)
        }
    }

    fun refresh() = update { it }
    fun notice(s: String?) = update { it.copy(notice = s) }
    fun later(ms: Long, f: () -> Unit) = main.postDelayed(f, ms).let { }

    // Pairing

    fun pair(code: PairLink, done: (Boolean) -> Unit) {
        thread(name = "twining-pair") {
            var denied = false
            for (h in code.mac.hosts) {
                try {
                    val o = dialer.open(code.mac, h, code.mac.port, "clip", secret = code.secret)
                    o.conn.close()
                    main.post {
                        add(code.mac.copy(name = o.name, icon = o.icon, v = o.conn.v, hosts = listOf(h) + (code.mac.hosts - h)))
                        notice(null)
                        LinkService.start(context)
                        done(true)
                    }
                    return@thread
                } catch (e: DeniedException) {
                    denied = true
                } catch (e: Exception) {
                    android.util.Log.i("Twining", "pairing via $h failed: $e")
                }
            }
            notice(if (denied) "That code has expired. Reopen Twining on your computer for a new one." else "Can't reach that computer. Check both are on the same Wi-Fi, then scan again.")
            main.post { done(false) }
        }
    }

    private fun add(m: Mac) {
        val known = lines.find { it.id == m.fingerprint }
        if (known != null) {
            save(known, m.copy(label = known.mac.label, ownIcon = known.mac.ownIcon))
            known.poke()
        } else {
            val line = Line(this, share, m)
            lines += line
            store()
            if (running) line.start()
        }
    }

    fun unpair(id: String) = lines.find { it.id == id }?.let { forget(it, null) }.let { }

    /** [why] is null when it was asked for on this phone. */
    fun forget(line: Line, why: String?) {
        main.post {
            if (!lines.remove(line)) return@post
            line.forget(tell = why == null)
            if (lines.isEmpty()) { share.pause(false); settings.paused = false }
            store()
            update { it.copy(notice = why, last = if (lines.isEmpty()) null else it.last) }
        }
    }

    // Connections, kept by the service

    fun run() {
        running = true
        lines.forEach(Line::start)
        search()
    }

    fun stop() {
        running = false
        lines.forEach(Line::stop)
        discovery.stop()
    }

    fun poke() {
        lines.forEach(Line::poke)
        search()
    }

    fun search() { if (running && lines.any { !it.connected }) discovery.look() }

    fun connected() {
        if (lines.all { it.connected }) discovery.stop()
        notice(null)
    }

    // Receiving

    fun received(clip: Clip) {
        main.post {
            try {
                if (clip.kind == "text") inbox.text(String(clip.data)) else inbox.image(clip)
                update { it.copy(last = Item(clip.kind, if (clip.kind == "text") "Text" else clip.name, clip.data.size.toLong(), false), notice = null) }
                Buzz.tick(context)
            } catch (e: Exception) {
                notice("Couldn't put that on the clipboard.")
            }
        }
        forgetLater()
    }

    fun keep(part: File, name: String) = inbox.file(part, name)

    fun arrived(item: Item, uri: Uri, place: String) {
        finished(item)
        main.post { onFile(item.name, uri, place); Buzz.tick(context) }
    }

    fun finished(item: Item) = update { it.copy(last = item, notice = null) }

    private fun forgetLater() = later(Share.KEEP + 1_000, share::expire)

    // Sending

    fun setPaused(on: Boolean) {
        settings.paused = on
        share.pause(on)
        refresh()
        if (!on) lines.forEach(Line::resumed)
    }

    /** Sends to every connected computer. [done] gets how many confirmed it. */
    fun send(clip: Clip, done: (Int) -> Unit) {
        val problem = blocked()
        if (problem != null) {
            notice(problem)
            return done(0)
        }
        sending.execute {
            val n = share.publish(clip)
            update {
                if (n > 0) it.copy(last = Item(clip.kind, clip.name, clip.data.size.toLong(), true), notice = null)
                else it.copy(notice = "That didn't arrive. Try again.")
            }
            main.post { done(n) }
        }
        forgetLater()
    }

    fun send(sources: List<Source>, to: Collection<String>) {
        val targets = lines.filter { it.id in to }
        if (targets.isEmpty()) return sources.forEach { it.release() }
        val each = sources.map { it.copies(targets.size) }
        targets.forEachIndexed { i, line -> line.send(each.map { it[i] }) }
    }

    fun blocked(): String? = lines.map { it.device }.let { all ->
        when {
            all.isEmpty() -> "Pair with a computer first."
            paused -> "Sharing is paused."
            all.any { it.ready } -> null
            all.any { it.connected } -> all.filter { it.connected }.let { if (it.size == 1) "${it[0].name} is paused." else "Your computers are paused." }
            all.size == 1 -> "Can't find ${all[0].name}. Check both are on the same Wi-Fi."
            else -> "Can't find your computers. Check they are on the same Wi-Fi."
        }
    }

    fun cancel(device: String) = lines.find { it.id == device }?.cancel().let { }

    // Names

    /** Null keeps what it is. A blank name goes back to the phone's own. */
    fun rename(name: String?, icon: String?) {
        if (name != null) settings.name = shortName(name).ifEmpty { null }
        if (icon != null) settings.icon = icon
        val (n, i) = settings.me
        lines.forEach { it.renamed(n, i) }
        refresh()
    }

    /** How a computer looks on this phone only. A blank name goes back to its own. */
    fun label(id: String, name: String?, icon: String?) {
        val line = lines.find { it.id == id } ?: return
        val m = line.mac
        save(line, m.copy(label = if (name == null) m.label else shortName(name).takeIf { it.isNotEmpty() && it != m.name }, ownIcon = icon ?: m.ownIcon))
    }

    // Storage

    fun partials(id: String) = File(partial, id.take(16))

    fun save(line: Line, m: Mac) {
        synchronized(store) {
            if (line !in lines) return
            if (m == line.mac) return
            line.mac = m
            store()
        }
        refresh()
    }

    private fun store() = synchronized(store) { store.edit().putString(PEERS, JSONArray(lines.map { it.mac.toJson() }).toString()).apply() }

    private fun load(): List<Mac> {
        store.getString(PEERS, null)?.let { return runCatching { Mac.listOf(it) }.getOrDefault(emptyList()) }
        val finger = store.getString("finger", null) ?: return emptyList()
        val m = Mac(store.getString("name", null) ?: "Computer", finger, store.getString("hosts", "")!!.split(",").filter { it.isNotEmpty() }, store.getInt("port", 47811))
        store.edit().clear().putString(PEERS, JSONArray(listOf(m.toJson())).toString()).apply()
        val folder = partials(finger).apply { mkdirs() }
        partial.listFiles { f -> f.isFile }?.forEach { it.renameTo(File(folder, it.name)) }
        return listOf(m)
    }

    private companion object {
        const val PEERS = "peers"
        val REST = BuildConfig.REST_SECONDS * 1000L
    }
}
