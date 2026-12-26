package app.twining.core

import java.net.URI
import java.net.URLDecoder

class PairLink private constructor(val mac: Mac, val secret: String) {
    companion object {
        fun parse(text: String): PairLink? = runCatching {
            val uri = URI(text)
            if (uri.scheme != "twining" || uri.host != "pair") return null
            val q = uri.rawQuery.split("&").associate {
                it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
            }
            val hosts = q.getValue("h").split(",").filter { it.isNotBlank() }
            val port = q.getValue("p").toInt()
            val finger = q.getValue("f")
            val secret = q.getValue("s")
            if (q["v"] != "1" || port !in 1..65535 || secret.isEmpty() || !finger.matches(Regex("[0-9a-f]{64}"))) return null
            PairLink(Mac(q["n"] ?: "Mac", finger, hosts, port), secret)
        }.getOrNull()
    }
}
