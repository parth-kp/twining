package app.twining.core

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class Clip(val kind: String, val mime: String, val name: String, val data: ByteArray)

/** The long-lived channel. [run] blocks until the link drops. */
class ClipChannel(private val conn: FrameConn, private val events: Events) {
    interface Events {
        fun clip(clip: Clip)
        fun paused(on: Boolean)
        fun filesWaiting()
        fun unpaired()
    }

    private val acks = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

    fun run() {
        try {
            while (true) {
                val f = conn.next()
                when (f.type) {
                    "clip" -> {
                        val h = f.header
                        events.clip(Clip(h.optString("kind"), h.optString("mime"), h.optString("name"), f.body))
                        conn.send(header("ack", "id" to f.id))
                    }
                    "ack" -> acks.remove(f.id)?.complete(true)
                    "pong" -> acks.remove("ping")?.complete(true)
                    "pause" -> events.paused(f.header.optBoolean("on"))
                    "files" -> events.filesWaiting()
                    "unpair" -> events.unpaired()
                }
            }
        } finally {
            conn.close()
            acks.values.forEach { it.complete(false) }
        }
    }

    fun send(clip: Clip): Boolean {
        val id = UUID.randomUUID().toString()
        return expectReply(id, 5 + clip.data.size / 1_000_000L) {
            conn.send(header("clip", "id" to id, "kind" to clip.kind, "mime" to clip.mime, "name" to clip.name), clip.data)
        }
    }

    /** Closes the channel if the Mac has silently gone away. */
    fun check(): Boolean = expectReply("ping", 4) { conn.send(header("ping")) }

    fun pause(on: Boolean) = conn.send(header("pause", "on" to on))
    fun unpair() = conn.send(header("unpair"))
    fun close() = conn.close()

    private fun expectReply(id: String, seconds: Long, send: () -> Unit): Boolean {
        val f = acks.computeIfAbsent(id) { CompletableFuture() }
        val ok = runCatching { send(); f.get(seconds, TimeUnit.SECONDS) }.getOrDefault(false)
        acks.remove(id)
        if (!ok) conn.close()
        return ok
    }
}
