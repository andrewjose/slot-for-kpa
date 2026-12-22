package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactTest {
    private val pw = "hunter2-Secret"

    @Test fun passwordInMessage() {
        val out = Redact.apply("login failed for password $pw, retrying", listOf(pw))
        assertFalse(out, out.contains(pw))
        assertTrue(out.contains("login failed for password ***, retrying"))
    }

    @Test fun passwordEveryOccurrence() {
        val out = Redact.apply("$pw and $pw", listOf(pw))
        assertEquals("*** and ***", out)
    }

    @Test fun urlEncodedPassword() {
        val secret = "p@ss word/1"
        val out = Redact.apply("GET /x?pw=p%40ss+word%2F1 and p%40ss%20word%2F1", listOf(secret))
        assertFalse(out, out.contains("p%40ss"))
    }

    @Test fun authorizationBasicHeader() {
        val out = Redact.apply("--> PROPFIND\nAuthorization: Basic dXNlcjpodW50ZXIy\nDepth: 1")
        assertFalse(out, out.contains("dXNlcjpodW50ZXIy"))
        assertTrue(out, out.contains("Authorization: Basic ***"))
        assertTrue(out.contains("Depth: 1"))
    }

    @Test fun authorizationCaseInsensitiveAndBearer() {
        val out = Redact.apply("authorization: bearer abc.def.ghi")
        assertFalse(out, out.contains("abc.def.ghi"))
    }

    @Test fun userinfoUrl() {
        val out = Redact.apply("connecting to https://user:$pw@nas.tail1234.ts.net/slot/_slot.json now")
        assertFalse(out, out.contains(pw))
        assertFalse(out, out.contains("user:"))
        assertTrue(out, out.contains("https://***@nas.tail1234.ts.net/slot/_slot.json now"))
    }

    @Test fun userinfoWithAtInPassword() {
        val out = Redact.apply("http://u:p@ss@host/x")
        assertFalse(out, out.contains("p@ss"))
        assertTrue(out, out.endsWith("@host/x"))
    }

    @Test fun urlWithoutUserinfoUntouched() {
        val text = "GET https://nas.ts.net/slot/mGBA/Game.srm user@example later"
        assertEquals(text, Redact.apply(text))
    }

    @Test fun emptyAndBlankSecretsIgnored() {
        val text = "nothing secret here"
        assertEquals(text, Redact.apply(text, listOf("", "   ", null)))
        assertEquals(text, Redact.apply(text, emptyList()))
    }

    @Test fun emptyTextHandled() {
        assertEquals("", Redact.apply("", listOf(pw)))
        assertEquals("", Redact.apply(null, listOf(pw)))
    }

    @Test fun shortSecretRedactedEverywhereWithoutCrash() {
        assertEquals("a***b ***", Redact.apply("aXb X", listOf("X")))
        assertEquals("***", Redact.apply("1", listOf("1")))
    }

    @Test fun regexMetacharactersInSecret() {
        val out = Redact.apply("pw is a.b*c(d) ok", listOf("a.b*c(d)"))
        assertEquals("pw is *** ok", out)
        assertEquals("axb", Redact.apply("axb", listOf("a.b")))
    }

    @Test fun longestSecretWins() {
        assertEquals("***", Redact.apply("abcdef", listOf("abc", "abcdef")))
    }

    @Test(timeout = 5000) fun largeInputsStayLinear() {
        val n = 100 * 1024
        val inputs = listOf(
            "x://".repeat(n / 4) + "@",
            "a".repeat(n) + "://" + "b".repeat(n),
            "http://" + "u".repeat(n) + "@h/",
            "ab+.-".repeat(n / 5) + "@",
            "://@".repeat(n / 4),
            "a://".repeat(n / 4) + "A".repeat(n),
            "1.".repeat(n / 2), "/a:".repeat(n / 3), "/" + ":".repeat(n), "[" + "a:".repeat(n / 2),
        )
        for (text in inputs) {
            val t0 = System.nanoTime()
            Redact.logLine(text, listOf(pw))
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue("took $ms ms for ${text.take(12)}", ms < 2000)
        }
    }

    @Test fun userinfoNeedsBothMarkers() {
        assertEquals("https://nas/x user", Redact.apply("https://nas/x user"))
        assertEquals("a@b.c", Redact.apply("a@b.c"))
    }

    @Test fun userinfoSchemeMustStartAtBoundary() {
        // the scheme is cut at 32 characters; the userinfo is still masked
        val out = Redact.apply("see https://u:$pw@h/")
        assertEquals("see https://***@h/", out)
    }

    @Test fun throwableChainIsRedacted() {
        val inner = RuntimeException("connect to https://u:$pw@h/ failed")
        val outer = java.io.IOException("outer says $pw", inner)
        val text = Redact.throwable(outer, listOf(pw))
        assertFalse(text, text.contains(pw))
        assertTrue(text, text.startsWith("IOException: outer says ***"))
        assertTrue(text, text.contains(" <- RuntimeException: connect to https://***@h/ failed"))
    }

    /** Review finding 9: what an exception says of the server, in the Debug Log. */
    @Test fun aLogLineNamesNoServerInAnyCaseAndNoAddress() {
        val secrets = listOf(pw, "Pc.Example.Test")
        fun log(text: String) = Redact.logLine(text, secrets)
        assertEquals("failed to connect to ***/*** (port 443) from *** (port 40122)".replace("***/***", "******"),
            log("failed to connect to pc.example.test/100.64.0.7 (port 443) from /10.0.0.2 (port 40122)"))
        assertEquals("Unable to resolve host \"***\"", log("Unable to resolve host \"PC.example.test\""))
        for (ip in listOf("/fd7a:115c:a1e0:0:0:0:0:1", "/fd7a:115c:a1e0::1", "/fe80::1%wlan0", "/::1", "[fd7a::1]:8443", "192.168.1.20:8080"))
            assertEquals(ip, "to *** failed", log("to $ip failed"))
        assertFalse(log("login $pw").contains(pw))
        for (plain in listOf("Slot launch preparation: ROM cache=12ms", "Synced 2026-12-22 12:30:15: 3/4", "slot 3.1.0-test12, core 1.2.3",
            "Backup 20261222-123015 of mGBA/Zelda (v1.1)", "GET /slot-saves/mGBA/Game.srm")) assertEquals(plain, log(plain))
        assertEquals("", Redact.logLine(null))
    }

    @Test fun throwableChainSurvivesCyclesAndNulls() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        val text = Redact.throwable(b)
        assertEquals("RuntimeException: b <- RuntimeException: a", text)
        assertEquals("", Redact.throwable(null))
        assertEquals("IllegalStateException: ", Redact.throwable(IllegalStateException()))
    }
}
