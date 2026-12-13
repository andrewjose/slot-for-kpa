package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** A device's manual slot files (".state", ".state1" .. ".state9") with the install rule of the glue. */
internal class FakeManual : LocalManualStates {
    val slots = HashMap<String, ByteArray>()
    val mtimes = HashMap<String, Long>()
    val thumbs = HashMap<String, ByteArray>()

    /** slot -> the sha it was linked at (an unlinked slot is never replaced). */
    val linked = HashMap<String, String>()
    var failInstall = false
    var installs = 0

    fun put(suffix: String, bytes: ByteArray, mtime: Long, link: Boolean = true, thumb: ByteArray? = null) {
        slots[suffix] = bytes
        mtimes[suffix] = mtime
        if (link) linked[suffix] = sha256Hex(bytes)
        if (thumb != null) thumbs[suffix] = thumb
    }

    override fun list(game: LibraryGame) = ManualSlotPick.SUFFIXES.mapNotNull { s ->
        slots[s]?.let { LocalSlot(s, it.size.toLong(), mtimes[s] ?: 0L) }
    }

    override fun copyTo(game: LibraryGame, suffix: String, dest: File): Boolean {
        val b = slots[suffix] ?: return false
        dest.writeBytes(b)
        return true
    }

    override fun thumbTo(game: LibraryGame, suffix: String, dest: File): Boolean {
        val b = thumbs[suffix] ?: return false
        dest.writeBytes(b)
        return true
    }

    override fun install(game: LibraryGame, src: File, thumb: File?, sha: String, known: Set<String>): String? {
        if (failInstall) throw IOException("disk full")
        val present = slots.keys.toSet()
        val suffix = ManualSlotPick.pick(
            present,
            linked.mapValues { "00-${it.key}" }.filterKeys { it in present },
            { s -> linked[s] == sha256Hex(slots.getValue(s)) },
            { s -> sha256Hex(slots.getValue(s)) in known },
        ) ?: return null
        slots[suffix] = src.readBytes()
        mtimes[suffix] = 777L
        thumbs.remove(suffix)
        if (thumb != null) thumbs[suffix] = thumb.readBytes()
        installs++
        return suffix
    }
}

class CloudManualStatesTest {
    private val game = LibraryGame("content://roms/Zelda.gba", "Zelda.gba", "gba", "GBA", "mGBA", "Zelda")
    private val library = LibraryIndex(listOf(game))
    private val core = "mGBA"

    private class Rig(val dav: StateFakeDav, val manual: FakeManual, val states: CloudStates, val index: StateIndex)

    private var playing = false
    private var manualMode = false
    private var now = 50_000L

    private fun rig(dav: StateFakeDav = StateFakeDav(), device: String = "A"): Rig {
        val dir = Files.createTempDirectory("mdev").toFile()
        val local = FakeLocal(dir)
        val manual = FakeManual()
        val index = StateIndex(File(dir, "states.tsv"), "acct")
        val states = CloudStates(dav, index, local, LocalIo.DIRECT, File(dir, "work"), { device }, "3.0.19",
            isPlaying = { playing }, enabled = { true }, manualMode = { manualMode }, savesFirstSync = { false },
            clock = { now }, isPaused = { _, _ -> false }, clockSkewed = { false }, manualLocal = manual)
        return Rig(dav, manual, states, index)
    }

    private fun bytes(tag: String) = ("state-$tag-").repeat(40).toByteArray()
    private fun obj(sha: String) = ManualLayout.path(core, "Zelda", sha)
    private fun item(tag: String, made: Long) = bytes(tag).let { ManualItem(sha256Hex(it), it.size.toLong(), made) }

    // -- pure rules ---------------------------------------------------------------------------------

    @Test
    fun layoutNames() {
        val sha = "ab".repeat(32)
        assertEquals("Zelda.m-" + "ab".repeat(12) + ".state", ManualLayout.objectName("Zelda", sha))
        val n = ManualLayout.objectName("Zelda", sha)
        assertEquals("ab".repeat(12), ManualLayout.shaPrefixOf("Zelda", n))
        assertTrue(ManualLayout.belongsTo("Zelda", n))
        assertTrue(ManualLayout.belongsTo("Zelda", "$n.meta"))
        assertTrue(ManualLayout.belongsTo("Zelda", "$n.png"))
        assertTrue(ManualLayout.belongsTo("Zelda", "Zelda.state.auto"))
        assertTrue(ManualLayout.belongsTo("Zelda", "Zelda.state.auto.meta"))
        // another game whose name starts with this one's
        assertFalse(ManualLayout.belongsTo("Zel", n))
        assertFalse(ManualLayout.belongsTo("Zelda", "Zelda II.state.auto"))
        assertNull(ManualLayout.shaPrefixOf("Zelda", "Zelda.m-" + "zz".repeat(12) + ".state"))
    }

    @Test
    fun planKeepsNewestTenOfTheUnion() {
        val local = (1..8).map { item("l$it", 100L + it) }
        val remote = (1..8).map { item("r$it", 200L + it) }
        val p = ManualDecide.plan(local, remote, emptySet(), 0)
        // union of 16, newest 10: all 8 remote (200s) + the 2 newest local (108, 107)
        assertEquals(setOf(item("l8", 108).sha, item("l7", 107).sha), p.push.map { it.sha }.toSet())
        assertEquals(8, p.pull.size)
        assertTrue(p.overCap.isEmpty())
    }

    @Test
    fun knownContentIsNeverPulledAgain() {
        val r = item("gone", 100)
        val p = ManualDecide.plan(emptyList(), listOf(r), setOf(r.sha), 0)
        assertTrue(p.pull.isEmpty())
        assertEquals(1, p.forgotten)
        assertEquals(1, ManualDecide.plan(emptyList(), listOf(r), emptySet(), 0).pull.size)
    }

    @Test
    fun capStopsUploadsNotPulls() {
        val l = item("big", 100).copy(size = 40L shl 20)
        val p = ManualDecide.plan(listOf(l), emptyList(), emptySet(), serverBytes = 30L shl 20)
        assertEquals(1, p.overCap.size)
        assertTrue(p.push.isEmpty())
        val ok = ManualDecide.plan(listOf(l), emptyList(), emptySet(), serverBytes = 1L shl 20)
        assertEquals(1, ok.push.size)
    }

    @Test
    fun slotPickRules() {
        val all = ManualSlotPick.SUFFIXES.toSet()
        // a free slot first
        assertEquals(".state3", ManualSlotPick.pick(all - ".state3", emptyMap(), { true }, { true }))
        // all full: the oldest linked slot that is unchanged and known
        val link = mapOf(".state" to "2024-02", ".state1" to "2024-01", ".state2" to "2024-03")
        assertEquals(".state1", ManualSlotPick.pick(all, link, { true }, { true }))
        assertEquals(".state", ManualSlotPick.pick(all, link, { it != ".state1" }, { true }))
        assertNull(ManualSlotPick.pick(all, link, { true }, { false }))
        assertNull(ManualSlotPick.pick(all, emptyMap(), { true }, { true })) // nothing linked: nothing replaceable
    }

    @Test
    fun indexRoundTripsKnown() {
        val dir = Files.createTempDirectory("idx").toFile()
        val f = File(dir, "i.tsv")
        val a = StateIndex(f, "acct")
        a.addKnownManual(core, "Zelda", "aa", 5)
        a.addKnownManual(core, "Zelda", "bb", 6)
        val b = StateIndex(f, "acct")
        assertEquals(setOf("aa", "bb"), b.knownManual(core, "Zelda"))
        assertTrue(b.knownManual(core, "Other").isEmpty())
    }

    // -- flows ------------------------------------------------------------------------------------

    @Test
    fun pushesNewManualStatesCreateOnlyWithSidecarAndPicture() {
        val r = rig()
        r.manual.put(".state", bytes("a"), 1_000, thumb = "png".toByteArray())
        r.manual.put(".state2", bytes("b"), 2_000)
        val rep = r.states.syncAll(library, automatic = false)
        assertEquals(2, rep.manualPushed.size)
        val sha = sha256Hex(bytes("a"))
        assertTrue(r.dav.files.containsKey(obj(sha)))
        assertTrue(r.dav.files.containsKey(obj(sha) + ".meta"))
        assertTrue(r.dav.files.containsKey(obj(sha) + ".png"))
        assertTrue(r.dav.files.containsKey(obj(sha256Hex(bytes("b")))))
        assertFalse(r.dav.files.containsKey(obj(sha256Hex(bytes("b"))) + ".png"))
        assertTrue(r.dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
        assertTrue(r.dav.requests.filter { it.startsWith("PUT") }.all { it.contains("CreateOnly") })
        val meta = StateMeta.parse(r.dav.files[obj(sha) + ".meta"]!!.bytes)!!
        assertEquals(sha, meta.sha256)
        assertEquals(1_000L, meta.madeMs)
        // a second sync changes nothing
        val before = r.dav.requests.count { it.startsWith("PUT") }
        val again = r.states.syncAll(library, automatic = false)
        assertTrue(again.manualPushed.isEmpty())
        assertEquals(before, r.dav.requests.count { it.startsWith("PUT") })
    }

    @Test
    fun secondDevicePullsIntoAFreeSlotWithPicture() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state1", bytes("x"), 1_000, thumb = "pic".toByteArray())
        a.states.syncAll(library, automatic = false)
        val b = rig(dav, "B")
        b.manual.put(".state", bytes("own"), 900) // B already has its own, linked, in slot 0
        val rep = b.states.syncAll(library, automatic = false)
        assertEquals(1, rep.manualPulled.size)
        assertEquals(1, rep.manualPushed.size) // its own goes up too
        assertTrue(bytes("x").contentEquals(b.manual.slots[".state1"]))
        assertTrue("pic".toByteArray().contentEquals(b.manual.thumbs[".state1"]))
        assertTrue(b.manual.slots[".state"]!!.contentEquals(bytes("own"))) // never touched
        // A now pulls B's, and not its own again
        val again = a.states.syncAll(library, automatic = false)
        assertEquals(1, again.manualPulled.size)
    }

    @Test
    fun deletingLocallyDoesNotBringItBack() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("k"), 1_000)
        a.states.syncAll(library, automatic = false)
        a.manual.slots.clear()
        val rep = a.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(a.manual.slots.isEmpty())
        assertTrue(dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") })
    }

    @Test
    fun noFreeSlotIsReportedAndNothingOverwritten() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("only"), 5_000)
        a.states.syncAll(library, automatic = false)
        val b = rig(dav, "B")
        for ((i, s) in ManualSlotPick.SUFFIXES.withIndex()) b.manual.put(s, bytes("b$i"), 100L + i, link = false) // not imported yet
        val before = b.manual.slots.toMap()
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(rep.skipped.any { it.contains("no free slot") })
        assertEquals(before.keys, b.manual.slots.keys)
        for ((k, v) in before) assertTrue(v.contentEquals(b.manual.slots[k]))
    }

    @Test
    fun installFailureIsAnErrorNotACrash() {
        val dav = StateFakeDav()
        rig(dav, "A").also { it.manual.put(".state", bytes("z"), 1_000); it.states.syncAll(library, automatic = false) }
        val b = rig(dav, "B")
        b.manual.failInstall = true
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(rep.errors.isNotEmpty())
    }

    @Test
    fun tamperedObjectIsNotInstalled() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("t"), 1_000)
        a.states.syncAll(library, automatic = false)
        val sha = sha256Hex(bytes("t"))
        val node = dav.files[obj(sha)]!!
        dav.files[obj(sha)] = StateFakeDav.Node(bytes("evil"), node.etag, node.mtime)
        val b = rig(dav, "B")
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(b.manual.slots.isEmpty())
    }

    @Test
    fun objectWithoutSidecarIsIgnored() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("h"), 1_000)
        a.states.syncAll(library, automatic = false)
        dav.files.remove(obj(sha256Hex(bytes("h"))) + ".meta")
        val b = rig(dav, "B")
        assertTrue(b.states.syncAll(library, automatic = false).manualPulled.isEmpty())
    }

    @Test
    fun manualGateAndPlayingStillApply() {
        val r = rig()
        r.manual.put(".state", bytes("g"), 1_000)
        manualMode = true
        try {
            val rep = r.states.syncAll(library, automatic = true)
            assertNotNull(rep.notRun)
            assertTrue(r.dav.files.isEmpty())
            // SYNC NOW (automatic = false) works in manual mode
            assertEquals(1, r.states.syncAll(library, automatic = false).manualPushed.size)
        } finally {
            manualMode = false
        }
        playing = true
        try {
            val rep = rig().states.syncAll(library, automatic = false)
            assertNotNull(rep.notRun)
        } finally {
            playing = false
        }
    }

    @Test
    fun ejectWithoutResumeStateStillUploadsPolaroids() {
        val r = rig()
        r.manual.put(".state3", bytes("e"), 3_000)
        val rep = r.states.pushAfterExit(game, stateWritten = false)
        assertEquals(1, rep.manualPushed.size)
        assertNull(rep.notRun)
        val empty = rig().states.pushAfterExit(game, stateWritten = false)
        assertEquals("no state written at this eject", empty.notRun)
    }

    @Test
    fun overCapIsReportedWithTheServerPath() {
        val dav = StateFakeDav()
        dav.seed("slot-saves/_states/mGBA/Zelda.state.auto", ByteArray(60 shl 20))
        val r = rig(dav)
        r.manual.put(".state", ByteArray(6 shl 20) { 3 }, 1_000)
        val rep = r.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPushed.isEmpty())
        assertTrue(rep.skipped.any { it.contains("_states/mGBA") })
    }
}
