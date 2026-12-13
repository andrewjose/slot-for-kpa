package fyi.slot.konkr.saves.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assert.assertFalse

class CloudPresetTest {
    @Test fun parsesAGoodPreset() {
        val p = CloudPreset.parse("""{"url":" https://pc.example.ts.net/ ","user":" andrew ","deviceName":" Thor "}""")
        assertNotNull(p)
        assertEquals("https://pc.example.ts.net", p!!.url)
        assertEquals("andrew", p.user)
        assertEquals("Thor", p.deviceName)
    }

    @Test fun deviceNameIsOptional() {
        assertEquals("", CloudPreset.parse("""{"url":"https://h.ts.net","user":"u"}""")!!.deviceName)
    }

    @Test fun loopbackHttpIsAllowedOtherHttpIsNot() {
        assertNotNull(CloudPreset.parse("""{"url":"http://127.0.0.1:8080","user":"u"}"""))
        assertNull(CloudPreset.parse("""{"url":"http://pc.ts.net","user":"u"}"""))
    }

    @Test fun rejectsUnusableInput() {
        assertNull(CloudPreset.parse(null))
        assertNull(CloudPreset.parse(""))
        assertNull(CloudPreset.parse("not json"))
        assertNull(CloudPreset.parse("""{"url":"https://h.ts.net"}"""))
        assertNull(CloudPreset.parse("""{"user":"u"}"""))
        assertNull(CloudPreset.parse("""{"url":"ftp://h","user":"u"}"""))
        assertNull(CloudPreset.parse("""{"url":"https://u:pw@h.ts.net","user":"u"}"""))
        assertNull(CloudPreset.parse("""{"url":"h.ts.net","user":"u"}"""))
    }

    @Test fun aPasswordInTheFileIsRead() {
        val p = CloudPreset.parse("""{"url":"https://h.ts.net","user":"u","password":"secret"}""")!!
        assertEquals(CloudPreset("https://h.ts.net", "u", "", "secret"), p)
        assertEquals("", CloudPreset.parse("""{"url":"https://h.ts.net","user":"u"}""")!!.password)
    }

    @Test fun toStringHidesThePassword() {
        assertFalse(CloudPreset("https://h.ts.net", "u", "", "secret").toString().contains("secret"))
    }
}
