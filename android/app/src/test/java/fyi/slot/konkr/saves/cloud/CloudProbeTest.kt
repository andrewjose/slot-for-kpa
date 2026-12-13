package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.testutil.FakeWebDav
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudProbeTest {
    @Test fun aServerThatHonoursIfNoneMatchIsHonoured() {
        val dav = FakeWebDav()
        assertEquals(PreconditionProbe.HONOURED, CloudProbe.run(dav))
        assertTrue(dav.exists(CloudProbe.PATH))
        // a second probe finds the file already there: both PUTs are refused, still honoured
        assertEquals(PreconditionProbe.HONOURED, CloudProbe.run(dav))
        dav.assertSafe()
    }

    @Test fun aServerThatIgnoresIfNoneMatchIsDetected() {
        val dav = FakeWebDav()
        dav.honourPreconditions = false
        assertEquals(PreconditionProbe.IGNORED, CloudProbe.run(dav))
        dav.assertSafe()
    }

    @Test fun aProbeThatCannotRunIsUnknown() {
        val down = FakeWebDav()
        down.networkDown = true
        assertEquals(PreconditionProbe.UNKNOWN, CloudProbe.run(down))
        val denied = FakeWebDav()
        denied.fail = { method, _ -> if (method == "PUT") DavFailure.Forbidden("no") else null }
        assertEquals(PreconditionProbe.UNKNOWN, CloudProbe.run(denied))
    }

    @Test fun theProbeOnlyWritesOneInformationalFileAndNothingElseIsTouched() {
        val dav = FakeWebDav()
        dav.seed("slot-saves/mGBA/Game.srm", "keep".toByteArray())
        CloudProbe.run(dav)
        assertEquals("keep", dav.text("slot-saves/mGBA/Game.srm"))
        assertEquals(listOf(CloudProbe.PATH), dav.paths("slot-saves/_devices/"))
        assertTrue(dav.methods().none { it == "COPY" || it == "GET" })
    }

    @Test fun parseOnlyKnownNames() {
        assertEquals(PreconditionProbe.IGNORED, PreconditionProbe.parse("IGNORED"))
        assertNull(PreconditionProbe.parse("nonsense"))
        assertNull(PreconditionProbe.parse(null))
    }
}
