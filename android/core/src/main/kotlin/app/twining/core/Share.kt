package app.twining.core

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

class Clip(val kind: String, val mime: String, val name: String, val data: ByteArray)

/** Knows the newest copy and which devices still need it. [clock] is in milliseconds and must run during sleep. */
class Share(private val clock: () -> Long = System::currentTimeMillis) {
    internal class Copy(val id: String, val at: Long, val clip: Clip?)

    /** One paired device. Outlives its connections, so a device that returns isn't sent what it already has. */
    inner class Peer {
        internal val has = Recent(16)
        internal val waiting = ConcurrentHashMap<String, CompletableFuture<Boolean>>()
        internal var channel: ClipChannel? = null

        /** Null until the device has said, and nothing is sent before then. */
        @Volatile var paused: Boolean? = null
            internal set
        internal var wasPaused = false
    }

    private val seen = Recent(256)
    private var newest: Copy? = null
    private val connected = CopyOnWriteArraySet<Peer>()

    @Volatile var paused = false
        private set

    fun pause(on: Boolean) {
        synchronized(this) {
            paused = on
            if (on) newest = newest?.let { Copy(it.id, it.at, null) }
        }
        settle()
        connected.forEach { it.channel?.tellPause(on) }
        kick()
    }

    /** Something was copied here that isn't to be sent. Older copies from elsewhere must not replace it. */
    fun touched() {
        synchronized(this) { newest = Copy(UUID.randomUUID().toString(), clock(), null) }
        settle()
    }

    /** Sends [clip] to every connected device and returns how many confirmed it. Blocks. */
    fun publish(clip: Clip): Int {
        val id = UUID.randomUUID().toString()
        val asked = synchronized(this) {
            if (paused) return 0
            seen.add(id)
            newest = Copy(id, clock(), clip)
            connected.filter { it.paused != true }.map { p -> CompletableFuture<Boolean>().also { p.waiting[id] = it } to p }
        }
        settle()
        kick()
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(patience(clip) + 1)
        return asked.count { (f, p) ->
            runCatching { f.get(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS) }.getOrDefault(false).also { p.waiting.remove(id) }
        }
    }

    /** Frees the content once it is too old to send. */
    fun expire() = synchronized(this) { newest?.let { if (it.clip != null && clock() - it.at > KEEP) newest = Copy(it.id, it.at, null) } }.let { }

    internal fun joined(p: Peer, c: ClipChannel) = synchronized(this) {
        p.channel = c
        p.paused = null
        connected.add(p)
    }.let { }

    internal fun left(p: Peer, c: ClipChannel) {
        synchronized(this) {
            if (p.channel !== c) return
            p.channel = null
            p.paused = null
            connected.remove(p)
        }
        p.waiting.values.forEach { it.complete(false) }
    }

    /** True if [clip] is now the newest and should be used here. */
    internal fun take(from: Peer, id: String, at: Long, clip: Clip): Boolean {
        synchronized(this) {
            from.has.add(id)
            if (!seen.add(id) || paused || newest.let { it != null && at < it.at - SLACK }) return false
            newest = Copy(id, maxOf(at, newest?.at ?: at), clip)
        }
        settle()
        kick()
        return true
    }

    internal fun next(p: Peer): Copy? = synchronized(this) {
        expire()
        newest?.takeIf { it.clip != null && !paused && p.paused == false && it.id !in p.has }
    }

    /** What was copied during its pause doesn't arrive after it. */
    internal fun paused(p: Peer, on: Boolean) = synchronized(this) {
        if (!on && p.wasPaused) newest?.let { p.has.add(it.id) }
        p.wasPaused = on
        p.paused = on
    }

    internal fun acked(p: Peer, id: String) {
        synchronized(this) { p.has.add(id) }
        p.waiting[id]?.complete(true)
    }

    internal fun age(c: Copy) = (clock() - c.at).coerceIn(0, DAY)

    private fun settle() {
        val now = synchronized(this) { newest?.takeIf { it.clip != null }?.id }
        for (p in connected) for ((id, f) in p.waiting) if (id != now && id != p.channel?.sending) f.complete(false)
    }

    private fun kick() = connected.forEach { it.channel?.sync() }

    internal class Recent(private val limit: Int) {
        private val ids = LinkedHashSet<String>()
        fun add(id: String): Boolean {
            if (!ids.add(id)) return false
            if (ids.size > limit) ids.remove(ids.first())
            return true
        }
        operator fun contains(id: String) = id in ids
    }

    companion object {
        const val KEEP = 600_000L
        internal const val DAY = 86_400_000L
        private const val SLACK = 1_000L
        internal fun patience(c: Clip) = 5 + c.data.size / 1_000_000L
    }
}
