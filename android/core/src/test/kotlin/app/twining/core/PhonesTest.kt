package app.twining.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import kotlin.concurrent.thread
import kotlin.random.Random

/** One phone connecting to another. */
class PhonesTest {
    private val dir = Files.createTempDirectory("twining").toFile()
    private val now = java.util.concurrent.atomic.AtomicLong(0)
    private val processes = mutableListOf<Process>()

    private inner class Phone(val name: String) : Listener.Events, ClipChannel.Events {
        val keys: Array<KeyManager>
        val id: String
        init {
            val f = File(dir, "$name.p12")
            val r = ProcessBuilder(
                "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=$name", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "secret",
            ).redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor()
            assertEquals(0, r)
            val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "secret".toCharArray()) } }
            keys = KeyManagerFactory.getInstance("SunX509").apply { init(ks, "secret".toCharArray()) }.keyManagers
            id = fingerprint(ks.getCertificate("k") as X509Certificate)
        }

        val gate = Gate { System.currentTimeMillis() + now.get() }
        val share = Share()
        val peers = java.util.concurrent.ConcurrentHashMap<String, Share.Peer>()
        val listener = Listener(keys, gate, System::currentTimeMillis, { Me(name, "phone") }, this)
        val clips = LinkedBlockingQueue<String>()
        val pauses = LinkedBlockingQueue<Boolean>()
        val files = LinkedBlockingQueue<Unit>()
        val served = LinkedBlockingQueue<Visitor>()
        val old = AtomicInteger()
        var onFile: (Visitor) -> Unit = {}

        fun code(): PairLink {
            listener.start(0)
            return PairLink.parse(PairLink.make(listOf("127.0.0.1"), listener.port!!, id, gate.open(), "$name + é"))!!
        }
        fun dial(to: Mac, channel: String, dir: String? = null, secret: String? = null) = Dialer(keys) { Me(name, "phone") }.open(to, "127.0.0.1", to.port, channel, dir, secret)
        fun peer(id: String) = peers.getOrPut(id) { share.Peer() }
        fun run(conn: FrameConn, id: String) = ClipChannel(conn, this, share, peer(id)).also { ch -> thread(isDaemon = true) { runCatching { ch.run() } } }

        /** Pairs, then connects the way the app does: again, without the code. */
        fun pair(with: Phone): ClipChannel {
            val code = with.code()
            dial(code.mac, "clip", secret = code.secret).conn.close()
            val ch = run(dial(code.mac, "clip").conn, with.id)
            assertEquals(false, pauses.poll(5, TimeUnit.SECONDS))
            assertEquals(false, with.pauses.poll(5, TimeUnit.SECONDS))
            return ch
        }

        override fun meet(v: Visitor) = true
        override fun serve(v: Visitor) {
            served.put(v)
            if (v.channel == "clip") ClipChannel(v.conn, this, share, peer(v.fingerprint)).run() else onFile(v)
        }
        override fun outdated() { old.incrementAndGet() }
        override fun clip(clip: Clip) = clips.put(String(clip.data))
        override fun paused(on: Boolean) = pauses.put(on)
        override fun filesWaiting() = files.put(Unit)
        override fun unpaired() {}
        fun got() = clips.poll(5, TimeUnit.SECONDS)
    }

    @After fun stop() {
        processes.forEach { it.destroy() }
        dir.deleteRecursively()
    }

    private fun text(s: String) = Clip("text", "text/plain", "Text", s.toByteArray())
    private val quiet: Progress = { _, _, _, _ -> }

    @Test fun codeCarriesEverything() {
        val a = Phone("A")
        val c = a.code()
        assertEquals("A + é", c.mac.name)
        assertEquals(a.id, c.mac.fingerprint)
        assertTrue(c.mac.dials)
        val there = Mac("B", "f".repeat(64), emptyList(), 0, dials = false)
        assertEquals(listOf(there, c.mac), Mac.listOf(org.json.JSONArray(listOf(there.toJson(), c.mac.toJson())).toString()))
        val stored = c.mac.toJson().apply { remove("dials") }
        assertTrue("saved by 1.3", Mac.listOf("[$stored]").single().dials)
    }

    @Test fun copiesGoBothWays() {
        val a = Phone("A"); val b = Phone("B")
        b.pair(a)
        val first = a.served.poll()!!
        assertTrue(first.paired)
        assertEquals("B", first.name)
        assertFalse(a.served.poll()!!.paired)
        assertEquals(1, a.share.publish(text("from A")))
        assertEquals("from A", b.got())
        assertEquals(1, b.share.publish(text("from B")))
        assertEquals("from B", a.got())
        val big = Random(1).nextBytes(12_000_000)
        assertEquals(1, a.share.publish(Clip("image", "image/png", "x.png", big)))
        assertEquals(String(big), b.got())
    }

    @Test fun codeWorksOnceAndExpires() {
        val a = Phone("A"); val b = Phone("B"); val c = Phone("C")
        val code = a.code()
        assertThrows(IOException::class.java) { b.dial(code.mac, "clip", secret = "wrong") }
        b.dial(code.mac, "clip", secret = code.secret).conn.close()
        assertThrows(IOException::class.java) { c.dial(code.mac, "clip", secret = code.secret) }
        b.dial(code.mac, "file", "up").conn.close()
        val late = a.code()
        now.set(Gate.LIFETIME + 1)
        assertThrows(IOException::class.java) { c.dial(late.mac, "clip", secret = late.secret) }
        a.gate.forget(b.id)
        assertThrows("unpaired", IOException::class.java) { b.dial(code.mac, "clip") }
        val closed = a.code()
        a.gate.close()
        assertThrows(IOException::class.java) { c.dial(closed.mac, "clip", secret = closed.secret) }
    }

    @Test fun refusalsKeepTheCode() {
        val a = Phone("A"); val b = Phone("B")
        val code = a.code()
        val m = code.mac
        assertThrows(DeniedException::class.java) { b.dial(m, "pair", secret = code.secret) }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLSv1.3")
        ctx.init(b.keys, arrayOf(object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, t: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, t: String) {}
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        }), null)
        val old = FrameConn(ctx.socketFactory.createSocket("127.0.0.1", m.port) as javax.net.ssl.SSLSocket)
        old.send(header("hello", "v" to 1, "ch" to "clip", "name" to "Old", "secret" to code.secret))
        assertEquals("denied", old.next().type)
        assertEquals(1, a.old.get())
        repeat(40) { java.net.Socket("127.0.0.1", m.port).close() }
        b.dial(m, "clip", secret = code.secret).conn.close()
        assertThrows("impostor", IOException::class.java) { b.dial(m.copy(fingerprint = "0".repeat(64)), "clip") }
    }

    @Test fun silentVisitorsDontBlockOthers() {
        val a = Phone("A"); val b = Phone("B")
        val code = a.code()
        val silent = List(30) { java.net.Socket("127.0.0.1", code.mac.port) }
        Thread.sleep(16_000)
        b.dial(code.mac, "clip", secret = code.secret).conn.close()
        silent.forEach { it.close() }
    }

    /** The other phone dials again before we notice its first connection is gone. */
    @Test fun aNewConnectionReplacesTheOld() {
        val a = Phone("A"); val b = Phone("B")
        val code = a.code()
        b.dial(code.mac, "clip", secret = code.secret).conn.close()
        val replies = mutableListOf<FrameConn>()
        repeat(20) { n ->
            val conn = b.dial(code.mac, "clip").conn
            replies += conn
            val ch = b.run(conn, a.id)
            replies.getOrNull(n - 1)?.close()
            assertEquals(false, b.pauses.poll(5, TimeUnit.SECONDS))
            assertEquals(false, a.pauses.poll(5, TimeUnit.SECONDS))
            a.share.publish(text("a$n"))
            assertEquals("a$n", b.got())
            b.share.publish(text("b$n"))
            assertEquals("b$n", a.got())
            assertTrue(ch.check())
        }
        assertNull(a.clips.poll())
        assertNull(b.clips.poll())
    }

    @Test fun aReplacedConnectionThatStartsLateStaysOut() {
        val a = Phone("A"); val b = Phone("B")
        val code = a.code()
        val first = b.dial(code.mac, "clip", secret = code.secret).conn
        val late = ClipChannel(first, b, b.share, b.peer(a.id))
        first.close()
        b.run(b.dial(code.mac, "clip").conn, a.id)
        assertEquals(false, b.pauses.poll(5, TimeUnit.SECONDS))
        assertThrows(IOException::class.java) { late.run() }
        a.pauses.poll(5, TimeUnit.SECONDS)
        assertEquals(1, b.share.publish(text("still here")))
        assertEquals("still here", a.got())
    }

    @Test fun pausesHoldBothWays() {
        val a = Phone("A"); val b = Phone("B")
        b.pair(a)
        a.share.pause(true)
        assertEquals(true, b.pauses.poll(5, TimeUnit.SECONDS))
        assertEquals(0, b.share.publish(text("while A is paused")))
        a.share.pause(false)
        assertEquals("catches up", "while A is paused", a.got())
        b.share.pause(true)
        assertEquals(true, a.pauses.poll(5, TimeUnit.SECONDS))
        assertEquals(0, b.share.publish(text("no")))
        assertNull(a.clips.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun filesBothWays() {
        val a = Phone("A"); val b = Phone("B")
        val data = Random(2).nextBytes(9_000_000)
        val got = LinkedBlockingQueue<ByteArray>()
        fun source() = Source("Trip.mov", "video/quicktime", data.size.toLong()) { ByteArrayInputStream(data) }
        a.onFile = { v ->
            if (v.dir == "down") { Transfer.send(source(), v.conn, quiet); v.conn.send(header("bye")); runCatching { v.conn.next() } }
            else while (Transfer.receive(v.conn, File(dir, "a"), quiet) { p, _, _ -> got.put(p.readBytes()) }) Unit
        }
        val code = a.code()
        b.dial(code.mac, "clip", secret = code.secret).conn.close()
        val ch = ClipChannel(b.dial(code.mac, "clip").conn, b, b.share, b.peer(a.id))
        thread(isDaemon = true) { runCatching { ch.run() } }
        val up = b.dial(code.mac, "file", "up").conn
        Transfer.send(source(), up, quiet)
        up.send(header("bye"))
        assertArrayEquals(data, got.poll(10, TimeUnit.SECONDS))
        val down = b.dial(code.mac, "file", "down").conn
        assertTrue(Transfer.receive(down, File(dir, "b"), quiet) { p, n, _ -> assertEquals("Trip.mov", n); got.put(p.readBytes()) })
        assertFalse(Transfer.receive(down, File(dir, "b"), quiet) { _, _, _ -> })
        assertArrayEquals(data, got.poll())
    }

    /** Two phones that know each other and the same computer: every copy arrives once. */
    @Test fun triangleWithAComputer() {
        val path = System.getProperty("twining.peer").orEmpty()
        assumeTrue("set -PtwiningPeer to run", path.isNotEmpty())
        val p = ProcessBuilder(path, File(dir, "state").path, File(dir, "down").path).redirectErrorStream(true).start().also(processes::add)
        val said = LinkedBlockingQueue<String>()
        thread(isDaemon = true) { runCatching { p.inputStream.bufferedReader().forEachLine(said::put) } }
        fun tell(s: String) = p.outputStream.run { write("$s\n".toByteArray()); flush() }
        fun expect(prefix: String): String { while (true) { val l = said.poll(8, TimeUnit.SECONDS) ?: throw AssertionError("no $prefix"); if (l.startsWith(prefix)) return l } }
        val a = Phone("A"); val b = Phone("B")
        b.pair(a)
        for (x in listOf(a, b)) {
            tell("pair")
            val code = PairLink.parse(expect("QR ").removePrefix("QR "))!!
            val c = runCatching { x.dial(code.mac, "clip", secret = code.secret) }.getOrElse { PairLink.parse(expect("QR ").removePrefix("QR "))!!.let { n -> x.dial(n.mac, "clip", secret = n.secret) } }
            x.run(c.conn, code.mac.fingerprint)
            assertEquals(false, x.pauses.poll(5, TimeUnit.SECONDS))
        }
        a.share.publish(text("one"))
        assertTrue(expect("CLIP text").endsWith("one"))
        assertEquals("one", b.got())
        tell("text two")
        assertEquals("two", a.got())
        assertEquals("two", b.got())
        b.share.publish(text("three"))
        assertEquals("three", a.got())
        assertTrue(expect("CLIP text").endsWith("three"))
        Thread.sleep(1_000)
        assertNull(a.clips.poll())
        assertNull(b.clips.poll())
        assertTrue(said.none { it.startsWith("CLIP") })
    }
}
