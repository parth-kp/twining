package app.twining.core

import org.json.JSONArray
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

/** [at] is when the header arrived, which can be long before the body has. */
class Frame(val header: JSONObject, val body: ByteArray, val at: Long = 0) {
    val type: String get() = header.optString("t")
    val id: String get() = header.optString("id")
}

fun header(type: String, vararg fields: Pair<String, Any?>) =
    JSONObject().put("t", type).also { h -> fields.forEach { (k, v) -> h.put(k, v) } }

internal fun JSONObject.text(key: String) = optString(key).ifEmpty { null }

fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal const val MAX_HEADER = 65_536

internal fun bodyLimit(type: String) = when (type) {
    "clip" -> 64 shl 20
    "chunk" -> 1 shl 20
    else -> 0
}

/** [v] is the protocol version the other side speaks. */
class FrameConn(private val socket: SSLSocket, val clock: () -> Long = System::currentTimeMillis) {
    var v = 1
        internal set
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
        val at = clock()
        val size = header.optLong("size", 0)
        if (size !in 0..bodyLimit(header.optString("t")).toLong()) throw IOException("bad frame")
        return Frame(header, ByteArray(size.toInt()).also(input::readFully), at)
    }

    val closed get() = socket.isClosed
    fun close() = runCatching { socket.close() }.let { }
}

/**
 * A paired device. [label] and [ownIcon] replace its name and icon on this device only.
 * [dials] is false for a phone that scanned our code: it connects to us, so we keep no address for it.
 */
data class Mac(
    val name: String, val fingerprint: String, val hosts: List<String>, val port: Int,
    val icon: String? = null, val v: Int = 1, val label: String? = null, val ownIcon: String? = null, val dials: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("finger", fingerprint).put("hosts", JSONArray(hosts)).put("port", port)
        .put("icon", icon).put("v", v).put("label", label).put("ownIcon", ownIcon).put("dials", dials)

    companion object {
        fun listOf(json: String): List<Mac> = JSONArray(json).let { a -> (0 until a.length()).map { from(a.getJSONObject(it)) } }

        private fun from(j: JSONObject) = Mac(
            j.getString("name"), j.getString("finger"), j.getJSONArray("hosts").let { h -> (0 until h.length()).map(h::getString) }, j.getInt("port"),
            j.text("icon"), j.optInt("v", 1), j.text("label"), j.text("ownIcon"), j.optBoolean("dials", true),
        )
    }
}

/** What this device calls itself. */
data class Me(val name: String, val icon: String)

/** At most 63 bytes, the most a name on the network can have. */
fun shortName(s: String): String {
    var n = s.trim()
    while (n.toByteArray().size > 63) n = n.substring(0, n.offsetByCodePoints(n.length, -1))
    return n.trim()
}

class Opened(val conn: FrameConn, val name: String, val icon: String?)

class Dialer(private val keys: Array<KeyManager>, private val clock: () -> Long = System::currentTimeMillis, private val me: () -> Me) {
    fun open(mac: Mac, host: String, port: Int, channel: String, dir: String? = null, secret: String? = null): Opened {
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
            val conn = FrameConn(tls, clock)
            val (name, icon) = me()
            conn.send(header("hello", "v" to 2, "ch" to channel, "name" to name, "icon" to icon, "dir" to dir, "secret" to secret))
            val reply = conn.next()
            if (reply.type == "denied") throw DeniedException()
            if (reply.type != "welcome") throw IOException("expected welcome")
            raw.soTimeout = 0
            conn.v = reply.header.optInt("v", 1)
            return Opened(conn, shortName(reply.header.optString("name")).ifEmpty { mac.name }, reply.header.text("icon"))
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
    }

    private class Pin(private val expected: String) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val got = fingerprint(chain[0])
            if (!MessageDigest.isEqual(got.toByteArray(), expected.toByteArray())) throw CertificateException("unexpected certificate")
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    }
}
