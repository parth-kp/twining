package app.twining.core

import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun parsesPairLink() {
        val f = "a".repeat(64)
        val p = PairLink.parse("twining://pair?v=1&h=10.0.0.2,192.168.1.4&p=47811&f=$f&s=s-_&n=Mac%20%26%20Co%2B")!!
        assertEquals("Mac & Co+", p.mac.name)
        assertEquals(listOf("10.0.0.2", "192.168.1.4"), p.mac.hosts)
        assertEquals("s-_", p.secret)
    }

    @Test fun rejectsOtherCodes() {
        for (s in listOf("", "https://example.com", "twining://pair", "twining://pair?v=1&h=a&p=99999&f=${"a".repeat(64)}&s=x", "twining://pair?v=1&h=a&p=1&f=zz&s=x", "twining://pair?v=2&h=a&p=1&f=${"a".repeat(64)}&s=x"))
            assertNull(s, PairLink.parse(s))
    }

    @Test fun safeNames() {
        assertEquals("passwd", SafeName.clean("../../etc/passwd"))
        assertEquals("c.txt", SafeName.clean("a\\b\\c.txt"))
        assertEquals("file", SafeName.clean(".."))
        assertEquals("a_b.txt", SafeName.clean("a:b.txt"))
        assertTrue(SafeName.clean("é".repeat(400) + ".pdf").let { it.endsWith(".pdf") && it.toByteArray().size <= 200 })
    }

    @Test fun computersSurviveStorage() {
        val macs = listOf(
            Mac("Mac \"Pro\"", "a".repeat(64), listOf("10.0.0.2", "10.0.0.3"), 47811),
            Mac("PC", "b".repeat(64), emptyList(), 5, "game", 2, "Gaming", "bolt"),
        )
        assertEquals(macs, Mac.listOf(org.json.JSONArray(macs.map { it.toJson() }).toString()))
    }

    @Test fun shortNames() {
        assertEquals("Pixel 9", shortName("  Pixel 9 "))
        val s = shortName("👋".repeat(40))
        assertEquals(15, s.codePointCount(0, s.length))
        assertEquals("👋".repeat(15), s)
    }
}
