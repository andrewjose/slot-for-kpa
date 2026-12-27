package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.ManualStateLinks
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

/** A device's manual slot files (".state", ".state1" .. ".state9"), changed by the real [SlotMover] as in the glue. */
internal class FakeManual : LocalSlotStates {
    val slots = HashMap<String, ByteArray>()
    val mtimes = HashMap<String, Long>()
    val thumbs = HashMap<String, ByteArray>()

    /** slot -> its Polaroid (a slot without one is never replaced). */
    var links: Map<String, ManualStateLinks.Link> = emptyMap()
    var failInstall = false
    var installs = 0
    var rom: String? = sha256Hex("rom-A".toByteArray())
    var usableCheck: (ByteArray) -> Boolean = { true }
    var place = "folder"
    var unmounted = false
    var slotsCalls = 0

    /** Slots that exist but cannot be read. */
    val unreadable = HashSet<String>()

    /** SAF: a written file gets the time of now, whatever was asked for. */
    var saf = false
    var clock = 777L

    /** The change of a slot file that never comes to its end: the process is gone. A write leaves [tornAt] bytes. */
    var stopAfter = Int.MAX_VALUE
    var tornAt = 0

    /** The change of a slot file during which the card is pulled out: from then on no file is seen and nothing is written. */
    var pullCardAfter = Int.MAX_VALUE

    class Killed : Error()

    val home: File = Files.createTempDirectory("slots").toFile()

    fun put(suffix: String, bytes: ByteArray, mtime: Long, link: Boolean = true, thumb: ByteArray? = null) {
        slots[suffix] = bytes
        mtimes[suffix] = mtime
        if (link) import(suffix)
        if (thumb != null) thumbs[suffix] = thumb
    }

    /** A launch: every slot that is no Polaroid yet becomes one. */
    fun import(vararg only: String = slots.keys.toTypedArray()) {
        links = links.filterKeys { it in slots }
        for (s in only) {
            val sha = sha256Hex(slots.getValue(s))
            if (links[s]?.let { it.hash == sha && it.modified == mtimes[s] } == true) continue
            links = links + (s to ManualStateLinks.Link(sha, ManualStateLinks.stampFor(mtimes[s] ?: 0L, links.values.mapTo(HashSet()) { it.stamp }), mtimes[s] ?: 0L, slots.getValue(s).size.toLong()))
        }
    }

    private val files = object : SlotFiles {
        private fun step() {
            if (stopAfter-- <= 0) throw Killed()
            if (pullCardAfter-- == 0) unmounted = true
        }

        override fun requireFolder() {
            if (unmounted) throw IOException("no card")
        }

        override fun stat(name: String) = if (unmounted) null else if (name.endsWith(".png")) thumbs[name.dropLast(4)]?.let { ManualStateLinks.Seen(1, it.size.toLong()) }
        else slots[name]?.takeIf { it.isNotEmpty() }?.let { ManualStateLinks.Seen(mtimes[name] ?: 0L, it.size.toLong()) }

        override fun copyTo(name: String, dest: File): Boolean {
            if (name in unreadable) throw IOException("unreadable")
            val b = (if (name.endsWith(".png")) thumbs[name.dropLast(4)] else slots[name]) ?: return false
            dest.writeBytes(b)
            return true
        }

        override fun write(name: String, src: File, mtime: Long) {
            if (name.endsWith(".png")) {
                step()
                thumbs[name.dropLast(4)] = src.readBytes()
                return
            }
            if (failInstall) throw IOException("disk full")
            if (unmounted) throw IOException("no card")
            if (stopAfter <= 0 || pullCardAfter == 0) {
                slots[name] = src.readBytes().take(tornAt).toByteArray()
                mtimes[name] = ++clock
            }
            step()
            if (unmounted) throw IOException("no card")
            slots[name] = src.readBytes()
            mtimes[name] = if (mtime > 0 && !saf) mtime else ++clock
        }

        override fun delete(name: String) {
            if (unmounted) return // as in the glue: a file that is not seen needs no removing
            step()
            if (unmounted) return
            if (name.endsWith(".png")) thumbs.remove(name.dropLast(4)) else slots.remove(name)
        }

        override fun links() = this@FakeManual.links

        override fun setLinks(links: Map<String, ManualStateLinks.Link>) {
            step()
            this@FakeManual.links = links
        }
    }

    val mover get() = SlotMover(files, File(home, "change"))

    override fun list(game: LibraryGame) = ManualSlotPick.SUFFIXES.mapNotNull { s ->
        files.stat(s)?.let { LocalSlot(s, it.size, it.modified) }
    }

    override fun slots(game: LibraryGame): SlotsHere {
        slotsCalls++
        if (unmounted) throw IOException("no card")
        mover.recover()
        return SlotsHere(place, list(game).map { s ->
            val l = links[s.suffix]?.takeIf { it.modified == s.mtime && it.size == s.size }
            SlotFile(s.suffix, s.size, s.mtime, l?.hash, l?.let { ManualStateLinks.millisOf(it.stamp) })
        })
    }

    override fun move(game: LibraryGame, m: SlotMove) = mover.move(ManualSlotPick.SUFFIXES[m.from], ManualSlotPick.SUFFIXES[m.to], m.sha, m.other)

    override fun replace(
        game: LibraryGame, suffix: String, src: File, thumb: File?, sha: String, replaces: String?, onServer: (String) -> Boolean, madeMs: Long,
    ): Boolean = mover.replace(suffix, src, thumb, sha, replaces, onServer, madeMs).also { if (it) installs++ }

    override fun copyTo(game: LibraryGame, suffix: String, dest: File) = files.copyTo(suffix, dest)

    override fun thumbTo(game: LibraryGame, suffix: String, dest: File) = files.copyTo("$suffix.png", dest)

    override fun romIdentity(game: LibraryGame): String? = rom

    override fun isUsable(src: File): Boolean = usableCheck(src.readBytes())

    override fun install(game: LibraryGame, src: File, thumb: File?, sha: String, onServer: (String) -> Boolean, madeMs: Long): String? {
        val present = list(game).mapTo(HashSet()) { it.suffix }
        fun at(s: String) = sha256Hex(slots.getValue(s))
        val suffix = ManualSlotPick.pick(present, links.filterKeys { it in present }.mapValues { it.value.stamp }, { links[it]?.hash == at(it) }, { onServer(at(it)) }) ?: return null
        return suffix.takeIf { replace(game, suffix, src, thumb, sha, if (suffix in present) at(suffix) else null, onServer, madeMs) }
    }
}

class CloudManualStatesTest {
    private val game = LibraryGame("content://roms/Zelda.gba", "Zelda.gba", "gba", "GBA", "mGBA", "Zelda")
    private val library = LibraryIndex(listOf(game))
    private val core = "mGBA"

    private class Rig(val dav: StateFakeDav, val manual: FakeManual, val states: CloudStates, val index: StateIndex, val local: FakeLocal)

    private var playing = false

    /** A launch that begins to wait exactly when an upload asks for the save. */
    private var launchAtSaveRead = false

    private fun askedByAnUpload(): Boolean = Thread.currentThread().stackTrace.let { s ->
        s.any { it.methodName == "io" } && s.any { it.methodName == "push" && it.className.endsWith("ManualStateSync") }
    }
    private var manualMode = false
    private var now = 50_000L
    private var skewMs: Long? = null
    private var skewed = false

    private fun rig(dav: StateFakeDav = StateFakeDav(), device: String = "A"): Rig {
        val dir = Files.createTempDirectory("mdev").toFile()
        val local = FakeLocal(dir)
        val manual = FakeManual()
        val index = StateIndex(File(dir, "states.tsv"), "acct")
        val states = CloudStates(dav, index, local, LocalIo.DIRECT, File(dir, "work"), { device }, "3.0.19",
            isPlaying = { playing || (launchAtSaveRead && askedByAnUpload()) }, enabled = { true }, manualMode = { manualMode }, savesFirstSync = { false },
            clock = { now }, isPaused = { _, _ -> false }, clockSkewed = { skewed }, clockSkewMs = { skewMs }, manualLocal = manual)
        return Rig(dav, manual, states, index, local)
    }

    private fun bytes(tag: String) = ("state-$tag-").repeat(40).toByteArray()
    private fun obj(sha: String) = ManualLayout.path(core, "Zelda", sha)
    private fun item(tag: String, made: Long) = bytes(tag).let { ManualItem(sha256Hex(it), it.size.toLong(), made) }

    // -- the save is read only for an upload (test25) -------------------------------------------------

    @Test
    fun aGameWithoutSlotStatesNeverHasItsSaveRead() {
        val r = rig()
        r.states.syncAll(library, automatic = true)
        assertEquals(0, r.local.saveShaCalls)
    }

    @Test
    fun theSidecarOfAnUploadCarriesTheSave() {
        val r = rig()
        r.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        r.manual.put(".state", bytes("one"), 1_000)
        r.states.syncAll(library, automatic = true)
        val meta = StateMeta.parse(r.dav.files[obj(sha256Hex(bytes("one"))) + StateLayout.META_SUFFIX]!!.bytes)!!
        assertEquals(StatePairing.saveSha(core) { if (it == "srm") "SAVE".toByteArray() else null }, meta.save)
        assertEquals(1, r.local.saveShaCalls)
    }

    @Test
    fun aLaunchWaitingWhenTheSaveIsAskedForSendsNothing() {
        val r = rig()
        r.local.saves["$core/Zelda"] = "SAVE".toByteArray()
        r.manual.put(".state", bytes("one"), 1_000)
        launchAtSaveRead = true
        val report = r.states.syncAll(library, automatic = true)
        assertTrue(report.gameStarted)
        assertTrue(r.dav.requests.none { it.startsWith("PUT") })
        assertEquals(0, r.local.saveShaCalls)
        launchAtSaveRead = false
        r.states.syncAll(library, automatic = true)
        val meta = StateMeta.parse(r.dav.files[obj(sha256Hex(bytes("one"))) + StateLayout.META_SUFFIX]!!.bytes)!!
        assertEquals(StatePairing.saveSha(core) { if (it == "srm") "SAVE".toByteArray() else null }, meta.save)
    }

    // -- review of work package 11 ------------------------------------------------------------------

    @Test
    fun aWrongRememberedSlotHashDoesNotKeepAStateHere() {
        val r = rig()
        r.manual.put(".state", bytes("new"), 1_000)
        r.index.setSlotHash(core, "Zelda", ".state", StateIndex.SlotHash(bytes("new").size.toLong(), 1_000, sha256Hex(bytes("old"))))
        r.index.noteEject(core, "Zelda", false, null, null)
        r.states.syncAll(library, automatic = true)
        assertTrue(r.index.isManualUnsent(core, "Zelda")) // still owed
        r.states.syncChanged(library, emptySet())
        assertTrue(r.dav.text(obj(sha256Hex(bytes("new")))) == String(bytes("new")))
        assertFalse(r.index.isManualUnsent(core, "Zelda"))
    }

    /** Review M6: all ten slots were on the server once; the player then removed the old ones there to make room. */
    @Test
    fun aSlotWhoseServerCopyIsGoneIsNeverEvicted() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        // Big enough that the game's share of the server is full with them: they can't simply go up again.
        val big = (ManualLimits.MAX_GAME_TOTAL_BYTES / 10 - ManualLimits.OVERHEAD_BYTES).toInt()
        fun big(i: Int) = ByteArray(big) { i.toByte() }
        for (i in 0..9) a.manual.put(ManualSlotPick.SUFFIXES[i], big(i), 1_000L + i)
        assertEquals(10, a.states.syncAll(library, automatic = true).manualPushed.size)
        val oldest = sha256Hex(big(0))
        dav.files.keys.filter { oldest.take(24) in it }.forEach { dav.files.remove(it) }
        // Another device used the room.
        val b = rig(dav, "B")
        for (i in 1..9) b.index.addKnownManual(core, "Zelda", sha256Hex(big(i)), 1L)
        b.manual.put(".state", big(99), 9_000)
        assertEquals(1, b.states.syncAll(library, automatic = true).manualPushed.size)
        val r = a.states.syncAll(library, automatic = true)
        assertTrue(a.manual.slots.values.any { sha256Hex(it) == oldest }) // the only copy there is
        assertEquals(10, a.manual.slots.size)
        assertTrue(r.manualPulled.isEmpty())
        // By hand (Cloud Copies) neither: the next oldest one goes, which is on the server.
        val copy = (a.states.listStateCopies(game) as DavOk).value.single { it.meta?.sha256 == sha256Hex(big(99)) }
        assertNotNull(a.states.pullStateCopy(game, copy).first)
        assertTrue(a.manual.slots.values.any { sha256Hex(it) == oldest })
    }

    @Test
    fun anEmptyManualObjectIsReplaced() {
        val r = rig()
        val sha = sha256Hex(bytes("x"))
        r.manual.put(".state", bytes("x"), 1_000)
        r.dav.seed(obj(sha), ByteArray(0))
        assertEquals(1, r.states.syncAll(library, automatic = true).manualPushed.size)
        assertEquals(String(bytes("x")), r.dav.text(obj(sha)))
    }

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
        // union of 16, newest 10 are wanted (all 8 remote + the 2 newest local); EVERY local state the server lacks
        // is uploaded, not only the window, and the 6 outside it are counted
        assertEquals((1..8).map { item("l$it", 100L + it).sha }.toSet(), p.push.map { it.sha }.toSet())
        assertEquals(6, p.outsideWindow)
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
        assertEquals(listOf("Zelda"), rep.slotAsked) // slot 1 is taken on both sides and no slot is free: the player is asked
        assertEquals(0, b.states.slotQuestions().single().slot)
        // KEEP CLOUD does not get past the rule either: the state here is no Polaroid yet.
        assertTrue(b.states.answerSlot(b.states.slotQuestions().single(), SlotChoice.KEEP_CLOUD) is CloudStates.StateResolve.Failed)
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

    // -- 3.0.19 review fixes ------------------------------------------------------------------------

    @Test
    fun ringEvictionNeverPushesOutAnUnsentLocalState() {
        val local = (1..10).map { item("l$it", 100L + it) }
        // 10 local states, none on the server: one more in would evict the oldest, which only this device has
        assertTrue(ManualDecide.pullEvictsUnsent(local, 1, emptySet()))
        // once they are on the server it is fine (review M6: having been there once is not)
        assertFalse(ManualDecide.pullEvictsUnsent(local, 1, local.map { it.sha }.toSet()))
        // a ring with room evicts nothing
        assertFalse(ManualDecide.pullEvictsUnsent(local.take(5), 3, emptySet()))
        // only the OLDEST are evicted: an unsent newest state is not at risk
        val mixed = local.map { it.sha }.toSet() - local.last().sha
        assertFalse(ManualDecide.pullEvictsUnsent(local, 1, mixed))
    }

    @Test
    fun localStatesOutsideTheWindowAreUploaded() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        // another device already has 10 newer states
        val other = rig(dav, "O")
        for (i in 0..9) other.manual.put(ManualSlotPick.SUFFIXES[i], bytes("o$i"), 9_000L + i)
        other.states.syncAll(library, automatic = false)
        // A holds 2 old ones: outside the newest 10, but they still go up
        a.manual.put(".state", bytes("old1"), 100)
        a.manual.put(".state1", bytes("old2"), 200)
        val rep = a.states.syncAll(library, automatic = false)
        assertEquals(2, rep.manualPushed.size)
        assertTrue(dav.files.containsKey(obj(sha256Hex(bytes("old1")))))
        assertTrue(dav.files.containsKey(obj(sha256Hex(bytes("old2")))))
    }

    @Test
    fun aPullWaitsWhileItWouldEvictAnUnsentPolaroid() {
        val dav = StateFakeDav()
        rig(dav, "A").also { it.manual.put(".state", bytes("fromA"), 5_000); it.states.syncAll(library, automatic = false) }
        // B's ring is full of states, and the server refuses its uploads (over the per-game cap)
        dav.seed("slot-saves/_states/mGBA/Zelda.state.auto", ByteArray(63 shl 20))
        val b = rig(dav, "B")
        for ((i, s) in ManualSlotPick.SUFFIXES.withIndex()) b.manual.put(s, ByteArray(300 * 1024) { (i + 1).toByte() }, 100L + i)
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertEquals(StateNeedKind.MANUAL_GAME_CAP, rep.needs.first().kind)
        assertEquals(10, b.manual.slots.size)
        assertEquals(0, b.manual.installs)
    }

    @Test
    fun aPulledStateIsStampedWithItsMadeTimeNotNow() {
        val dav = StateFakeDav()
        rig(dav, "A").also { it.manual.put(".state", bytes("m"), 12_345); it.states.syncAll(library, automatic = false) }
        val b = rig(dav, "B")
        b.states.syncAll(library, automatic = false)
        assertEquals(12_345L, b.manual.mtimes[".state"])
    }

    @Test
    fun aFutureMadeTimeIsClampedToTheServerClock() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("fut"), 900_000) // a device clock far ahead
        skewMs = 0L
        a.states.syncAll(library, automatic = false)
        // pushed with a time no later than the server's (now = 50_000)
        val meta = StateMeta.parse(dav.files[obj(sha256Hex(bytes("fut"))) + ".meta"]!!.bytes)!!
        assertEquals(50_000L, meta.madeMs)
        // a sidecar that already claims the future is clamped when read
        val forged = StateMeta.parse(dav.files[obj(sha256Hex(bytes("fut"))) + ".meta"]!!.bytes)!!.copy(madeMs = 99_000_000)
        dav.files[obj(sha256Hex(bytes("fut"))) + ".meta"] = StateFakeDav.Node(forged.format().toByteArray(), "m", 1)
        val b = rig(dav, "B")
        b.states.syncAll(library, automatic = false)
        assertEquals(50_000L, b.manual.mtimes[".state"])
    }

    @Test
    fun aSkewedClockPushesWithUnknownTimeAndPullsNothing() {
        val dav = StateFakeDav()
        rig(dav, "A").also { it.manual.put(".state", bytes("ok"), 1_000); it.states.syncAll(library, automatic = false) }
        skewed = true
        val b = rig(dav, "B")
        b.manual.put(".state4", bytes("mine"), 2_000)
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(rep.skipped.any { it.contains("clock is off") })
        assertEquals(0L, StateMeta.parse(dav.files[obj(sha256Hex(bytes("mine"))) + ".meta"]!!.bytes)!!.madeMs)
    }

    @Test
    fun sameStemDifferentRomIsNotPulled() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("hackA"), 1_000)
        a.states.syncAll(library, automatic = false)
        val meta = StateMeta.parse(dav.files[obj(sha256Hex(bytes("hackA"))) + ".meta"]!!.bytes)!!
        assertEquals(a.manual.rom, meta.rom)
        val b = rig(dav, "B")
        b.manual.rom = sha256Hex("rom-B".toByteArray()) // the same file name, another ROM
        val rep = b.states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
        assertTrue(b.manual.slots.isEmpty())
        assertTrue(rep.skipped.any { it.contains("another ROM") })
        // an unreadable ROM never pulls either
        val c = rig(dav, "C")
        c.manual.rom = null
        assertTrue(c.states.syncAll(library, automatic = false).manualPulled.isEmpty())
        // the same ROM does
        assertEquals(1, rig(dav, "D").states.syncAll(library, automatic = false).manualPulled.size)
    }

    @Test
    fun anOldSidecarWithoutAnIdentityIsNotPulledForManualStates() {
        val dav = StateFakeDav()
        rig(dav, "A").also { it.manual.put(".state", bytes("old"), 1_000); it.states.syncAll(library, automatic = false) }
        val key = obj(sha256Hex(bytes("old"))) + ".meta"
        val text = String(dav.files[key]!!.bytes).lines().filter { !it.startsWith("rom=") }.joinToString("\n")
        dav.files[key] = StateFakeDav.Node(text.toByteArray(), "m", 1)
        assertEquals(StateMeta.parse(text.toByteArray())!!.rom, RomIdentity.NONE)
        val rep = rig(dav, "B").states.syncAll(library, automatic = false)
        assertTrue(rep.manualPulled.isEmpty())
    }

    @Test
    fun aSkewedClockWithAKnownSkewUploadsTheCorrectedTime() {
        skewed = true
        skewMs = 3_600_000L
        val dav = StateFakeDav()
        val b = rig(dav, "B")
        b.manual.put(".state4", bytes("mine"), 2_000)
        b.states.syncAll(library, automatic = false)
        assertEquals(2_000L + 3_600_000L, StateMeta.parse(dav.files[obj(sha256Hex(bytes("mine"))) + ".meta"]!!.bytes)!!.madeMs)
        skewed = false
        skewMs = null
    }

    @Test
    fun aDeviceThatHoldsAStateCompletesAnOldSidecarWithItsRomIdentity() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        val identity = a.manual.rom
        a.manual.rom = null // the ROM could not be read when the state was uploaded: sidecar written with rom=none
        a.manual.put(".state", bytes("old"), 1_000)
        a.states.syncAll(library, automatic = false)
        val key = obj(sha256Hex(bytes("old"))) + ".meta"
        assertEquals(RomIdentity.NONE, StateMeta.parse(dav.files[key]!!.bytes)!!.rom)
        a.manual.rom = identity
        // the next sync on the device that has the state (and the ROM) completes the sidecar; the state is untouched
        val before = dav.files[obj(sha256Hex(bytes("old")))]!!
        a.states.syncAll(library, automatic = false)
        assertEquals(a.manual.rom, StateMeta.parse(dav.files[key]!!.bytes)!!.rom)
        assertEquals(before, dav.files[obj(sha256Hex(bytes("old")))])
        // and now another device with the same ROM can pull it
        assertEquals(1, rig(dav, "B").states.syncAll(library, automatic = false).manualPulled.size)
    }

    @Test
    fun twoInstallsWithTheSameDeviceNameNeverStampEachOthersSidecars() {
        val dav = StateFakeDav()
        val a = rig(dav, "Pixel") // uploads with an unreadable ROM
        a.manual.rom = null
        a.manual.put(".state", bytes("shared"), 1_000)
        a.states.syncAll(library, automatic = false)
        val key = obj(sha256Hex(bytes("shared"))) + ".meta"
        // another install, the same device name (Build.MODEL), the same state bytes and another ROM
        val b = rig(dav, "Pixel")
        b.manual.rom = sha256Hex("hack".toByteArray())
        b.manual.put(".state", bytes("shared"), 1_000)
        b.states.syncAll(library, automatic = false)
        assertEquals(RomIdentity.NONE, StateMeta.parse(dav.files[key]!!.bytes)!!.rom)
    }

    @Test
    fun aDeviceThatDidNotUploadTheStateNeverStampsItsRomIdentity() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state", bytes("shared"), 1_000)
        a.states.syncAll(library, automatic = false)
        val key = obj(sha256Hex(bytes("shared"))) + ".meta"
        val text = String(dav.files[key]!!.bytes).lines().filter { !it.startsWith("rom=") }.joinToString("\n")
        dav.files[key] = StateFakeDav.Node(text.toByteArray(), "m", 1)
        // device B holds the very same bytes (it got them some other way) but has another ROM (a hack)
        val b = rig(dav, "B")
        b.manual.rom = sha256Hex("hack".toByteArray())
        b.manual.put(".state", bytes("shared"), 1_000)
        b.states.syncAll(library, automatic = false)
        assertEquals(RomIdentity.NONE, StateMeta.parse(dav.files[key]!!.bytes)!!.rom)
    }

    @Test
    fun aTruncatedSlotIsNeverUploaded() {
        val r = rig()
        r.manual.put(".state", bytes("truncated"), 1_000)
        r.manual.put(".state1", bytes("good"), 2_000)
        r.manual.usableCheck = { !String(it).contains("truncated") }
        val rep = r.states.syncAll(library, automatic = false)
        assertEquals(1, rep.manualPushed.size)
        assertFalse(r.dav.files.containsKey(obj(sha256Hex(bytes("truncated")))))
        assertTrue(rep.skipped.any { it.contains("not uploaded") })
    }

    @Test
    fun forgetDropsTheEjectBaseAndPairingOfAKeySoTheNextSyncAsks() {
        val dir = Files.createTempDirectory("fg").toFile()
        val f = File(dir, "i.tsv")
        val idx = StateIndex(f, "acct")
        idx.setBase(core, "Game", StateIndex.Base("aa", "\"e\""))
        idx.setPair(core, "Game", StateIndex.Pair("bb", "cc", 5))
        idx.setDeclined(core, "Game", "dd")
        idx.setBase(core, "Other", StateIndex.Base("ee", null))
        idx.forget(core, "Game")
        val again = StateIndex(f, "acct")
        assertNull(again.base(core, "Game"))
        assertNull(again.pair(core, "Game"))
        assertNull(again.declined(core, "Game"))
        assertNotNull(again.base(core, "Other"))
    }

    @Test
    fun c1CloudCopiesListsStatesAndAPullUsesOnlyAFreeOrKnownSlot() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state1", bytes("x"), 1_000, thumb = "pic".toByteArray())
        a.states.syncAll(library, automatic = false)
        val b = rig(dav, "B")
        // B: all 10 slots hold states that are only on B (unlinked): nothing may be evicted
        for (sfx in ManualSlotPick.SUFFIXES) b.manual.put(sfx, bytes("own$sfx"), 900, link = false)
        dav.requests.clear()
        val copies = (b.states.listStateCopies(game) as DavOk).value
        val m = copies.single { it.manual }
        assertEquals("A", m.meta!!.device)
        assertEquals(m.path + ".png", m.picturePath)
        assertTrue(dav.requests.toString(), dav.requests.all { it.startsWith("PROPFIND") || it.startsWith("GET") })
        val (none, why) = b.states.pullStateCopy(game, m)
        assertNull(none)
        assertTrue(why!!.contains("no free state slot"))
        assertTrue(ManualSlotPick.SUFFIXES.all { sfx -> b.manual.slots[sfx]!!.contentEquals(bytes("own$sfx")) })
        // a free slot: it goes there, with its picture
        b.manual.slots.remove(".state4")
        val (slot, _) = b.states.pullStateCopy(game, m)
        assertEquals(".state4", slot)
        assertTrue(bytes("x").contentEquals(b.manual.slots[".state4"]))
        assertTrue("pic".toByteArray().contentEquals(b.manual.thumbs[".state4"]))
        assertTrue(dav.requests.none { it.startsWith("PUT") || it.startsWith("COPY") || it.startsWith("MKCOL") })
        // another ROM: refused
        b.manual.rom = sha256Hex("rom-B".toByteArray())
        b.manual.slots.remove(".state5")
        assertTrue(b.states.pullStateCopy(game, m).second!!.contains("ROM"))
    }

    @Test
    fun u4AHandPullNeedsAKnownSameRom() {
        val dav = StateFakeDav()
        val a = rig(dav, "A")
        a.manual.put(".state1", bytes("x"), 1_000)
        a.states.syncAll(library, automatic = false)
        val b = rig(dav, "B")
        val m = (b.states.listStateCopies(game) as DavOk).value.single { it.manual }
        // E2: an identity that cannot be known asks a second time (UNKNOWN_ROM), then goes in when confirmed
        b.manual.rom = null
        assertEquals(ManualStateSync.UNKNOWN_ROM, b.states.pullStateCopy(game, m).second)
        assertEquals(".state", b.states.pullStateCopy(game, m, allowUnknownRom = true).first)
        b.manual.rom = sha256Hex("rom-A".toByteArray())
        b.manual.slots.remove(".state")
        val noRom = m.copy(meta = m.meta!!.copy(rom = RomIdentity.NONE))
        assertEquals(ManualStateSync.UNKNOWN_ROM, b.states.pullStateCopy(game, noRom).second)
        // two known, different identities: refused even when confirmed
        b.manual.rom = sha256Hex("rom-B".toByteArray())
        assertTrue(b.states.pullStateCopy(game, m, allowUnknownRom = true).second!!.contains("another version"))
        b.manual.rom = sha256Hex("rom-A".toByteArray())
        assertEquals(".state", b.states.pullStateCopy(game, m).first)
    }
}
