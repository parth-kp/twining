package app.twining.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** The rules for copies, against a scripted computer. Time only moves when a test says so. */
class ShareTest {
    @Volatile private var now = 1_000_000L
    private val share = Share { now }
    private val open = mutableListOf<AutoCloseable>()

    @After fun stop() = open.forEach { runCatching { it.close() } }

    private inner class Fake(v: Int, val peer: Share.Peer = share.Peer()) : ClipChannel.Events {
        val used = LinkedBlockingQueue<String>()
        val conn: FrameConn
        val got = LinkedBlockingQueue<Frame>()

        init {
            val server = context.serverSocketFactory.createServerSocket(0) as SSLServerSocket
            val near = context.socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket
            thread(isDaemon = true) { near.startHandshake() }
            val far = (server.accept() as SSLSocket).apply { startHandshake() }
            open += listOf(server, near, far)
            conn = FrameConn(far)
            val channel = ClipChannel(FrameConn(near) { now }.also { it.v = v }, this, share, peer)
            thread(isDaemon = true) { runCatching { channel.run() } }
            thread(isDaemon = true) { runCatching { while (true) got.put(conn.next()) } }
        }

        fun send(id: String, text: String, age: Long? = null) = conn.send(header("clip", "id" to id, "kind" to "text", "mime" to "text/plain", "name" to "Text", "age" to age), text.toByteArray())
        fun ready() = apply { conn.send(header("pause", "on" to false)); Thread.sleep(150) }
        fun ack(id: String) = conn.send(header("ack", "id" to id))
        fun next(type: String): Frame {
            while (true) (got.poll(3, TimeUnit.SECONDS) ?: throw AssertionError("no $type")).let { if (it.type == type) return it }
        }
        fun quiet(type: String): Boolean { Thread.sleep(250); return got.none { it.type == type } }
        fun uses(text: String) = assertEquals(text, used.poll(3, TimeUnit.SECONDS))
        fun usesNothing() = assertNull(used.poll(250, TimeUnit.MILLISECONDS))

        override fun clip(clip: Clip) = used.put(String(clip.data))
        override fun paused(on: Boolean) {}
        override fun filesWaiting() {}
        override fun unpaired() {}
    }

    @Test fun passesOnWithTheSameIdAndAge() {
        val (a, b) = Fake(2).ready() to Fake(2).ready()
        a.send("one", "hello", age = 4_000)
        a.uses("hello")
        assertEquals("one", a.next("ack").id)
        val f = b.next("clip")
        assertEquals("one", f.id)
        assertEquals(4_000, f.header.getLong("age"))
        b.ack("one")
        b.send("one", "hello", age = 4_000)
        assertEquals("one", b.next("ack").id)
        b.usesNothing()
        assertTrue("never back to where it came from", a.quiet("clip"))
    }

    @Test fun olderNeverReplacesNewer() {
        val (a, b) = Fake(2).ready() to Fake(2).ready()
        a.send("new", "new", age = 1_000)
        a.uses("new")
        b.next("clip")
        b.ack("new")
        b.send("old", "old", age = 9_000)
        assertEquals("still confirmed", "old", b.next("ack").id)
        b.usesNothing()
        assertTrue(a.quiet("clip"))
        share.touched()
        a.send("before", "before the password", age = 3_000)
        a.usesNothing()
    }

    @Test fun timeIsTakenWhenTheHeaderArrives() {
        val a = Fake(2).ready()
        val body = "slow picture".toByteArray()
        val head = header("clip", "id" to "slow", "kind" to "text", "mime" to "text/plain", "name" to "Text", "age" to 0, "size" to body.size).toString().toByteArray()
        val out = conn(a)
        out.write(byteArrayOf(0, 0, 0, head.size.toByte()) + head)
        out.flush()
        Thread.sleep(200)
        now += 5_000
        val b = Fake(2).ready()
        b.send("quick", "quick text", age = 0)
        b.uses("quick text")
        now += 5_000
        out.write(body)
        out.flush()
        a.usesNothing()
    }

    private fun conn(f: Fake) = FrameConn::class.java.getDeclaredField("output").apply { isAccessible = true }.get(f.conn) as java.io.OutputStream

    @Test fun anOldComputerCatchingUpLoses() {
        val a = Fake(2).ready()
        a.send("known", "known", age = 60_000)
        a.uses("known")
        val old = Fake(1).ready()
        old.send("late", "ten minutes old")
        old.usesNothing()
        now += 4_000
        old.send("fresh", "fresh")
        old.uses("fresh")
        assertEquals("fresh", a.next("clip").id)
    }

    @Test fun anOldComputerIsOnlyToldOfAPause() {
        assertTrue(Fake(1).quiet("pause"))
        share.pause(true)
        val old = Fake(1)
        assertTrue(old.next("pause").header.getBoolean("on"))
        old.conn.send(header("pause", "on" to false))
        assertTrue("reminded", old.next("pause").header.getBoolean("on"))
        share.pause(false)
        assertFalse(old.next("pause").header.getBoolean("on"))
        thread { share.publish(Clip("text", "text/plain", "Text", "hi".toByteArray())) }
        old.next("clip")
    }

    @Test fun waitsToHearIfTheOtherIsPaused() {
        val a = Fake(2)
        assertFalse(a.next("pause").header.getBoolean("on"))
        val sent = LinkedBlockingQueue<Int>()
        thread { sent.put(share.publish(Clip("text", "text/plain", "Text", "hi".toByteArray()))) }
        assertTrue(a.quiet("clip"))
        a.ready()
        a.ack(a.next("clip").id)
        assertEquals(1, sent.poll(3, TimeUnit.SECONDS))
    }

    @Test fun nothingFromBeforeAPauseArrivesAfterIt() {
        val a = Fake(2).ready()
        a.send("x", "x")
        a.uses("x")
        share.pause(true)
        a.send("y", "y")
        assertEquals("y", generateSequence { a.next("ack").id }.first { it == "y" })
        a.usesNothing()
        share.pause(false)
        assertTrue(Fake(2).ready().quiet("clip"))
    }

    @Test fun nothingFromDuringTheirPauseArrivesAfterIt() {
        val (a, b) = Fake(2).ready() to Fake(2).ready()
        a.conn.send(header("pause", "on" to true))
        Thread.sleep(150)
        b.send("private", "private")
        b.uses("private")
        a.ready()
        assertTrue(a.quiet("clip"))
        b.send("later", "later")
        assertEquals("later", a.next("clip").id)
    }

    @Test fun aSlowDeviceSkipsToTheLatest() {
        val a = Fake(2).ready()
        val counts = LinkedBlockingQueue<Int>()
        for (s in listOf("1", "2", "3")) { thread { counts.put(share.publish(Clip("text", "text/plain", "Text", s.toByteArray()))) }; Thread.sleep(150) }
        val first = a.next("clip")
        assertEquals("1", String(first.body))
        a.ack(first.id)
        val last = a.next("clip")
        assertEquals("3", String(last.body))
        a.ack(last.id)
        assertEquals(2, List(3) { counts.poll(3, TimeUnit.SECONDS)!! }.sum())
    }

    @Test fun forgetsTheContentAfterTenMinutes() {
        Fake(2).ready().run { send("x", "x"); uses("x") }
        now += Share.KEEP + 1
        assertTrue(Fake(2).ready().quiet("clip"))
    }

    @Test fun aStalledDeviceDoesNotHoldUpTheOthers() {
        val (stuck, fine) = Fake(2).ready() to Fake(2).ready()
        thread { share.publish(Clip("text", "text/plain", "Text", "hi".toByteArray())) }
        val f = fine.next("clip")
        fine.ack(f.id)
        stuck.next("clip")
        fine.send("next", "next")
        fine.uses("next")
    }

    @Test fun largeCopiesBothWaysAtOnce() {
        val a = Fake(2).ready()
        val big = "x".repeat(40_000_000)
        val sent = LinkedBlockingQueue<Int>()
        thread { sent.put(share.publish(Clip("text", "text/plain", "Text", big.toByteArray()))) }
        thread { a.send("theirs", big) }
        a.ack(a.next("clip").id)
        assertEquals(1, sent.poll(10, TimeUnit.SECONDS))
        assertEquals("theirs", a.next("ack").id)
    }

    companion object {
        private val context: SSLContext by lazy {
            val f = Files.createTempDirectory("twining").resolve("k.p12").toFile()
            ProcessBuilder(
                "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", "k", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=k", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "secret",
            ).start().waitFor()
            val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "secret".toCharArray()) } }
            val trust = javax.net.ssl.TrustManagerFactory.getInstance("PKIX").apply { init(KeyStore.getInstance("PKCS12").apply { load(null); setCertificateEntry("k", ks.getCertificate("k")) }) }
            f.delete()
            SSLContext.getInstance("TLSv1.3").apply { init(KeyManagerFactory.getInstance("SunX509").apply { init(ks, "secret".toCharArray()) }.keyManagers, trust.trustManagers, null) }
        }
    }
}
