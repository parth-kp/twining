package app.twining.core

import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class DeniedException : IOException("not paired")
class CancelledException : IOException("cancelled")
class DamagedException(message: String) : IOException(message)

class Frame(val header: JSONObject, val body: ByteArray) {
    val type: String get() = header.optString("t")
    val id: String get() = header.optString("id")
}

fun header(type: String, vararg fields: Pair<String, Any?>) =
    JSONObject().put("t", type).also { h -> fields.forEach { (k, v) -> h.put(k, v) } }

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal const val MAX_HEADER = 65_536

internal fun bodyLimit(type: String) = when (type) {
    "clip" -> 64 shl 20
    "chunk" -> 1 shl 20
    else -> 0
}

class FrameConn(private val socket: SSLSocket) {
    private val input = DataInputStream(socket.inputStream.buffered(64 shl 10))
    private val output = socket.outputStream

    fun send(header: JSONObject, body: ByteArray = ByteArray(0)) {
        if (body.isNotEmpty()) header.put("size", body.size)
        val json = header.toString().toByteArray()
        require(json.size <= MAX_HEADER && body.size <= bodyLimit(header.getString("t")))
        val n = json.size
        val head = byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + json
        synchronized(output) {
            output.write(head)
            if (body.isNotEmpty()) output.write(body)
            output.flush()
        }
    }

    fun next(): Frame {
        val n = input.readInt()
        if (n !in 1..MAX_HEADER) throw IOException("bad frame")
        val header = try {
            JSONObject(String(ByteArray(n).also(input::readFully)))
        } catch (e: JSONException) {
            throw IOException("bad frame", e)
        }
        val size = header.optLong("size", 0)
        if (size !in 0..bodyLimit(header.optString("t")).toLong()) throw IOException("bad frame")
        return Frame(header, ByteArray(size.toInt()).also(input::readFully))
    }

    fun close() = runCatching { socket.close() }.let { }
}

/** The Mac this phone is paired with. */
data class Mac(val name: String, val fingerprint: String, val hosts: List<String>, val port: Int)

class Dialer(private val keys: Array<KeyManager>, private val deviceName: String) {
    fun open(mac: Mac, host: String, port: Int, channel: String, dir: String? = null, secret: String? = null): Pair<FrameConn, String> {
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(keys, arrayOf(Pin(mac.fingerprint)), null)
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.connect(InetSocketAddress(host, port), 4_000)
            raw.soTimeout = 10_000
            val tls = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            tls.enabledProtocols = arrayOf("TLSv1.3")
            tls.startHandshake()
            val conn = FrameConn(tls)
            conn.send(header("hello", "v" to 1, "ch" to channel, "name" to deviceName, "dir" to dir, "secret" to secret))
            val reply = conn.next()
            if (reply.type != "welcome") throw DeniedException()
            raw.soTimeout = 0
            return conn to reply.header.optString("name", mac.name)
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private class Pin(private val expected: String) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).hex()
            if (!MessageDigest.isEqual(got.toByteArray(), expected.toByteArray())) throw CertificateException("unexpected Mac certificate")
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
}
