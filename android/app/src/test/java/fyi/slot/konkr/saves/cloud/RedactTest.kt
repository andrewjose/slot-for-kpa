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
        val out = Redact.apply("connecting to https://andrew:$pw@nas.tail1234.ts.net/slot/_slot.json now")
        assertFalse(out, out.contains(pw))
        assertFalse(out, out.contains("andrew:"))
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
}
