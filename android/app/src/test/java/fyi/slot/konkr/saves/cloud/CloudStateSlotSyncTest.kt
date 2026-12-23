package fyi.slot.konkr.saves.cloud

import fyi.slot.konkr.saves.LibraryGame
import fyi.slot.konkr.saves.LibraryIndex
import fyi.slot.konkr.saves.sha256Hex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random

/** Round B, B2: the engine of the unified manual states, with whole devices on one fake server. */
class CloudStateSlotSyncTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val core = "mGBA"
    private val game = LibraryGame("content://roms/Zelda.gba", "Zelda.gba", "gba", "GBA", core, "Zelda")
    private val library = LibraryIndex(listOf(game))
    private val tablePath = "slot-saves/_states/mGBA/Zelda.slots"

    private fun bytes(tag: String) = "state-$tag-".repeat(40).toByteArray()
    private fun sha(tag: String) = sha256Hex(bytes(tag))
    private fun k(tag: String) = SlotDecide.key(sha(tag))
    private fun obj(tag: String) = ManualLayout.path(core, "Zelda", sha(tag))
    private fun sfx(slot: Int) = ManualSlotPick.SUFFIXES[slot]

    private inner class Device(val dav: StateFakeDav, val name: String, val store: WebDavApi = dav) {
        val home: File = tmp.newFolder()
        val manual = FakeManual()
        var playing = false
        var paused = false
        var firstSync = false
        var skewed = false
        var account = "acct"
        lateinit var index: StateIndex
        lateinit var states: CloudStates

        init {
            restart()
        }

        fun restart() {
            index = StateIndex(File(home, "index.tsv"), account)
            states = CloudStates(
                store, index, FakeLocal(home), LocalIo.DIRECT, File(home, "work"), { name }, "v", isPlaying = { playing }, enabled = { true },
                clock = { 50_000_000L }, isPaused = { _, _ -> paused }, savesFirstSync = { firstSync }, clockSkewed = { skewed }, manualLocal = manual,
            )
        }

        fun full(): StateReport = states.syncAll(library, automatic = true)
        fun light(): StateReport = states.syncChanged(library, emptySet())
        fun put(slot: Int, tag: String, at: Long, link: Boolean = true) = manual.put(sfx(slot), bytes(tag), at, link)
        fun has(slot: Int): String? = manual.slots[sfx(slot)]?.let { String(it).split("-").getOrElse(1) { "torn" } }
        fun all() = (0..9).mapNotNull { s -> has(s)?.let { s to it } }.toMap()
        fun answer(c: SlotChoice) = states.answerSlot(states.slotQuestions().single(), c)
    }

    private fun table(dav: StateFakeDav) = (SlotTable.parse(dav.files.getValue(tablePath).bytes) as SlotTableRead.Ok).table
    private fun heads(dav: StateFakeDav) = table(dav).let { t -> (0..9).mapNotNull { s -> t.head(s)?.let { s to it.sha24 } }.toMap() }

    /** Two devices that agree on [states] (slot to tag). */
    private fun pair(dav: StateFakeDav, vararg states: Pair<Int, String>): Pair<Device, Device> {
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        for ((i, s) in states.withIndex()) a.put(s.first, s.second, 1_000_000L + i * 10_000)
        a.full()
        b.full()
        b.manual.import()
        b.full()
        assertEquals(states.toMap(), b.all())
        return a to b
    }

    // -- the normal life of a slot

    @Test fun aSlotMeansTheSameOnEveryDevice() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        assertEquals(mapOf(2 to k("one")), heads(dav))
        assertEquals(2, StateMeta.parse(dav.files.getValue(obj("one") + ".meta").bytes)!!.slot)
        // Overwritten on B: A's slot follows, and the old one is the slot's history.
        b.put(2, "two", 2_000_000)
        assertEquals(1, b.full().manualPushed.size)
        val r = a.light() // the new state and the table show in the listing
        assertEquals(1, r.manualPulled.size)
        assertEquals(mapOf(2 to "two"), a.all())
        assertEquals(listOf(k("two"), k("one")), table(dav).entries(2).map { it.sha24 })
        assertTrue(dav.files.containsKey(obj("one")))
        assertTrue(dav.requests.none { it.startsWith("DELETE") || it.startsWith("MOVE") || it.contains("Unconditional") })
        // Nothing is left to do: a light run asks for one listing and nothing else.
        a.manual.import()
        a.full()
        dav.requests.clear()
        assertTrue(a.light().isEmpty)
        assertEquals(1, dav.requests.size)
        a.restart()
        dav.requests.clear()
        a.light()
        assertEquals(1, dav.requests.size)
    }

    @Test fun aRestoreOfAKnownStateElsewhereIsSeenByALightRun() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        a.full()
        a.manual.import()
        a.full()
        // B puts the old one back: no object is new, only the table is.
        val copy = (b.states.listStateCopies(game) as DavOk).value.single { it.meta?.sha256 == sha("one") }
        assertEquals(sfx(2) to null, b.states.pullStateCopy(game, copy, slot = 2))
        b.full()
        assertEquals(mapOf(2 to k("one")), heads(dav))
        assertEquals(1, a.light().manualPulled.size)
        assertEquals(mapOf(2 to "one"), a.all())
    }

    @Test fun aDeleteStaysHereAndIsNotSent() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        a.manual.slots.clear()
        a.full()
        b.full()
        assertEquals(emptyMap<Int, String>(), a.all())
        assertEquals(mapOf(2 to "one"), b.all())
        assertEquals(mapOf(2 to k("one")), heads(dav))
    }

    @Test fun theEleventhPolaroid() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, *(0..9).map { it to "s$it" }.toTypedArray())
        // The export took the slot of the oldest Polaroid (ManualStateLinks.slotFor).
        a.put(0, "eleven", 9_000_000)
        assertEquals(1, a.full().manualPushed.size)
        assertEquals(listOf(k("eleven"), k("s0")), table(dav).entries(0).map { it.sha24 })
        b.full()
        assertEquals("eleven", b.has(0))
        assertEquals(10, b.manual.slots.size)
    }

    // -- change 3: what may be replaced

    @Test fun aSlotThatIsNotOnTheServerNowIsNeverPulledInto() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        dav.files.keys.filter { k("one") in it }.forEach { dav.files.remove(it) } // cleaned up by hand
        a.manual.usableCheck = { false } // and it can't go up again
        val r = a.full()
        assertEquals(mapOf(2 to "one"), a.all())
        assertTrue(r.manualPulled.isEmpty())
        assertEquals(0, a.manual.installs)
        // It can: then it is sent first and replaced after.
        a.manual.usableCheck = { true }
        a.full()
        assertEquals(mapOf(2 to "two"), a.all())
        assertTrue(dav.files.containsKey(obj("one")))
    }

    @Test fun aStateThatVanishesDuringTheDownloadKeepsTheSlot() {
        for (how in 0..1) {
            val dav = StateFakeDav()
            var armed = false
            val store = object : WebDavApi by dav {
                override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
                override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> {
                    if (armed && path == obj("two")) {
                        if (how == 0) dav.files.remove(obj("one")) else dav.seed(obj("one"), bytes("other"))
                    }
                    return dav.getToFile(path, dest, maxBytes)
                }
            }
            val a = Device(dav, "A", store)
            val b = Device(dav, "B")
            a.put(2, "one", 1_000_000)
            a.full()
            b.full()
            b.put(2, "two", 2_000_000)
            b.full()
            armed = true
            val r = a.full()
            assertEquals(mapOf(2 to "one"), a.all())
            assertTrue("${r.waiting}", r.waiting.any { "not on the server any more" in it })
        }
    }

    @Test fun aSlotThatIsNoPolaroidYetWaitsForALaunch() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        a.manual.links = emptyMap()
        b.put(2, "two", 2_000_000)
        b.full()
        assertTrue(a.full().waiting.any { "slot 3" in it && "no Polaroid yet" in it })
        assertEquals(mapOf(2 to "one"), a.all())
        a.manual.import()
        assertEquals(1, a.light().manualPulled.size) // still owed after the first look
        assertEquals(mapOf(2 to "two"), a.all())
        // Pulled twice before any launch: the second has to wait, the first has no Polaroid yet.
        b.put(2, "three", 3_000_000)
        b.full()
        a.full()
        assertEquals(mapOf(2 to "two"), a.all())
    }

    @Test fun aSlotChangedBetweenThePlanAndTheWriteIsLeftAlone() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        // Same size and time: neither the listing nor the remembered hash shows it.
        a.manual.slots[sfx(2)] = bytes("eno")
        val r = a.full()
        assertEquals(mapOf(2 to "eno"), a.all())
        assertTrue(r.manualPulled.isEmpty())
    }

    @Test fun aHeadFromAnotherRomIsNeverTaken() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.manual.rom = sha256Hex("hack".toByteArray())
        b.put(2, "two", 2_000_000)
        b.full()
        val r = a.full()
        assertEquals(mapOf(2 to "one"), a.all())
        assertEquals(StateNeedKind.MANUAL_ROM, r.needs.single().kind)
        // No ROM id here: it pushes, and does not pull.
        a.manual.rom = null
        a.put(5, "five", 3_000_000)
        assertEquals(1, a.full().manualPushed.size)
        assertEquals(k("five"), heads(dav)[5])
        assertEquals("one", a.has(2))
    }

    @Test fun nothingIsReplacedWhileAGameRunsOrIsPausedOrTheClockIsOff() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        a.playing = true
        a.full()
        a.playing = false
        a.paused = true
        a.full()
        a.paused = false
        a.skewed = true
        assertEquals(StateNeedKind.CLOCK_OFF, a.full().needs.single().kind)
        assertEquals(mapOf(2 to "one"), a.all())
        a.skewed = false
        a.light()
        assertEquals(mapOf(2 to "two"), a.all())
    }

    @Test fun aGameThatStartsDuringTheDownloadStopsTheReplace() {
        val dav = StateFakeDav()
        lateinit var a: Device
        var armed = false
        val store = object : WebDavApi by dav {
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> {
                if (armed) a.playing = true
                return dav.getToFile(path, dest, maxBytes)
            }
        }
        a = Device(dav, "A", store)
        a.put(2, "one", 1_000_000)
        a.full()
        val b = Device(dav, "B")
        b.full()
        b.put(2, "two", 2_000_000)
        b.full()
        armed = true
        a.full()
        assertEquals(mapOf(2 to "one"), a.all())
        armed = false
        a.playing = false
        a.full()
        assertEquals(mapOf(2 to "two"), a.all())
    }

    @Test fun aPullThatWouldPushAnUnsentPolaroidOutWaits() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 1 to "one")
        a.manual.usableCheck = { !String(it).contains("odd") } // never sent
        a.put(0, "odd", 1_000)
        for (i in 2..9) a.put(i, "a$i", 2_000_000L + i * 10_000)
        a.full()
        b.put(1, "two", 9_000_000)
        b.full()
        val r = a.full()
        assertTrue("${r.waiting}", r.waiting.any { "pushed out" in it })
        assertEquals("one", a.has(1))
        assertEquals("odd", a.has(0))
    }

    @Test fun aFolderThatCannotBeReadIsNotTenEmptySlots() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        a.manual.unmounted = true
        dav.requests.clear()
        val r = a.full()
        assertEquals(1, r.errors.size)
        assertEquals(0, a.manual.installs)
        assertTrue(dav.requests.none { it.startsWith("PUT") })
        assertEquals(mapOf(2 to sha("one")), a.index.slotBases(core, "Zelda"))
        // One slot that can't be read is not empty either.
        a.manual.unmounted = false
        a.index.setSlotHash(core, "Zelda", sfx(2), StateIndex.SlotHash(-1, 0, "-"))
        a.manual.unreadable.add(sfx(2))
        assertEquals(1, a.full().errors.size)
        assertEquals(mapOf(2 to "one"), a.all())
    }

    // -- both changed

    private fun clash(dav: StateFakeDav, vararg more: Pair<Int, String>): Pair<Device, Device> {
        val (a, b) = pair(dav, 2 to "one", *more)
        b.put(2, "theirs", 2_000_000)
        b.full()
        a.put(2, "mine", 3_000_000)
        assertEquals(listOf("Zelda"), a.full().slotAsked)
        assertEquals("mine", a.has(2))
        return a to b
    }

    @Test fun bothChangedAsksOnceAndLaterKeepsBothSides() {
        val dav = StateFakeDav()
        val (a, _) = clash(dav)
        val q = a.states.slotQuestions().single()
        assertEquals(listOf<Any?>(2, sha("mine"), sha("theirs"), "B", 0), listOf(q.slot, q.localSha, q.headSha, q.head?.device, q.freeSlot))
        assertEquals(3_000_000L, q.localMadeMs)
        assertEquals(CloudStates.StateResolve.Done, a.answer(SlotChoice.LATER))
        assertTrue(a.full().slotAsked.isEmpty()) // open, and no news
        assertEquals(1, a.states.slotQuestions().size)
        // The state here is safe on the server while it waits, and a restart finds the question again.
        assertTrue(dav.files.containsKey(obj("mine")))
        assertEquals(k("theirs"), heads(dav)[2])
        a.restart()
        assertTrue(a.states.slotQuestions().isEmpty())
        a.light()
        assertEquals(1, a.states.slotQuestions().size)
        assertEquals(mapOf(2 to "mine"), a.all())
    }

    @Test fun keepCloudWaitsUntilTheStateHereIsAPolaroid() {
        val dav = StateFakeDav()
        val (a, b) = clash(dav)
        a.manual.links = emptyMap()
        val r = a.answer(SlotChoice.KEEP_CLOUD) as CloudStates.StateResolve.Failed
        assertTrue(r.message, "no Polaroid yet" in r.message)
        assertEquals("mine", a.has(2))
        // Refused is not answered: still listed, at once and after further looks, and not announced again.
        assertEquals(sha("theirs"), a.states.slotQuestions().single().headSha)
        assertTrue(a.full().slotAsked.isEmpty())
        assertEquals(1, a.states.slotQuestions().size)
        a.manual.import()
        a.full()
        assertEquals(CloudStates.StateResolve.Done, a.answer(SlotChoice.KEEP_CLOUD))
        assertEquals(mapOf(2 to "theirs"), a.all())
        assertTrue(a.states.slotQuestions().isEmpty())
        assertTrue(dav.files.containsKey(obj("mine")))
        // B does not get the state that was turned down: it belongs to no slot.
        b.full()
        assertEquals(mapOf(2 to "theirs"), b.all())
    }

    @Test fun aRefusedKeepBothStaysListed() {
        val dav = StateFakeDav()
        val (a, _) = clash(dav)
        a.manual.links = emptyMap()
        assertTrue(a.answer(SlotChoice.KEEP_BOTH) is CloudStates.StateResolve.Failed)
        assertEquals(1, a.states.slotQuestions().size)
        assertEquals(mapOf(2 to "mine"), a.all())
    }

    @Test fun aQuestionStaysWhileItCannotBeAnswered() {
        val dav = StateFakeDav()
        val (a, _) = clash(dav)
        a.skewed = true
        assertTrue(a.answer(SlotChoice.KEEP_CLOUD) is CloudStates.StateResolve.Failed)
        assertEquals(1, a.states.slotQuestions().size)
        a.full()
        assertEquals(1, a.states.slotQuestions().size)
        a.skewed = false
        assertEquals(CloudStates.StateResolve.Done, a.answer(SlotChoice.KEEP_CLOUD))
        assertTrue(a.states.slotQuestions().isEmpty())
    }

    @Test fun aKeepCloudWhoseDownloadFailsStaysListed() {
        val dav = StateFakeDav()
        var fails = true
        val store = object : WebDavApi by dav {
            override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
            override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> =
                if (fails) DavFailure.Unexpected(500, "no") else dav.getToFile(path, dest, maxBytes)
        }
        val c = Device(dav, "C", store)
        val b = Device(dav, "B")
        fails = false
        b.put(2, "one", 1_000_000)
        b.full()
        c.full()
        c.manual.import()
        c.full()
        b.put(2, "theirs", 2_000_000)
        b.full()
        c.put(2, "mine", 3_000_000)
        c.full()
        fails = true
        assertEquals(sha("theirs"), c.states.slotQuestions().single().headSha)
        assertTrue(c.answer(SlotChoice.KEEP_CLOUD) is CloudStates.StateResolve.Failed)
        assertEquals(1, c.states.slotQuestions().size)
        fails = false
        assertEquals(CloudStates.StateResolve.Done, c.answer(SlotChoice.KEEP_CLOUD))
        assertTrue(c.states.slotQuestions().isEmpty())
        assertEquals("theirs", c.has(2))
    }

    @Test fun cloudCopiesListsEveryStateTheTableNames() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, *(0..9).map { it to "s$it" }.toTypedArray())
        // Slots 0 to 3 get newer states: four of the first ones are history now.
        for (i in 0..3) a.put(i, "n$i", 9_000_000L + i * 10_000)
        a.full()
        // Newer on the server than all of them, and in no slot.
        for (i in 0..14) old(dav, "x$i", 20_000_000L + i)
        val table = table(dav)
        assertEquals(14, table.named().size)
        val copies = (b.states.listStateCopies(game) as DavOk).value
        val shas = copies.filter { it.manual }.map { it.meta!!.sha256 }
        assertTrue(shas.map { SlotDecide.key(it) }.containsAll(table.named()))
        assertEquals(CloudStates.MAX_LISTED_STATES, shas.count { SlotDecide.key(it) !in table.named() })
    }

    @Test fun keepThisDevice() {
        val dav = StateFakeDav()
        val (a, b) = clash(dav)
        assertEquals(CloudStates.StateResolve.Done, a.answer(SlotChoice.KEEP_DEVICE))
        assertEquals(listOf(k("mine"), k("theirs"), k("one")), table(dav).entries(2).map { it.sha24 })
        b.full()
        assertEquals(mapOf(2 to "mine"), b.all())
    }

    @Test fun keepBoth() {
        val dav = StateFakeDav()
        val (a, b) = clash(dav)
        val link = a.manual.links.getValue(sfx(2))
        assertEquals(CloudStates.StateResolve.Done, a.answer(SlotChoice.KEEP_BOTH))
        assertEquals(mapOf(0 to "mine", 2 to "theirs"), a.all())
        assertEquals(link, a.manual.links[sfx(0)]) // the Polaroid went along: no second one is made of it
        b.full()
        assertEquals(mapOf(0 to "mine", 2 to "theirs"), b.all())
    }

    @Test fun keepBothIsNotOfferedWithoutAFreeSlot() {
        val dav = StateFakeDav()
        val (a, _) = clash(dav, *(listOf(0, 1) + (3..9)).map { it to "s$it" }.toTypedArray())
        assertNull(a.states.slotQuestions().single().freeSlot)
        assertTrue(a.answer(SlotChoice.KEEP_BOTH) is CloudStates.StateResolve.Failed)
        assertEquals("mine", a.has(2))
    }

    @Test fun aStaleAnswerChangesNothing() {
        val dav = StateFakeDav()
        val (a, b) = clash(dav)
        b.put(2, "newer", 4_000_000)
        b.full()
        dav.requests.clear()
        assertEquals(CloudStates.StateResolve.Stale, a.answer(SlotChoice.KEEP_CLOUD))
        assertTrue(dav.requests.none { it.startsWith("PUT") })
        assertEquals(mapOf(2 to "mine"), a.all())
        a.full()
        assertEquals(sha("newer"), a.states.slotQuestions().single().headSha)
    }

    @Test fun anAnswerNeedsTheFirstSyncConfirmedAndNoGameRunning() {
        val dav = StateFakeDav()
        val (a, _) = clash(dav)
        a.firstSync = true
        assertTrue(a.answer(SlotChoice.KEEP_CLOUD) is CloudStates.StateResolve.Failed)
        a.firstSync = false
        a.playing = true
        assertTrue(a.answer(SlotChoice.KEEP_CLOUD) is CloudStates.StateResolve.Failed)
        assertEquals("mine", a.has(2))
    }

    // -- the table on the server

    @Test fun aLostRaceForTheTableIsPlannedAgainOnce() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        a.put(2, "mine", 3_000_000)
        b.put(2, "theirs", 2_000_000)
        dav.beforePut = { if (it == tablePath) { dav.beforePut = null; b.full() } }
        val r = a.full()
        assertEquals(k("theirs"), heads(dav)[2])
        assertEquals(listOf("Zelda"), r.slotAsked)
        assertEquals("mine", a.has(2))
        // The same for the first table of a game.
        val dav2 = StateFakeDav()
        val c = Device(dav2, "C")
        val d = Device(dav2, "D")
        c.put(0, "c", 1_000_000)
        d.put(1, "d", 1_000_000)
        dav2.beforePut = { if (it == tablePath) { dav2.beforePut = null; d.full() } }
        c.full()
        assertEquals(mapOf(0 to k("c"), 1 to k("d")), heads(dav2))
        assertEquals(mapOf(0 to "c", 1 to "d"), c.all())
    }

    @Test fun aTableThatIsAlwaysTakenEndsTheRunWithoutChangingAnything() {
        val dav = StateFakeDav()
        val (a, _) = pair(dav, 2 to "one")
        a.put(3, "new", 3_000_000)
        dav.beforePut = { if (it == tablePath) dav.seed(tablePath, dav.files.getValue(tablePath).bytes) }
        a.full()
        assertFalse(3 in heads(dav))
        assertFalse(3 in a.index.slotBases(core, "Zelda"))
        dav.beforePut = null
        a.light()
        assertEquals(k("new"), heads(dav)[3])
    }

    @Test fun aTornOrOversizedTableIsIgnoredAndNeverOverwritten() {
        for (bad in listOf("slot-state-slots 1\n2\tabc".toByteArray(), ByteArray(SlotTable.MAX_BYTES + 1) { 'x'.code.toByte() }, "slot-state-slots 2\n".toByteArray(), ByteArray(0))) {
            val dav = StateFakeDav()
            val (a, b) = pair(dav, 2 to "one")
            dav.seed(tablePath, bad)
            b.put(2, "two", 2_000_000)
            assertEquals(1, b.full().manualPushed.size) // the state itself is still made safe
            assertTrue(a.full().skipped.any { "damaged" in it })
            assertTrue(bad.contentEquals(dav.files.getValue(tablePath).bytes))
            assertEquals(mapOf(2 to "one"), a.all())
        }
    }

    // -- old builds

    /** What a 3.2.0 device sends: the object and its sidecar without slot=, and no table. */
    private fun old(dav: StateFakeDav, tag: String, made: Long, rom: String = sha256Hex("rom-A".toByteArray())) {
        dav.seed(obj(tag), bytes(tag))
        dav.seed(obj(tag) + ".meta", StateMeta(sha(tag), bytes(tag).size.toLong(), dav.files.getValue(obj(tag)).etag, made, "Old", "3.2.0", core, StateMeta.NO_SAVE, rom).format().toByteArray())
    }

    @Test fun anOldDeviceBesideTheTable() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 0 to "one")
        old(dav, "x", 5_000_000)
        assertEquals(1, a.light().manualPulled.size)
        assertEquals(mapOf(0 to "one", 1 to "x"), a.all())
        assertEquals(mapOf(0 to k("one"), 1 to k("x")), heads(dav))
        b.light()
        assertEquals(a.all(), b.all())
    }

    @Test fun threeTwoZeroReadsTheNewSidecarAndNeverTakesTheTableForAState() {
        val dav = StateFakeDav()
        pair(dav, 0 to "one")
        val meta = String(dav.files.getValue(obj("one") + ".meta").bytes)
        assertTrue(meta, meta.endsWith("\nslot=0\n")) // one more key: 3.2.0 keeps what it does not know in a map and ignores it
        assertNotNull(StateMeta.parse(meta.replace("slot=0", "later=1").toByteArray()))
        assertNull(ManualLayout.stemOf("Zelda.slots"))
        assertFalse(ManualLayout.belongsTo("Zelda", "Zelda.slots"))
    }

    @Test fun theFirstUnifiedSyncAsksNothingWhileASlotIsFree() {
        val dav = StateFakeDav()
        val a = Device(dav, "A")
        val b = Device(dav, "B")
        // The union of 3.2.0 left both with the same states under other numbers, and one each of their own.
        for (t in listOf("p", "q", "r")) old(dav, t, 1_000_000)
        a.put(0, "p", 1_000_000); a.put(1, "q", 1_010_000); a.put(2, "r", 1_020_000); a.put(3, "onlyA", 1_030_000)
        b.put(0, "r", 1_000_000); b.put(1, "p", 1_010_000); b.put(5, "q", 1_020_000); b.put(3, "onlyB", 1_030_000)
        for (d in listOf(a, b)) for (t in listOf("p", "q", "r")) d.index.addKnownManual(core, "Zelda", sha(t), 1)
        val polaroids = b.manual.links.values.map { it.hash to it.stamp }.toSet()
        for (i in 0..2) for (d in listOf(a, b)) {
            assertTrue(d.full().slotAsked.isEmpty())
            if (i > 0) d.manual.import()
        }
        assertEquals(a.all(), b.all())
        assertEquals(setOf("p", "q", "r", "onlyA", "onlyB"), a.all().values.toSet())
        assertEquals(5, a.all().size)
        assertEquals("p", a.has(0))
        assertTrue(b.manual.links.values.map { it.hash to it.stamp }.containsAll(polaroids)) // moved, not made anew
    }

    @Test fun aRunThatOnlyDownloadsWritesNoTable() {
        val dav = StateFakeDav()
        val (a, _) = pair(dav, 0 to "one")
        val c = Device(dav, "C")
        c.put(0, "own", 1_000_000)
        dav.requests.clear()
        val r = c.states.pullFor(listOf(game))
        assertEquals(setOf(game), r.settled.toSet()) // trying again would not change it
        assertTrue(dav.requests.none { it.startsWith("PUT") })
        assertEquals(mapOf(0 to "own"), c.all())
        c.light() // the usual run does the rest
        assertEquals(setOf("one", "own"), c.all().values.toSet())
        assertEquals("one", c.has(0))
        a.full()
        assertEquals(c.all(), a.all())
    }

    // -- the index

    @Test fun indexKeepsBasesAndDropsThemWithTheNameTheAccountAndTheFolder() {
        val dav = StateFakeDav()
        val (a, _) = pair(dav, 2 to "one")
        val text = File(a.home, "index.tsv").readText()
        assertTrue(text, "X\tmGBA\tZelda\t2\t${sha("one")}\n" in text)
        a.restart()
        assertEquals(mapOf(2 to sha("one")), a.index.slotBases(core, "Zelda"))
        assertEquals(2, a.index.sidecar(core, "Zelda", obj("one").substringAfterLast('/'), dav.files.getValue(obj("one") + ".meta").etag)!!.slot)
        a.states.forget(core, "Zelda") // Clean Up Save Names
        assertTrue(a.index.slotBases(core, "Zelda").isEmpty())
        a.restart()
        assertTrue(a.index.slotBases(core, "Zelda").isEmpty())
        a.full()
        assertEquals(mapOf(2 to sha("one")), a.index.slotBases(core, "Zelda"))
        a.account = "other"
        a.restart()
        assertTrue(a.index.slotBases(core, "Zelda").isEmpty())
    }

    @Test fun indexKeepsWhatWasDeletedUntilItIsHereAgain() {
        val f = File(tmp.newFolder(), "index.tsv")
        val i = StateIndex(f, "acct")
        i.setSlotBases(core, "Zelda", mapOf(1 to k("a"), 2 to sha("b"), 3 to sha("c")))
        i.noteDeleted(core, "Zelda", mapOf(3 to null)) // slot 4 is there and could not be read
        assertEquals(setOf(k("a"), sha("b")), StateIndex(f, "acct").deletedManual(core, "Zelda"))
        i.setSlotBases(core, "Zelda", emptyMap())
        i.noteDeleted(core, "Zelda", mapOf(6 to sha("a")))
        assertEquals(setOf(sha("b")), StateIndex(f, "acct").deletedManual(core, "Zelda"))
        i.forget(core, "Zelda")
        assertTrue(StateIndex(f, "acct").deletedManual(core, "Zelda").isEmpty())
    }

    /** The states folder was changed: what is in the slots there says nothing about what this device did to the old ones. */
    @Test fun anotherStatesFolderStartsAsAFirstSyncAndTakesNoHead() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one")
        a.manual.slots.clear()
        a.manual.place = "elsewhere"
        a.put(2, "found", 500_000)
        a.full()
        assertEquals(k("one"), heads(dav)[2])
        assertEquals(mapOf(0 to "found", 2 to "one"), a.all())
        b.full()
        assertEquals(a.all(), b.all())
    }

    // -- Cloud Copies

    @Test fun restoreIntoAChosenSlot() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 0 to "zero", 2 to "one")
        b.put(2, "two", 2_000_000)
        b.full()
        a.full()
        a.manual.import()
        a.full()
        a.put(7, "unsent", 5_000_000)
        a.put(8, "nolink", 5_000_000, link = false)
        val (targets, why) = a.states.slotTargets(game)
        assertNull(why)
        assertEquals(
            listOf(null, null, null, null, null, null, null, SlotWait.NOT_SENT, SlotWait.NOT_IMPORTED, null), targets.map { it.why },
        )
        assertEquals(setOf(0, 2, 7, 8), targets.filter { !it.empty }.map { it.slot }.toSet())
        assertEquals(listOf(k("two"), k("one")), (a.states.slotTable(game) as DavOk).value!!.entries(2).map { it.sha24 })
        val copy = (a.states.listStateCopies(game) as DavOk).value.single { it.meta?.sha256 == sha("one") }
        assertTrue("not on the server" in a.states.pullStateCopy(game, copy, slot = 7).second!!)
        assertTrue("no Polaroid" in a.states.pullStateCopy(game, copy, slot = 8).second!!)
        assertEquals("unsent", a.has(7))
        assertEquals("nolink", a.has(8))
        assertEquals(sfx(5) to null, a.states.pullStateCopy(game, copy, slot = 5))
        assertEquals(sfx(0) to null, a.states.pullStateCopy(game, copy, slot = 0))
        a.full()
        b.full()
        assertEquals(k("one"), heads(dav)[5])
        assertEquals(listOf(k("one"), k("zero")), table(dav).entries(0).map { it.sha24 })
        assertEquals("one", b.has(0))
        assertEquals("one", b.has(5)) // B had that state once, but it was replaced there, not deleted
        assertEquals("one", Device(dav, "C").apply { full() }.has(5))
    }

    /** The third device is updated late and still has the state: it gets a slot again, but not where it was deleted. */
    @Test fun aDeletedStateDoesNotComeBackThroughADeviceThatWasUpdatedLate() {
        val dav = StateFakeDav()
        val (a, b) = pair(dav, 2 to "one", 4 to "four")
        b.manual.slots.remove(sfx(2))
        a.put(2, "two", 2_000_000) // before B even looked
        a.full()
        b.full()
        assertEquals(mapOf(2 to "two", 4 to "four"), b.all())
        b.restart()
        assertEquals(setOf(sha("one")), b.index.deletedManual(core, "Zelda"))
        val late = Device(dav, "Late")
        late.put(2, "one", 1_000_000)
        late.index.addKnownManual(core, "Zelda", sha("one"), 1)
        late.full()
        assertEquals(k("one"), heads(dav)[0])
        a.full()
        b.full()
        assertEquals("one", a.has(0)) // only replaced here
        assertNull(b.has(0))
        b.full()
        assertEquals(mapOf(2 to "two", 4 to "four"), b.all())
        // The player takes it back by hand: it is not a deleted one any more.
        val copy = (b.states.listStateCopies(game) as DavOk).value.single { it.meta?.sha256 == sha("one") }
        assertEquals(sfx(6) to null, b.states.pullStateCopy(game, copy, slot = 6))
        b.full()
        assertTrue(b.index.deletedManual(core, "Zelda").isEmpty())
        assertEquals("one", b.has(6))
    }

    // -- a change that is cut off

    /** With the card out no file is seen: that is no reason to take a half-done change for a finished or an empty one. */
    @Test fun aCardPulledOutDuringAChangeKeepsTheCopiesUntilItIsBack() {
        for (saf in listOf(false, true)) for (torn in listOf(0, 7)) for (at in 0..9) for (what in 0..3) {
            val m = FakeManual().apply { this.saf = saf; tornAt = torn }
            if (what != 3) m.put(sfx(0), bytes("a"), 1_000_000)
            if (what == 1) m.put(sfx(3), bytes("b"), 2_000_000)
            m.pullCardAfter = at
            val ok = try {
                when (what) {
                    0 -> m.move(game, SlotMove(0, 3, sha("a")))
                    1 -> m.move(game, SlotMove(0, 3, sha("a"), true, sha("b")))
                    else -> m.replace(game, sfx(0), file("new"), null, sha("new"), if (what == 2) sha("a") else null, { true }, 5_000_000)
                }
            } catch (e: java.io.IOException) {
                false
            }
            assertEquals("$what at $at", !m.unmounted, ok)
            m.unmounted = false
            m.pullCardAfter = Int.MAX_VALUE
            m.mover.recover()
            val now = m.slots.mapValues { sha256Hex(it.value) }
            val before = listOf(mapOf(0 to "a"), mapOf(0 to "a", 3 to "b"), mapOf(0 to "a"), emptyMap())[what]
            val after = listOf(mapOf(3 to "a"), mapOf(3 to "a", 0 to "b"), mapOf(0 to "new"), mapOf(0 to "new"))[what]
            fun of(l: Map<Int, String>) = l.entries.associate { sfx(it.key) to sha(it.value) }
            assertTrue("$what at $at: $now", now == of(before) || now == of(after))
            for ((s, h) in now) if (h != sha("new")) assertEquals("$what at $at", h, m.links[s]?.hash)
            assertEquals(emptyList<String>(), m.home.list()!!.toList())
        }
    }

    @Test fun aWriteThatEndsInZerosAfterAPowerLossIsNotThePlayers() {
        for (whole in listOf(true, false)) {
            val m = FakeManual().apply { tornAt = 9 }
            m.put(sfx(0), bytes("a"), 1_000_000)
            m.stopAfter = 0
            try { m.replace(game, sfx(0), file("new"), null, sha("new"), sha("a"), { true }, 5_000_000) } catch (e: FakeManual.Killed) { }
            m.stopAfter = Int.MAX_VALUE
            m.slots[sfx(0)] = bytes("new").copyOf(9).copyOf(if (whole) bytes("new").size else 200)
            m.mover.recover()
            assertEquals(sha("a"), sha256Hex(m.slots.getValue(sfx(0))))
            assertEquals(sha("a"), m.links.getValue(sfx(0)).hash)
        }
    }

    private fun file(tag: String) = File(tmp.root, "f-$tag").apply { writeBytes(bytes(tag)) }

    @Test fun aSwapThatIsCutOffAnywhereKeepsBothStatesAndIsCleanedUp() {
        for (saf in listOf(false, true)) for (torn in listOf(0, 7)) for (stop in 0..12) {
            val m = FakeManual().apply { this.saf = saf; tornAt = torn }
            m.put(sfx(0), bytes("a"), 1_000_000, thumb = "pa".toByteArray())
            m.put(sfx(3), bytes("b"), 2_000_000)
            val before = m.links.values.map { it.hash to it.stamp }.toSet()
            m.stopAfter = stop
            val killed = try {
                assertTrue(m.move(game, SlotMove(0, 3, sha("a"), true, sha("b"))))
                false
            } catch (e: FakeManual.Killed) {
                true
            }
            if (killed) {
                // Both contents are on the device, whatever the slots hold.
                val anywhere = m.slots.values.map { sha256Hex(it) } + m.home.walk().filter { it.isFile }.map { CloudStates.sha256Of(it) }
                assertTrue("stop $stop", sha("a") in anywhere && sha("b") in anywhere)
            }
            m.stopAfter = Int.MAX_VALUE
            m.mover.recover()
            assertEquals("stop $stop", setOf(sha("a"), sha("b")), m.slots.values.map { sha256Hex(it) }.toSet())
            assertEquals(2, m.slots.size)
            assertEquals(before, m.links.values.map { it.hash to it.stamp }.toSet())
            for ((s, l) in m.links) assertEquals(l.hash to m.mtimes[s], sha256Hex(m.slots.getValue(s)) to l.modified)
            val pictured = m.slots.entries.single { sha256Hex(it.value) == sha("a") }.key
            assertEquals(setOf(pictured), m.thumbs.keys)
            assertEquals(emptyList<String>(), m.home.list()!!.toList())
        }
    }

    @Test fun aMoveOrAReplaceThatIsCutOffIsCleanedUp() {
        for (saf in listOf(false, true)) for (stop in 0..8) {
            val m = FakeManual().apply { this.saf = saf; tornAt = 9 }
            m.put(sfx(0), bytes("a"), 1_000_000)
            m.stopAfter = stop
            try { m.move(game, SlotMove(0, 3, sha("a"))) } catch (e: FakeManual.Killed) { }
            m.stopAfter = Int.MAX_VALUE
            m.mover.recover()
            assertEquals("stop $stop", listOf(sha("a")), m.slots.values.map { sha256Hex(it) })
            assertEquals(m.slots.keys, m.links.keys)
            assertEquals(1_000_000L / 1000, fyi.slot.konkr.ManualStateLinks.millisOf(m.links.values.single().stamp)!! / 1000)

            for (used in listOf(true, false)) {
                val r = FakeManual().apply { this.saf = saf; tornAt = 9 }
                if (used) r.put(sfx(0), bytes("a"), 1_000_000, thumb = "pa".toByteArray())
                r.stopAfter = stop
                try {
                    r.replace(game, sfx(0), file("new"), null, sha("new"), if (used) sha("a") else null, { true }, 5_000_000)
                } catch (e: FakeManual.Killed) { }
                r.stopAfter = Int.MAX_VALUE
                r.mover.recover()
                val now = r.slots[sfx(0)]?.let { sha256Hex(it) }
                assertTrue("stop $stop: $now", now == sha("new") || now == (if (used) sha("a") else null))
                assertEquals(if (used && now == sha("a")) setOf(sfx(0)) else emptySet<String>(), r.thumbs.keys)
                assertEquals(emptyList<String>(), r.home.list()!!.toList())
            }
        }
    }

    @Test fun whatThePlayerSavedAfterACutIsLeftAlone() {
        for (stop in 0..6) for (slot in listOf(0, 3)) {
            val m = FakeManual()
            m.put(sfx(0), bytes("a"), 1_000_000)
            m.put(sfx(3), bytes("b"), 2_000_000)
            m.stopAfter = stop
            try { m.move(game, SlotMove(0, 3, sha("a"), true, sha("b"))) } catch (e: FakeManual.Killed) { }
            m.stopAfter = Int.MAX_VALUE
            m.put(sfx(slot), bytes("player"), 9_000_000, link = false)
            m.mover.recover()
            assertEquals(sha("player"), sha256Hex(m.slots.getValue(sfx(slot))))
        }
        // A plain move: the only copy left in a slot is not taken for a leftover.
        val m = FakeManual()
        m.put(sfx(0), bytes("a"), 1_000_000)
        m.stopAfter = 1
        try { m.move(game, SlotMove(0, 3, sha("a"))) } catch (e: FakeManual.Killed) { }
        m.stopAfter = Int.MAX_VALUE
        m.put(sfx(0), bytes("player"), 9_000_000, link = false)
        m.mover.recover()
        assertEquals(setOf(sha("player"), sha("a")), m.slots.values.map { sha256Hex(it) }.toSet())
    }

    @Test fun aFullDiskPutsTheSlotBackOrKeepsTheCopies() {
        val m = FakeManual()
        m.put(sfx(0), bytes("a"), 1_000_000)
        m.failInstall = true
        try {
            m.replace(game, sfx(0), file("new"), null, sha("new"), sha("a"), { true }, 5_000_000)
            throw AssertionError("no error")
        } catch (e: java.io.IOException) {
        }
        assertEquals(sha("a"), sha256Hex(m.slots.getValue(sfx(0))))
        assertEquals(emptyList<String>(), m.home.list()!!.toList())
        assertFalse(m.replace(game, sfx(0), file("new"), null, sha("new"), sha("a"), { false }, 0))
        assertFalse(m.replace(game, sfx(0), file("new"), null, sha("new"), null, { true }, 0))
        assertFalse(m.move(game, SlotMove(0, 3, sha("b"))))
    }

    @Test fun theDeviceItselfRefusesASlotThatIsNoPolaroidOrWasChanged() {
        val m = FakeManual()
        fun refused() {
            val before = m.slots.mapValues { sha256Hex(it.value) }
            assertFalse(m.replace(game, sfx(0), file("new"), null, sha("new"), sha("a"), { true }, 0))
            assertFalse(m.move(game, SlotMove(0, 3, sha("a"))))
            assertEquals(before, m.slots.mapValues { sha256Hex(it.value) })
        }
        m.put(sfx(0), bytes("a"), 1_000_000, link = false)
        refused()
        m.import()
        m.mtimes[sfx(0)] = 2_000_000 // written since
        refused()
        m.put(sfx(0), bytes("b"), 1_000_000, link = false) // other content with the old time and size
        refused()
        m.put(sfx(0), bytes("a"), 1_000_000)
        m.put(sfx(3), bytes("taken"), 1_000_000)
        assertFalse(m.move(game, SlotMove(0, 3, sha("a"))))
        assertTrue(m.replace(game, sfx(0), file("new"), null, sha("new"), sha("a"), { true }, 0))
    }

    // -- everything at once

    private class Cut : Error()

    /** Whole devices, play, deletes, old builds, and stops at any request or slot write: nothing is ever lost, and they end up equal. */
    @Test fun randomPlayOnThreeDevicesLosesNothing() {
        for (seed in 0 until 300L) {
            val rnd = Random(seed)
            val dav = StateFakeDav()
            var left = Int.MAX_VALUE
            fun step() {
                if (left-- <= 0) throw Cut()
            }
            val store = object : WebDavApi by dav {
                override fun withTimeouts(timeouts: DavTimeouts): WebDavApi = this
                override fun propfind(path: String, depth: Int): DavResult<List<DavEntry>> { step(); return dav.propfind(path, depth) }
                override fun get(path: String, maxBytes: Int): DavResult<DavFile> { step(); return dav.get(path, maxBytes) }
                override fun put(path: String, bytes: ByteArray, condition: PutCondition): DavResult<DavPutResult> { step(); return dav.put(path, bytes, condition).also { step() } }
                override fun putFile(path: String, src: File, condition: PutCondition): DavResult<DavPutResult> { step(); return dav.putFile(path, src, condition) }
                override fun getToFile(path: String, dest: File, maxBytes: Long): DavResult<DavEntry> { step(); return dav.getToFile(path, dest, maxBytes) }
            }
            val devices = (0..2).map { Device(dav, "D$it", store).apply { manual.saf = rnd.nextBoolean(); manual.tornAt = rnd.nextInt(30) } }
            val made = HashSet<String>()
            val deleted = HashSet<String>()
            // [deletedOn]: from a slot that was synced with it. Before that, a deleted state looks like one that was replaced.
            val deletedOn = devices.associateWith { HashSet<String>() }
            val deletedAny = devices.associateWith { HashSet<String>() }
            /** A slot that is used again before a sync saw it empty: that is an overwrite, not a delete. */
            fun reused(d: Device, slot: Int) = d.index.slotBases(core, "Zelda")[slot]?.let { b -> if (b !in d.index.deletedManual(core, "Zelda")) deletedOn.getValue(d).removeAll { sha(it) == b } }
            var n = 0
            var at = 1_000_000L
            fun lost(): List<String> {
                val there = dav.files.values.mapTo(HashSet()) { sha256Hex(it.bytes) }
                for (d in devices) {
                    d.manual.slots.values.forEach { there.add(sha256Hex(it)) }
                    d.manual.home.walk().filter { it.isFile }.forEach { there.add(CloudStates.sha256Of(it)) }
                }
                return made.filter { sha(it) !in there && it !in deleted }
            }
            fun sync(d: Device, stop: Boolean) {
                val before = d.all().keys
                if (stop) if (rnd.nextBoolean()) left = rnd.nextInt(25) else d.manual.stopAfter = rnd.nextInt(8)
                try {
                    if (rnd.nextBoolean()) d.full() else d.light()
                } catch (e: Cut) {
                } catch (e: FakeManual.Killed) {
                }
                left = Int.MAX_VALUE
                d.manual.stopAfter = Int.MAX_VALUE
                if (stop) d.restart()
                else {
                    val gone = deletedOn.getValue(d)
                    for ((slot, tag) in d.all()) if (slot !in before) assertFalse("seed $seed ${d.name} slot $slot: $tag was deleted here", tag in gone)
                    gone.removeAll(d.all().values) // restored elsewhere into a slot that is in use here too: that slot follows
                }
                assertEquals("seed $seed", emptyList<String>(), lost())
            }
            repeat(25) {
                val d = devices[rnd.nextInt(3)]
                at += 10_000
                when (rnd.nextInt(9)) {
                    0, 1 -> {
                        // A Polaroid: the first free slot, else the oldest one's. Only one that is on the server is given up here.
                        d.manual.mover.recover()
                        val s = (0..9).firstOrNull { d.has(it) == null } ?: rnd.nextInt(10).takeIf { dav.files.containsKey(obj(d.has(it)!!)) }
                        if (s != null) {
                            d.has(s)?.let { deletedAny.getValue(d).add(it) }
                            reused(d, s)
                            d.put(s, "n${++n}", at)
                            made.add("n$n")
                        }
                    }
                    2 -> d.also { it.manual.mover.recover() }.all().entries.toList().takeIf { it.isNotEmpty() }?.let { l ->
                        val e = l[rnd.nextInt(l.size)]
                        d.manual.slots.remove(sfx(e.key))
                        d.manual.thumbs.remove(sfx(e.key))
                        deleted.add(e.value)
                        deletedAny.getValue(d).add(e.value)
                        if (e.value !in d.all().values && d.index.slotBases(core, "Zelda")[e.key] == sha(e.value)) deletedOn.getValue(d).add(e.value)
                    }
                    3 -> { d.manual.mover.recover(); d.manual.import() }
                    8 -> { // Cloud Copies: an old state into any slot that may be replaced
                        d.manual.mover.recover()
                        d.manual.import()
                        (d.states.listStateCopies(game) as DavOk).value.filter { it.manual && it.meta != null }.takeIf { it.isNotEmpty() }?.let { l ->
                            val copy = l[rnd.nextInt(l.size)]
                            val slot = rnd.nextInt(10)
                            val old = d.has(slot)
                            if (d.states.pullStateCopy(game, copy, slot = slot).first != null) {
                                if (old != null) deletedAny.getValue(d).add(old)
                                reused(d, slot)
                                deletedOn.getValue(d).removeAll { sha(it) == copy.meta!!.sha256 }
                            }
                        }
                    }
                    4 -> { old(dav, "o${++n}", at); made.add("o$n") }
                    else -> sync(d, rnd.nextInt(3) == 0)
                }
            }
            repeat(8) {
                for (d in devices) {
                    d.manual.mover.recover()
                    d.manual.import()
                    sync(d, false)
                    for (q in d.states.slotQuestions()) {
                        d.has(q.slot)?.let { deletedAny.getValue(d).add(it) } // KEEP CLOUD turns it down
                        d.states.answerSlot(q, SlotChoice.values()[rnd.nextInt(3)])
                    }
                    assertEquals("seed $seed", emptyList<String>(), lost())
                }
            }
            val heads = if (tablePath in dav.files) heads(dav) else emptyMap() // everything was deleted before a sync
            for (d in devices) for ((s, tag) in d.all()) assertEquals("seed $seed ${d.name} slot $s of ${d.all()}", heads[s], k(tag))
            assertTrue("seed $seed", devices.all { it.states.slotQuestions().isEmpty() })
            // A slot is empty only where its state was deleted (or given up before a sync tied it to a slot), or is in another slot too.
            for (d in devices) for ((s, h) in heads) if (d.has(s) == null) {
                assertTrue("seed $seed ${d.name} slot $s", deletedAny.getValue(d).any { k(it) == h } || d.all().values.any { k(it) == h })
            }
        }
    }
}
