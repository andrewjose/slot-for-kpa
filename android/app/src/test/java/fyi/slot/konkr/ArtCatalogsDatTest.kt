package fyi.slot.konkr

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File

/** The one DAT cache both cart passes read, with a fake download. */
class ArtCatalogsDatTest {
    private lateinit var dir: File
    private var now = 1_000L
    private var downloads = 0
    private val body = "clrmamepro (".toByteArray()

    @Before fun setUp() {
        dir = java.nio.file.Files.createTempDirectory("dats").toFile()
        LabelNet.take()
    }

    @After fun tearDown() {
        LabelNet.take()
        dir.deleteRecursively()
    }

    private fun ask(name: String, answer: () -> ByteArray?): ByteArray? =
        ArtCatalogs.fetched(dir, name, { true }, { now }, { file, bytes -> file.writeBytes(bytes) }) {
            downloads++
            answer()
        }

    @Test fun twoCallersDownloadOnce() {
        assertArrayEquals(body, ask("one.dat") { body })
        assertArrayEquals(body, ask("one.dat") { body })
        assertEquals(1, downloads)
    }

    @Test fun a503IsAskedAgainOnlyAfterTheWaitWhoeverAsks() {
        val unavailable = { LabelNet.failed(0L); null }
        assertNull(ask("busy.dat", unavailable))
        assertNull(ask("busy.dat", unavailable))
        assertEquals(1, downloads)
        // The second caller hears of the outage too.
        assertEquals(true, LabelNet.take() != null)
        now += LabelNet.delayMs(1)
        assertArrayEquals(body, ask("busy.dat") { body })
        assertEquals(2, downloads)
    }

    @Test fun aStaleCopyAnswersOffline() {
        File(dir, "old.dat").apply {
            writeBytes(body)
            setLastModified(System.currentTimeMillis() - 30L * 24 * 60 * 60 * 1000)
        }
        assertArrayEquals(body, ask("old.dat") { LabelNet.failed(0L); null })
        assertNull("the stored copy answered", LabelNet.take())
    }
}
