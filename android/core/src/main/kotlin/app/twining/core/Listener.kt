package app.twining.core

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

fun fingerprint(c: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(c.encoded).hex()

/** Decides who may connect to this device. [clock] is in milliseconds. */
class Gate(pinned: Collection<String> = emptyList(), private val clock: () -> Long = System::currentTimeMillis) {
    enum class Verdict { KNOWN, PAIRED, DENIED }

    private val pinned = pinned.toMutableSet()
    private var secret: String? = null
    private var end = 0L

    @Synchronized fun open(): String {
        val s = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
        secret = s
        end = clock() + LIFETIME
        return s
    }

    /** False once the code was used, even while it is still on screen. */
    val isOpen @Synchronized get() = secret != null && clock() < end

    @Synchronized fun close() { secret = null }
    @Synchronized fun pin(fingerprint: String) { pinned.add(fingerprint) }
    @Synchronized fun forget(fingerprint: String) { pinned.remove(fingerprint) }

    /** During the TLS handshake, before the other device has shown a secret. */
    @Synchronized fun mayHandshake(fingerprint: String) = fingerprint in pinned || secret != null && clock() < end

    @Synchronized fun admit(fingerprint: String, offered: String?): Verdict {
        val s = secret
        if (s != null && offered != null && clock() < end && MessageDigest.isEqual(s.toByteArray(), offered.toByteArray())) {
            secret = null
            pinned.add(fingerprint)
            return Verdict.PAIRED
        }
        return if (fingerprint in pinned) Verdict.KNOWN else Verdict.DENIED
    }

    companion object { const val LIFETIME = 120_000L }
}

/** Someone who connected to us and may. [paired] is true the one time they used the code. */
class Visitor(val fingerprint: String, val paired: Boolean, val name: String, val icon: String?, val v: Int, val channel: String, val dir: String?, val conn: FrameConn)

/** Lets paired devices connect to this one, the way they do to a computer. */
class Listener(private val keys: Array<KeyManager>, private val gate: Gate, private val clock: () -> Long, private val me: () -> Me, private val events: Events) {
    interface Events {
        /** Called before the visitor is welcomed, because it reconnects at once after pairing. False turns it away. */
        fun meet(v: Visitor): Boolean

        /** Blocks for as long as the channel is in use. */
        fun serve(v: Visitor)

        /** A phone on 1.2 or older tried the code. */
        fun outdated()
    }

    private val waiting = Semaphore(16)
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "twining-limit").apply { isDaemon = true } }
    @Volatile private var socket: ServerSocket? = null

    /** Null while not listening. */
    val port get() = socket?.localPort

    /** Takes another port if [preferred] is in use. */
    @Synchronized fun start(preferred: Int = PORT) {
        if (socket != null) return
        val s = runCatching { bind(preferred) }.getOrElse { bind(0) }
        socket = s
        thread(name = "twining-listen", isDaemon = true) {
            while (!s.isClosed) {
                val c = try { s.accept() } catch (_: IOException) { if (!s.isClosed) Thread.sleep(200); continue }
                if (waiting.tryAcquire()) thread(name = "twining-visitor", isDaemon = true) { visit(c) } else runCatching { c.close() }
            }
        }
    }

    @Synchronized fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun bind(port: Int) = ServerSocket().apply {
        reuseAddress = true
        try { bind(InetSocketAddress(port)) } catch (e: IOException) { close(); throw e }
    }

    private fun visit(raw: Socket) {
        val limit = timer.schedule({ runCatching { raw.close() } }, 15, TimeUnit.SECONDS)
        val v = try {
            greet(raw)
        } catch (_: Exception) {
            null
        } finally {
            limit.cancel(false)
            waiting.release()
        }
        try { if (v != null) events.serve(v) } catch (_: Exception) {} finally { runCatching { raw.close() } }
    }

    private fun greet(raw: Socket): Visitor? {
        raw.tcpNoDelay = true
        raw.keepAlive = true
        // A new context each time, because resuming an earlier session would skip the certificate check.
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(keys, arrayOf(Known()), null)
        val tls = ctx.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        tls.useClientMode = false
        tls.needClientAuth = true
        tls.enabledProtocols = arrayOf("TLSv1.3")
        tls.startHandshake()
        val who = fingerprint(tls.session.peerCertificates[0] as X509Certificate)
        val conn = FrameConn(tls, clock)
        val hello = conn.next()
        if (hello.type != "hello") return null
        val h = hello.header
        val v = h.optInt("v", 1)
        val channel = h.optString("ch")
        val old = v < 2
        if (old) events.outdated()
        // Refused before the code is looked at, so it still works for the next device.
        val verdict = if (old || channel !in listOf("clip", "file")) Gate.Verdict.DENIED else gate.admit(who, h.text("secret"))
        if (verdict == Gate.Verdict.DENIED) {
            conn.send(header("denied"))
            return null
        }
        conn.v = v
        val visitor = Visitor(who, verdict == Gate.Verdict.PAIRED, shortName(h.optString("name")).ifEmpty { "Phone" }, h.text("icon"), v, channel, h.text("dir"), conn)
        if (!events.meet(visitor)) return null
        val (name, icon) = me()
        conn.send(header("welcome", "v" to 2, "name" to name, "icon" to icon))
        return visitor
    }

    private inner class Known : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            if (!gate.mayHandshake(fingerprint(chain[0]))) throw CertificateException("not paired")
        }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }

    companion object { const val PORT = 47811 }
}
