package app.twining

import android.os.SystemClock
import app.twining.core.CancelledException
import app.twining.core.Clip
import app.twining.core.ClipChannel
import app.twining.core.DamagedException
import app.twining.core.DeniedException
import app.twining.core.FrameConn
import app.twining.core.Mac
import app.twining.core.Share
import app.twining.core.Source
import app.twining.core.Transfer
import app.twining.core.header
import app.twining.core.shortName
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Everything about one paired computer. Nothing here waits for another one. */
class Line(private val link: Link, share: Share, @Volatile var mac: Mac) {
    val id = mac.fingerprint
    val peer = share.Peer()
    private val folder = link.partials(id)
    private val clips = Executors.newSingleThreadExecutor()
    private val files = Executors.newSingleThreadExecutor()
    private val nudge = Semaphore(0)
    private val found = ConcurrentLinkedDeque<Pair<String, Int>>()
    private val outbox = ConcurrentLinkedDeque<Source>()
    private val channels = Channels(share)

    @Volatile private var channel: ClipChannel? = null
    @Volatile private var live: Pair<String, Int>? = null
    @Volatile private var running = false
    @Volatile private var gone = false
    @Volatile private var fileConn: FrameConn? = null
    @Volatile private var cancelled: String? = null
    @Volatile var moving: Moving? = null
        private set

    private val theirPause get() = peer.paused == true
    val connected get() = channel != null
    val busy get() = moving != null || outbox.isNotEmpty()
    val name get() = mac.label ?: mac.name
    val device get() = Device(id, name, mac.ownIcon ?: mac.icon ?: "laptop", connected, connected && theirPause)

    init { Transfer.sweep(folder) }

    fun start() {
        if (running || gone) return
        running = true
        thread(name = "twining-link") {
            var fails = 0
            while (running) {
                val conn = connect()
                if (conn == null) {
                    val wait = WAITS[minOf(fails++, WAITS.lastIndex)]
                    nudge.tryAcquire(if (link.watched) minOf(wait, 3) else wait, TimeUnit.SECONDS)
                    nudge.drainPermits()
                    continue
                }
                fails = 0
                val ch = channels.open(conn)
                channel = ch
                link.connected()
                if (outbox.isNotEmpty()) files.execute(::drain)
                runCatching { ch.run() }
                channel = null
                link.refresh()
                if (!running) break
                link.search()
                nudge.drainPermits()
                nudge.tryAcquire(500, TimeUnit.MILLISECONDS)
            }
            running = false
        }
    }

    fun stop() {
        running = false
        channel?.close()
        nudge.release()
    }

    /** Ends the pairing. [tell] is false when the computer ended it. */
    fun forget(tell: Boolean) {
        gone = true
        running = false
        val ch = channel
        clips.execute {
            if (tell) runCatching { ch?.unpair() }
            ch?.close()
        }
        nudge.release()
        fileConn?.close()
        outbox.forEach(::drop)
        files.execute { folder.deleteRecursively() }
        clips.shutdown()
        files.shutdown()
    }

    /** Something changed (network, screen, app opened): reconnect now, or prove the link is alive. */
    fun poke() {
        val ch = channel
        if (ch != null) work { ch.check() } else nudge.release()
    }

    /** [short] is the start of the computer's fingerprint. Computers on 1.2 don't say. */
    fun found(short: String?, host: String, port: Int) {
        if (connected || short != null && !id.startsWith(short)) return
        found.addFirst(host to port)
        nudge.release()
    }

    fun renamed(name: String, icon: String) = channel?.tellName(name, icon)

    private fun work(f: () -> Unit) = runCatching { clips.execute(f) }.let { }

    private fun connect(): FrameConn? {
        val m = mac
        for ((h, p) in (found.toList() + listOfNotNull(live) + m.hosts.map { it to m.port }).distinct()) {
            try {
                val o = link.dialer.open(m, h, p, "clip")
                live = h to p
                link.save(this, mac.copy(name = o.name, icon = o.icon ?: m.icon, v = o.conn.v, hosts = (listOf(h) + m.hosts).distinct().take(4), port = p))
                return o.conn
            } catch (e: DeniedException) {
                link.forget(this, "$name no longer recognises this phone. Pair again.")
                return null
            } catch (_: Exception) {
            }
        }
        found.clear()
        return null
    }

    private inner class Channels(private val share: Share) : ClipChannel.Events {
        fun open(conn: FrameConn) = ClipChannel(conn, this, share, peer)

        override fun clip(clip: Clip) = link.received(clip)
        override fun paused(on: Boolean) {
            link.refresh()
            if (!on && outbox.isNotEmpty()) files.execute(::drain)
        }
        override fun filesWaiting() = files.execute(::pull)
        override fun unpaired() = link.forget(this@Line, "Unpaired from $name.")
        override fun renamed(name: String, icon: String?) =
            link.save(this@Line, mac.copy(name = shortName(name).ifEmpty { mac.name }, icon = icon ?: mac.icon))
    }

    // Files

    fun send(sources: List<Source>) {
        if (gone) return sources.forEach { it.release() }
        outbox.addAll(sources)
        runCatching { files.execute(::drain) }
    }

    fun resumed() = runCatching { if (outbox.isNotEmpty()) files.execute(::drain) }.let { }

    fun cancel() {
        val m = moving ?: return
        val c = fileConn
        if (m.outgoing) outbox.filter { it.id == m.id }.forEach(::drop)
        cancelled = m.id
        thread {
            runCatching { c?.send(header("cancel", "id" to m.id)) }
            // Closing with unread data resets the connection, which can destroy the cancel in flight.
            Thread.sleep(500)
            c?.close()
        }
        moving = null
        link.refresh()
    }

    private fun openFiles(dir: String): FrameConn? {
        val (h, p) = live ?: return null
        return runCatching { link.dialer.open(mac, h, p, "file", dir).conn }.getOrNull()?.also { fileConn = it }
    }

    private fun drop(s: Source) {
        outbox.remove(s)
        s.release()
    }

    private fun drain() {
        if (gone || outbox.isEmpty() || !connected || theirPause || link.paused) return
        val conn = openFiles("up") ?: return
        try {
            while (true) {
                val s = outbox.peek() ?: break
                try {
                    Transfer.send(s, conn, progress(true))
                    drop(s)
                    moving = null
                    link.finished(Item("file", s.name, s.size, true))
                } catch (e: CancelledException) {
                    drop(s)
                    break
                } catch (e: DamagedException) {
                    drop(s)
                    link.notice("${s.name} changed while sending. Try again.")
                    break
                }
            }
            if (outbox.isEmpty()) conn.send(header("bye"))
        } catch (_: IOException) {
        } catch (e: SecurityException) {
            outbox.peek()?.let { drop(it); link.notice("Can't read ${it.name}.") }
        } finally {
            conn.close()
            fileConn = null
            moving = null
            link.refresh()
        }
        if (outbox.isNotEmpty()) link.later(2_000) { runCatching { files.execute(::drain) } }
    }

    private fun pull() {
        Transfer.sweep(folder)
        if (gone || link.paused) return
        val conn = openFiles("down") ?: return
        try {
            while (Transfer.receive(conn, folder, progress(false)) { part, name, _ ->
                    val size = part.length()
                    val (uri, place) = link.keep(part, name)
                    moving = null
                    link.arrived(Item("file", name, size, false), uri, place)
                }) Unit
        } catch (e: DamagedException) {
            link.notice("A file arrived damaged and was discarded. Send it again.")
        } catch (_: Exception) {
        } finally {
            conn.close()
            fileConn = null
            cancelled?.let { File(folder, "$it.part").delete(); cancelled = null }
            moving = null
            link.refresh()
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
                moving = Moving(id, this.id, this.name, name, done, total, outgoing, rate)
                link.refresh()
            }
        }
    }

    private companion object {
        val WAITS = longArrayOf(1, 2, 5, 10, 30, 60, 300)
    }
}
