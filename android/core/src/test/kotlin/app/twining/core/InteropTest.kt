package app.twining.core

import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import kotlin.concurrent.thread
import kotlin.random.Random

/** Runs the phone side against the real Mac hub (TwiningPeer). */
class InteropTest {
    private val peerPath = System.getProperty("twining.peer").orEmpty()
    private val secondPath = System.getProperty("twining.peer2").orEmpty().ifEmpty { peerPath }
    private val dir = Files.createTempDirectory("twining").toFile()
    private val phone by lazy { keys("phone") }
    private lateinit var mac: Computer
    private val all = mutableListOf<Computer>()
    private val link get() = mac.link

    inner class Computer(path: String, val home: File) {
        private val lines = LinkedBlockingQueue<String>()
        val process: Process = ProcessBuilder(path, File(home, "state").path, File(home, "down").path).redirectErrorStream(true).start()
        val link: PairLink

        init {
            all += this
            thread(isDaemon = true) { runCatching { process.inputStream.bufferedReader().forEachLine(lines::put) } }
            link = PairLink.parse(expect("QR ").removePrefix("QR "))!!
        }

        fun expect(prefix: String, seconds: Long = 8): String {
            val seen = mutableListOf<String>()
            while (true) {
                val l = lines.poll(seconds, TimeUnit.SECONDS) ?: throw AssertionError("no '$prefix', saw $seen")
                if (l.startsWith(prefix)) return l
                seen += l
            }
        }

        /** Lines with [prefix] that arrive within [ms]. */
        fun all(prefix: String, ms: Long): List<String> {
            Thread.sleep(ms)
            return generateSequence { lines.poll() }.filter { it.startsWith(prefix) }.toList()
        }

        fun tell(s: String) = process.outputStream.run { write("$s\n".toByteArray()); flush() }
    }

    @Before fun start() {
        assumeTrue("set -PtwiningPeer to run", peerPath.isNotEmpty())
        mac = Computer(peerPath, dir)
    }

    private fun second() = Computer(secondPath, File(dir, "two").apply { mkdirs() })

    @After fun stop() {
        all.forEach { it.process.destroy() }
        dir.deleteRecursively()
    }

    private fun expect(prefix: String) = mac.expect(prefix)
    private fun tell(s: String) = mac.tell(s)

    private fun keys(name: String): Array<KeyManager> {
        val f = File(dir, "$name.p12")
        val r = ProcessBuilder(
            "${System.getProperty("java.home")}/bin/keytool", "-genkeypair", "-alias", name, "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-storetype", "PKCS12", "-keystore", f.path, "-storepass", "secret",
        ).redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor()
        assertEquals(0, r)
        val ks = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, "secret".toCharArray()) } }
        return KeyManagerFactory.getInstance("SunX509").apply { init(ks, "secret".toCharArray()) }.keyManagers
    }

    private fun dial(keys: Array<KeyManager>, channel: String, dir: String? = null, secret: String? = null, mac: Mac = link.mac) =
        Dialer(keys) { Me("Test Phone", "phone") }.open(mac, "127.0.0.1", mac.port, channel, dir, secret).conn

    private class Seen : ClipChannel.Events {
        val clips = LinkedBlockingQueue<Clip>()
        val pauses = LinkedBlockingQueue<Boolean>()
        val files = LinkedBlockingQueue<Unit>()
        override fun clip(clip: Clip) = clips.put(clip)
        override fun paused(on: Boolean) = pauses.put(on)
        override fun filesWaiting() = files.put(Unit)
        override fun unpaired() {}
        fun text() = clips.poll(5, TimeUnit.SECONDS)?.let { String(it.data) }
    }

    private fun pair(seen: Seen = Seen(), share: Share = Share(), peer: Share.Peer = share.Peer(), to: Computer = mac, secret: String? = to.link.secret): ClipChannel {
        val ch = ClipChannel(dial(phone, "clip", secret = secret, mac = to.link.mac), seen, share, peer)
        thread(isDaemon = true) { runCatching { ch.run() } }
        assertEquals(false, seen.pauses.poll(5, TimeUnit.SECONDS))
        return ch
    }

    /** Copies from a 1.2 computer in the first 3 seconds count as old. */
    private fun settle() = Thread.sleep(3_200)

    private fun text(s: String) = Clip("text", "text/plain", "Text", s.toByteArray())

    private fun source(data: ByteArray, name: String = "a.bin", open: () -> InputStream = { ByteArrayInputStream(data) }) =
        Source(name, "application/octet-stream", data.size.toLong(), open = open)

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).hex()
    private val quiet: Progress = { _, _, _, _ -> }

    @Test fun clipsBothWays() {
        val seen = Seen()
        val share = Share()
        val ch = pair(seen, share)
        assertEquals(1, share.publish(text("héllo 👋\nline two")))
        expect("CLIP text")
        settle()
        tell("text from the mac")
        assertEquals("from the mac", String(seen.clips.poll(5, TimeUnit.SECONDS)!!.data))
        expect("SENT true")
        val img = Random(1).nextBytes(12_000_000)
        assertEquals(1, share.publish(Clip("image", "image/png", "x.png", img)))
        assertEquals("CLIP image ${img.size} ${sha(img)}", expect("CLIP image"))
        assertTrue(ch.check())
    }

    @Test fun refusesStrangersAndReplays() {
        val stranger = keys("stranger")
        assertThrows(IOException::class.java) { dial(stranger, "clip") }
        assertThrows(IOException::class.java) { dial(stranger, "clip", secret = "wrong") }
        pair()
        assertThrows(IOException::class.java) { dial(stranger, "clip", secret = link.secret) }
        assertThrows(IOException::class.java) { dial(stranger, "file", "up") }
        dial(phone, "file", "up").close()
    }

    @Test fun refusesImpostorMac() {
        assertThrows(IOException::class.java) { dial(phone, "clip", secret = link.secret, mac = link.mac.copy(fingerprint = "0".repeat(64))) }
    }

    @Test fun filesBothWaysWithoutOverwriting() {
        val seen = Seen()
        pair(seen)
        val data = Random(2).nextBytes(3_000_001)
        val up = dial(phone, "file", "up")
        Transfer.send(source(data, "../../evil/a.bin"), up, quiet)
        Transfer.send(source(ByteArray(0)), up, quiet)
        up.send(header("bye"))
        val first = File(expect("FILE ").removePrefix("FILE "))
        val second = File(expect("FILE ").removePrefix("FILE "))
        assertEquals(File(dir, "down").canonicalPath, first.parentFile.canonicalPath)
        assertArrayEquals(data, first.readBytes())
        assertEquals("a 2.bin", second.name)

        tell("file ${first.path}")
        assertNotNull(seen.files.poll(5, TimeUnit.SECONDS))
        val down = dial(phone, "file", "down")
        var got: ByteArray? = null
        assertTrue(Transfer.receive(down, File(dir, "parts"), quiet) { p, n, _ -> assertEquals("a.bin", n); got = p.readBytes() })
        assertArrayEquals(data, got)
        assertFalse(Transfer.receive(down, File(dir, "parts"), quiet) { _, _, _ -> })
    }

    @Test fun resumesUploadAfterDrop() {
        pair()
        val data = Random(3).nextBytes(8_000_000)
        val src = source(data)
        val c1 = dial(phone, "file", "up")
        assertThrows(IOException::class.java) {
            Transfer.send(src, c1) { _, _, done, _ -> if (done > 4_000_000) { Thread.sleep(300); c1.close() } }
        }
        Thread.sleep(300)
        val probe = dial(phone, "file", "up")
        probe.send(header("offer", "id" to src.id, "name" to src.name, "total" to src.size))
        val offset = probe.next().header.getLong("offset")
        assertTrue("offset $offset", offset in 1_000_000 until 8_000_000)
        probe.close()
        Thread.sleep(200)
        Transfer.send(src, dial(phone, "file", "up").also { c -> thread { Thread.sleep(3000); c.close() } }, quiet)
        assertArrayEquals(data, File(dir, "down/a.bin").readBytes())
    }

    @Test fun resumesDownloadAfterDrop() {
        val seen = Seen()
        pair(seen)
        val data = Random(4).nextBytes(20_000_000)
        val f = File(dir, "big.bin").apply { writeBytes(data) }
        tell("file ${f.path}")
        assertNotNull(seen.files.poll(5, TimeUnit.SECONDS))
        val parts = File(dir, "parts")
        val c = dial(phone, "file", "down")
        assertThrows(IOException::class.java) {
            Transfer.receive(c, parts, { _, _, done, _ -> if (done > 5_000_000) c.close() }) { _, _, _ -> }
        }
        val kept = parts.listFiles()!!.single().length()
        assertTrue(kept >= 5_000_000)
        assertNotNull("Mac offers again", seen.files.poll(8, TimeUnit.SECONDS))
        var firstSeen = 0L
        var got: ByteArray? = null
        Transfer.receive(dial(phone, "file", "down"), parts, { _, _, done, _ -> if (firstSeen == 0L) firstSeen = done }) { p, _, _ -> got = p.readBytes() }
        assertTrue(firstSeen > kept)
        assertArrayEquals(data, got)
    }

    @Test fun macCanCancelUpload() {
        pair()
        fun slow() = source(ByteArray(50_000_000)) {
            object : InputStream() {
                override fun read() = 0
                override fun read(b: ByteArray, o: Int, n: Int): Int { Thread.sleep(20); return n }
            }
        }
        repeat(6) { n ->
            val c = dial(phone, "file", "up")
            thread { Thread.sleep(400L + 30 * n); tell("cancel") }
            assertThrows("round $n", CancelledException::class.java) { Transfer.send(slow(), c, quiet) }
            Thread.sleep(600)
        }
        assertFalse(File(dir, "down/a.bin").exists())
        assertEquals(emptyList<File>(), File(dir, "state/partial").walk().filter { it.isFile }.toList())
    }

    @Test fun clearsAbandonedFiles() {
        val parts = File(dir, "state/partial").apply { mkdirs() }
        val old = File(parts, "old.part").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 2 * 86_400_000L) }
        val recent = File(parts, "recent.part").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 3_600_000L) }
        pair()
        assertFalse("two days old", old.exists())
        assertTrue("an hour old can still resume", recent.exists())
        val c = dial(phone, "file", "up")
        assertThrows(IOException::class.java) {
            Transfer.send(source(Random(5).nextBytes(8_000_000)), c) { _, _, done, _ -> if (done > 4_000_000) { Thread.sleep(300); c.close() } }
        }
        Thread.sleep(300)
        assertEquals("the unfinished upload is kept", 2, parts.listFiles()!!.size)
        tell("unpair")
        expect("STATE unpaired")
        Thread.sleep(200)
        assertTrue("nothing is left after unpairing", parts.listFiles().orEmpty().isEmpty())
    }

    @Test fun phoneSweepsOnlyOldFiles() {
        val parts = File(dir, "phone").apply { mkdirs() }
        File(parts, "old.part").apply { writeText("x"); setLastModified(System.currentTimeMillis() - 2 * 86_400_000L) }
        File(parts, "recent.part").writeText("x")
        Transfer.sweep(parts)
        assertEquals(listOf("recent.part"), parts.list()!!.toList())
    }

    @Test fun pauseAndUnpair() {
        val seen = Seen()
        val share = Share()
        val conn = dial(phone, "clip", secret = link.secret)
        val ch = ClipChannel(conn, seen, share, share.Peer())
        thread(isDaemon = true) { runCatching { ch.run() } }
        assertEquals(false, seen.pauses.poll(5, TimeUnit.SECONDS))
        tell("pause")
        assertEquals(true, seen.pauses.poll(5, TimeUnit.SECONDS))
        tell("text secret")
        expect("SENT false")
        assertNull(seen.clips.poll(300, TimeUnit.MILLISECONDS))
        assertEquals("nothing reaches a paused computer", 0, share.publish(text("no")))
        if (conn.v < 2) share.pause(false) else tell("resume")
        expect("STATE connected paused=false")
        share.pause(true)
        assertEquals(0, share.publish(text("no")))
        share.pause(false)
        assertEquals("nothing arrives late", emptyList<String>(), mac.all("CLIP", 500))
        assertEquals(1, share.publish(text("yes")))
        tell("unpair")
        expect("STATE unpaired")
        Thread.sleep(200)
        assertThrows(IOException::class.java) { dial(phone, "clip") }
    }

    @Test fun passesCopiesBetweenComputers() {
        val pc = second()
        val share = Share()
        val (a, b) = Seen() to Seen()
        pair(a, share)
        pair(b, share, to = pc)
        settle()
        tell("text from the mac")
        assertEquals("CLIP text 12 from the mac", pc.expect("CLIP"))
        assertEquals("from the mac", a.text())
        pc.tell("text from the pc")
        assertEquals("CLIP text 11 from the pc", mac.expect("CLIP"))
        assertEquals(2, share.publish(text("from the phone")))
        assertEquals("CLIP text 14 from the phone", mac.expect("CLIP"))
        assertEquals("CLIP text 14 from the phone", pc.expect("CLIP"))
        assertEquals("nothing comes round again", emptyList<String>(), mac.all("CLIP", 800) + pc.all("CLIP", 0))
        assertTrue(a.clips.isEmpty())
        assertEquals("from the pc", b.text())
        assertTrue(b.clips.isEmpty())
    }

    @Test fun nothingRepeatsInATriangle() {
        val pc = second()
        val share = Share()
        val (a, b) = Seen() to Seen()
        pair(a, share)
        pair(b, share, to = pc)
        assumeTrue("computers from 1.3", listOf(mac, pc).all { c -> dial(phone, "file", "up", mac = c.link.mac).run { close(); v >= 2 } })
        pc.tell("pair")
        pc.expect("QR ")
        tell("dial 127.0.0.1 ${pc.link.mac.port}")
        assertEquals(expect("DIGITS"), pc.expect("DIGITS"))
        tell("yes")
        pc.tell("yes")
        Thread.sleep(2_000)
        repeat(5) { n ->
            tell("text mac $n")
            assertEquals("CLIP text 5 mac $n", pc.expect("CLIP"))
            assertEquals("mac $n", a.clips.poll(5, TimeUnit.SECONDS)?.let { String(it.data) } ?: b.text())
            Thread.sleep(300)
            assertEquals(2, share.publish(text("phone $n")))
            assertEquals("CLIP text 7 phone $n", expect("CLIP"))
            assertEquals("CLIP text 7 phone $n", pc.expect("CLIP"))
            Thread.sleep(300)
        }
        assertEquals(emptyList<String>(), mac.all("CLIP", 1_000) + pc.all("CLIP", 0))
        assertTrue(a.clips.isEmpty() && b.clips.isEmpty())
    }

    @Test fun catchesUpOnceWhenBack() {
        val pc = second()
        val share = Share()
        val away = share.Peer()
        pair(share = share)
        pair(share = share, peer = away, to = pc).close()
        Thread.sleep(300)
        assertEquals(1, share.publish(text("while away")))
        val again = pair(share = share, peer = away, to = pc, secret = null)
        assertEquals("CLIP text 10 while away", pc.expect("CLIP"))
        again.close()
        Thread.sleep(300)
        pair(share = share, peer = away, to = pc, secret = null)
        assertEquals("only once", emptyList<String>(), pc.all("CLIP", 800))
    }

    @Test fun oneFileToTwoComputersAtOnce() {
        val pc = second()
        val data = Random(6).nextBytes(30_000_000)
        val file = File(dir, "shared.bin").apply { writeBytes(data) }
        pair()
        pair(to = pc)
        val open = RandomAccessFile(file, "r")
        val released = AtomicInteger()
        val both = Source("shared.bin", "application/octet-stream", data.size.toLong(), release = { released.incrementAndGet(); open.close() }) { FileReader(open.channel) }.copies(2)
        assertNotEquals(both[0].id, both[1].id)
        listOf(both[0] to mac, both[1] to pc).map { (src, to) ->
            CompletableFuture.runAsync {
                val c = dial(phone, "file", "up", mac = to.link.mac)
                Transfer.send(src, c, quiet)
                c.send(header("bye"))
                src.release()
                src.release()
            }
        }.forEach { it.get(30, TimeUnit.SECONDS) }
        for (home in listOf(dir, pc.home)) assertEquals(sha(data), sha(File(home, "down/shared.bin").readBytes()))
        assertEquals(1, released.get())
    }
}
