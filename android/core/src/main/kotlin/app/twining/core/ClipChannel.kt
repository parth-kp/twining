package app.twining.core

import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The long-lived channel to one device. [run] blocks until the link drops. */
class ClipChannel(private val conn: FrameConn, private val events: Events, private val share: Share, private val peer: Share.Peer) {
    interface Events {
        fun clip(clip: Clip)
        fun paused(on: Boolean)
        fun filesWaiting()
        fun unpaired()
        fun renamed(name: String, icon: String?) {}
    }

    private val old = conn.v < 2
    private val opened = conn.clock()
    private val acks = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
    private val clips = worker()

    // The reader must never wait to write: with a large copy going each way, both sides would stop reading.
    private val replies = worker()
    @Volatile internal var sending: String? = null

    fun run() {
        share.joined(peer, this)
        try {
            if (!old || share.paused) conn.send(header("pause", "on" to share.paused))
            while (true) handle(conn.next())
        } finally {
            conn.close()
            share.left(peer, this)
            acks.values.forEach { it.complete(false) }
            clips.shutdownNow()
            replies.shutdownNow()
        }
    }

    private fun handle(f: Frame) {
        when (f.type) {
            "clip" -> {
                reply(header("ack", "id" to f.id))
                val h = f.header
                val catchingUp = old && !h.has("age") && f.at - opened < 3_000
                val age = if (catchingUp) Share.KEEP else h.optLong("age", 0).coerceIn(0, Share.DAY)
                val clip = Clip(h.optString("kind"), h.optString("mime"), h.optString("name"), f.body)
                if (share.take(peer, f.id, f.at - age, clip)) events.clip(clip)
            }
            "ack" -> acks.remove(f.id)?.complete(true)
            "pong" -> acks.remove("ping")?.complete(true)
            "ping" -> reply(header("pong"))
            "pause" -> {
                val on = f.header.optBoolean("on")
                share.paused(peer, on)
                if (old && !on && share.paused) reply(header("pause", "on" to true))
                events.paused(on)
                sync()
            }
            "me" -> events.renamed(f.header.optString("name"), f.header.text("icon"))
            "files" -> events.filesWaiting()
            "unpair" -> events.unpaired()
        }
    }

    internal fun sync() = runCatching { clips.execute(::pump) }.let { }

    private fun pump() {
        while (true) {
            val c = share.next(peer) ?: return
            val clip = c.clip!!
            sending = c.id
            val ok = expectReply(c.id, Share.patience(clip)) {
                conn.send(header("clip", "id" to c.id, "kind" to clip.kind, "mime" to clip.mime, "name" to clip.name, "age" to share.age(c)), clip.data)
            }
            sending = null
            if (!ok) return
            share.acked(peer, c.id)
        }
    }

    internal fun tellPause(on: Boolean) {
        if (old) share.paused(peer, on)
        reply(header("pause", "on" to on))
    }

    fun tellName(name: String, icon: String) {
        if (!old) reply(header("me", "name" to name, "icon" to icon))
    }

    /** For a device that connects to us: it opens the file channel itself. */
    fun tellFiles() = reply(header("files"))

    /** Closes the channel if the other device has silently gone away. */
    fun check(): Boolean = expectReply("ping", 4) { conn.send(header("ping")) }

    fun unpair() = conn.send(header("unpair"))
    fun close() = conn.close()
    internal val closed get() = conn.closed

    private fun reply(h: JSONObject) = runCatching { replies.execute { runCatching { conn.send(h) } } }.let { }

    private fun expectReply(id: String, seconds: Long, send: () -> Unit): Boolean {
        val f = acks.getOrPut(id) { CompletableFuture() }
        val ok = runCatching { send(); f.get(seconds, TimeUnit.SECONDS) }.getOrDefault(false)
        acks.remove(id)
        if (!ok) conn.close()
        return ok
    }

    private fun worker(): ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "twining-out").apply { isDaemon = true } }
}
