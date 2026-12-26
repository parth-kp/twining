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
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import kotlin.concurrent.thread
import kotlin.random.Random

/** Runs the phone side against the real Mac hub (TwiningPeer). */
class InteropTest {
    private val peerPath = System.getProperty("twining.peer").orEmpty()
    private val dir = Files.createTempDirectory("twining").toFile()
    private val lines = LinkedBlockingQueue<String>()
    private lateinit var mac: Process
    private lateinit var link: PairLink
    private val phone by lazy { keys("phone") }

    @Before fun start() {
        assumeTrue("set -PtwiningPeer to run", peerPath.isNotEmpty())
        mac = ProcessBuilder(peerPath, File(dir, "state").path, File(dir, "down").path).redirectErrorStream(true).start()
        thread(isDaemon = true) { mac.inputStream.bufferedReader().forEachLine(lines::put) }
        link = PairLink.parse(expect("QR ").removePrefix("QR "))!!
    }

    @After fun stop() {
        if (::mac.isInitialized) mac.destroy()
        dir.deleteRecursively()
    }

    private fun expect(prefix: String): String {
        val seen = mutableListOf<String>()
        while (true) {
            val l = lines.poll(8, TimeUnit.SECONDS) ?: throw AssertionError("no '$prefix', saw $seen")
            if (l.startsWith(prefix)) return l
            seen += l
        }
    }

    private fun tell(s: String) = mac.outputStream.run { write("$s\n".toByteArray()); flush() }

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
        Dialer(keys, "Test Phone").open(mac, "127.0.0.1", mac.port, channel, dir, secret).first

    private class Seen : ClipChannel.Events {
        val clips = LinkedBlockingQueue<Clip>()
        val pauses = LinkedBlockingQueue<Boolean>()
        val files = LinkedBlockingQueue<Unit>()
        override fun clip(clip: Clip) = clips.put(clip)
        override fun paused(on: Boolean) = pauses.put(on)
        override fun filesWaiting() = files.put(Unit)
        override fun unpaired() {}
    }

    private fun pair(seen: Seen = Seen()): ClipChannel {
        val ch = ClipChannel(dial(phone, "clip", secret = link.secret), seen)
        thread(isDaemon = true) { runCatching { ch.run() } }
        assertEquals(false, seen.pauses.poll(5, TimeUnit.SECONDS))
        return ch
    }

    private fun source(data: ByteArray, name: String = "a.bin", open: () -> InputStream = { ByteArrayInputStream(data) }) =
        Source(name, "application/octet-stream", data.size.toLong(), open = open)

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).hex()
    private val quiet: Progress = { _, _, _, _ -> }

    @Test fun clipsBothWays() {
        val seen = Seen()
        val ch = pair(seen)
        assertTrue(ch.send(Clip("text", "text/plain", "Text", "héllo 👋\nline two".toByteArray())))
        expect("CLIP text")
        tell("text from the mac")
        assertEquals("from the mac", String(seen.clips.poll(5, TimeUnit.SECONDS)!!.data))
        expect("SENT true")
        val img = Random(1).nextBytes(12_000_000)
        assertTrue(ch.send(Clip("image", "image/png", "x.png", img)))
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
        assertTrue(File(dir, "state/partial").listFiles().orEmpty().isEmpty())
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
        val ch = pair(seen)
        tell("pause")
        assertEquals(true, seen.pauses.poll(5, TimeUnit.SECONDS))
        tell("text secret")
        expect("SENT false")
        assertNull(seen.clips.poll(300, TimeUnit.MILLISECONDS))
        ch.pause(false)
        expect("STATE connected paused=false")
        tell("unpair")
        expect("STATE unpaired")
        Thread.sleep(200)
        assertThrows(IOException::class.java) { dial(phone, "clip") }
    }
}
