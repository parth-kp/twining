package app.twining.core

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** [release] runs once the file is sent or given up on. */
class Source(val name: String, val mime: String, val size: Long, val id: String = UUID.randomUUID().toString().uppercase(), val release: () -> Unit = {}, val open: () -> InputStream)

/** One for each of [targets] devices, with its own id. [Source.release] runs once, after the last of them. */
fun Source.copies(targets: Int): List<Source> {
    val left = AtomicInteger(targets)
    return List(targets) {
        val done = AtomicBoolean()
        Source(name, mime, size, release = { if (done.compareAndSet(false, true) && left.decrementAndGet() == 0) release() }, open = open)
    }
}

/** Reads a file from its own position, so several can read one open file at the same time. */
class FileReader(private val file: FileChannel) : InputStream() {
    private var at = 0L
    override fun read(): Int = ByteArray(1).let { if (read(it) < 0) -1 else it[0].toInt() and 255 }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        return file.read(ByteBuffer.wrap(b, off, len), at).also { if (it > 0) at += it }
    }
}

typealias Progress = (id: String, name: String, done: Long, total: Long) -> Unit

object SafeName {
    fun clean(raw: String): String {
        val s = raw.split('/', '\\').last { true }
            .map { if (it.isISOControl() || it in ":*?\"<>|") '_' else it }.joinToString("")
            .trim().trimStart('.')
        if (s.isEmpty()) return "file"
        if (s.toByteArray().size <= 200) return s
        val ext = s.substringAfterLast('.', "").take(20)
        var stem = s.substringBeforeLast('.')
        while (stem.toByteArray().size > 170) stem = stem.dropLast(1)
        return if (ext.isEmpty()) stem else "$stem.$ext"
    }
}

object Transfer {
    private const val CHUNK = 256 shl 10

    fun send(src: Source, conn: FrameConn, progress: Progress) {
        conn.send(header("offer", "id" to src.id, "name" to src.name, "mime" to src.mime, "total" to src.size))
        val offset = reply("accept", src.id, conn).header.getLong("offset")
        if (offset !in 0..src.size) throw IOException("bad offset")

        // Reads while sending so a cancel from the Mac stops us mid-file.
        val done = CompletableFuture<Frame>()
        thread(name = "twining-done", isDaemon = true) {
            runCatching { reply("done", src.id, conn) }.fold(done::complete, done::completeExceptionally)
        }
        try {
            stream(src, offset, conn, done, progress)
        } catch (e: IOException) {
            // A cancel makes the Mac hang up, so our write can fail before we have read why.
            runCatching { done.get(1, TimeUnit.SECONDS) }.exceptionOrNull()?.cause?.let { if (it is CancelledException) throw it }
            throw e
        }
        if (!await(done).header.optBoolean("ok")) throw DamagedException("${src.name} arrived damaged")
    }

    private fun stream(src: Source, offset: Long, conn: FrameConn, done: CompletableFuture<Frame>, progress: Progress) {
        val hash = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(CHUNK)
        var at = 0L
        src.open().use { input ->
            while (at < src.size) {
                if (done.isCompletedExceptionally) await(done)
                val end = if (at < offset) offset else src.size
                val n = input.read(buf, 0, minOf(CHUNK.toLong(), end - at).toInt())
                if (n < 0) throw DamagedException("${src.name} got shorter while sending")
                hash.update(buf, 0, n)
                if (at >= offset) conn.send(header("chunk", "id" to src.id), buf.copyOf(n))
                at += n
                progress(src.id, src.name, at, src.size)
            }
        }
        conn.send(header("end", "id" to src.id, "sha256" to hash.digest().hex()))
    }

    /** Half-received files are kept so they can resume. After a day the sender isn't coming back for them. */
    fun sweep(partials: File) {
        val old = System.currentTimeMillis() - 86_400_000
        partials.listFiles()?.filter { it.lastModified() < old }?.forEach(File::delete)
    }

    /** Returns false when the sender says bye. [deliver] must move or copy the finished file out of [partials]. */
    fun receive(conn: FrameConn, partials: File, progress: Progress, deliver: (part: File, name: String, mime: String) -> Unit): Boolean {
        val offer = conn.next()
        if (offer.type == "bye") return false
        val id = offer.id
        val total = offer.header.optLong("total", -1)
        if (offer.type != "offer" || total < 0 || !id.matches(Regex("[0-9A-Fa-f-]{36}"))) throw IOException("bad offer")
        val name = SafeName.clean(offer.header.optString("name"))
        partials.mkdirs()
        val part = File(partials, "$id.part")
        val hash = MessageDigest.getInstance("SHA-256")
        var ok = false
        RandomAccessFile(part, "rw").use { out ->
            val buf = ByteArray(1 shl 20)
            var at = 0L
            while (true) {
                val n = out.read(buf)
                if (n < 0) break
                hash.update(buf, 0, n)
                at += n
            }
            if (at > total) {
                out.setLength(0)
                hash.reset()
                at = 0
            }
            conn.send(header("accept", "id" to id, "offset" to at))
            while (true) {
                val f = conn.next()
                if (f.id != id) throw IOException("bad frame")
                when (f.type) {
                    "chunk" -> {
                        at += f.body.size
                        if (at > total) throw IOException("too long")
                        out.write(f.body)
                        hash.update(f.body)
                        progress(id, name, at, total)
                    }
                    "end" -> {
                        ok = at == total && hash.digest().hex() == f.header.optString("sha256")
                        break
                    }
                    "cancel" -> {
                        part.delete()
                        throw CancelledException()
                    }
                    else -> throw IOException("bad frame")
                }
            }
        }
        try {
            if (ok) deliver(part, name, offer.header.optString("mime"))
        } catch (e: Exception) {
            ok = false
            throw e
        } finally {
            part.delete()
            runCatching { conn.send(header("done", "id" to id, "ok" to ok)) }
        }
        if (!ok) throw DamagedException("$name arrived damaged")
        return true
    }

    private fun reply(type: String, id: String, conn: FrameConn): Frame {
        val f = conn.next()
        if (f.type == "cancel") throw CancelledException()
        if (f.type != type || f.id != id) throw IOException("expected $type")
        return f
    }

    private fun <T> await(f: CompletableFuture<T>): T = try {
        f.get()
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }
}
